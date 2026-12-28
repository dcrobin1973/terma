package terma.grid

import scala.scalanative.unsafe.Ptr
import scala.scalanative.unsigned.*
import terma.ffi.TermaAbi
import terma.vt.CharWidth

final case class ResizeResult(cursor: CursorPos, selection: Option[SelectionSpan])

/** Primary + alternate terminal screen buffer with scrollback ring, dirty tracking,
  * horizontal soft-wrap reflow, and direct 16-byte `TermaCell` viewport export.
  *
  * Color/flag contract for Task 11's Zig renderer in [[exportViewport]]:
  *   - `fg_rgba`: resolved `0xRRGGBBAA` (default fg uses caller's `defaultFg`).
  *   - `bg_rgba`: `0x00000000` (alpha = 0) when cell `bg` is [[TermColor.Default]]
  *     so the renderer inherits pane background opacity; explicit ANSI/256/RGB
  *     backgrounds are exported as opaque `0xRRGGBBFF`.
  *   - `flags`: `TermaAbi.FlagInverse` is passed through untouched alongside the
  *     unswapped semantic `fg_rgba`/`bg_rgba` so the renderer swaps them at draw
  *     time (substituting opaque `shell_bg_rgba` when `bg_rgba` alpha is `0`).
  */
final class ScreenBuffer(
    initialCols: Int,
    initialRows: Int,
    val scrollbackLimit: Int
):
  private val LeadBit: Int = TermaAbi.FlagWideLead.toInt
  private val TailBit: Int = TermaAbi.FlagWideTail.toInt
  private val SelectedBit: Int = TermaAbi.FlagSelected.toInt

  private var numCols: Int = math.max(1, initialCols)
  private var numRows: Int = math.max(1, initialRows)
  private val safeScrollback: Int = math.max(0, scrollbackLimit)

  private val scrollbackRing = new ScrollbackRing(safeScrollback, numCols)
  private var primaryRows: Array[GridRow] = Array.tabulate(numRows)(_ => new GridRow(numCols))
  private var primaryCols: Int = numCols
  private var altRows: Array[GridRow] = Array.tabulate(numRows)(_ => new GridRow(numCols))
  private var altCols: Int = numCols
  private var altActive: Boolean = false
  private var vpOffset: Int = 0
  private var viewportDirty: Boolean = true

  def cols: Int = numCols

  def rows: Int = numRows

  def isAltScreen: Boolean = altActive

  def scrollback: ScrollbackRing = scrollbackRing

  def historySize: Int = if altActive then 0 else scrollbackRing.size

  def totalLines: Int = historySize + numRows

  def viewportOffset: Int = if altActive then 0 else vpOffset

  def setViewportOffset(offset: Int): Unit =
    val clamped = if altActive then 0 else clampInt(offset, 0, historySize)
    if clamped != vpOffset then
      vpOffset = clamped
      viewportDirty = true
      markAllDirty()

  def scrollViewport(deltaLines: Int): Unit =
    setViewportOffset(vpOffset + deltaLines)

  def activeRow(screenRow: Int): GridRow =
    val arr = if altActive then altRows else primaryRows
    arr(screenRow)

  def rowAtLogical(logicalRow: Int): GridRow =
    if altActive then altRows(logicalRow)
    else
      val hist = scrollbackRing.size
      if logicalRow < hist then scrollbackRing.getRow(logicalRow)
      else primaryRows(logicalRow - hist)

  /** Switches between primary and alternate screen buffers.
    *
    * Resets `viewportOffset` to `0` on both transitions (Review Focus #3).
    * When returning to primary after a window resize performed while on alt screen,
    * cleanly refits primary + scrollback to the current `(cols, rows)` and returns
    * the remapped `savedCursor`.
    */
  def useAltScreen(active: Boolean, savedCursor: CursorPos = CursorPos(0, 0)): CursorPos =
    if active != altActive then
      altActive = active
      vpOffset = 0
      var remappedCursor = savedCursor
      if altActive then
        if altCols != numCols || altRows.length != numRows then
          altRows = resizeAltArray(altRows, numCols, numRows)
          altCols = numCols
      else
        if primaryCols != numCols || primaryRows.length != numRows then
          remappedCursor = resizePrimary(numCols, numRows, savedCursor, None).cursor
      viewportDirty = true
      markAllDirty()
      remappedCursor
    else
      savedCursor

  /** Writes a codepoint at `(row, col)` with wide-character awareness.
    *
    * Writing a 2-column glyph at `col == cols - 1` (when `cols >= 2`) pads
    * column `cols - 1` with an empty spacer, sets `wrapped = true` on `row`,
    * advances to the next row (scrolling up if on the bottom row), and places
    * `WIDE_LEAD`/`WIDE_TAIL` at columns `0..1`.
    */
  def writeCell(row: Int, col: Int, cp: Int, fg: Int, bg: Int, flags: Int): Unit =
    if row < 0 || row >= numRows || col < 0 || col >= numCols then return
    if cp == 0 then
      val target = activeRow(row)
      if (flags & TailBit) == 0 then clearOrphanedWidePair(target, col)
      target.setCell(col, 0, fg, bg, flags)
      return

    val w = CharWidth.width(cp)
    if w == 0 then return

    if w == 2 then
      if numCols == 1 then
        val target = activeRow(row)
        clearOrphanedWidePair(target, 0)
        target.setCell(0, cp, fg, bg, flags & ~(LeadBit | TailBit))
      else if col == numCols - 1 then
        val cur = activeRow(row)
        clearOrphanedWidePair(cur, col)
        cur.setCell(col, 0, TermColor.Default, TermColor.Default, 0)
        cur.wrapped = true
        val nextRow =
          if row + 1 < numRows then row + 1
          else
            scrollUp(0, numRows - 1, 1)
            numRows - 1
        val dst = activeRow(nextRow)
        clearOrphanedWidePair(dst, 0)
        clearOrphanedWidePair(dst, 1)
        dst.setCell(0, cp, fg, bg, flags | LeadBit)
        dst.setCell(1, 0, fg, bg, flags | TailBit)
      else
        val target = activeRow(row)
        clearOrphanedWidePair(target, col)
        clearOrphanedWidePair(target, col + 1)
        target.setCell(col, cp, fg, bg, flags | LeadBit)
        target.setCell(col + 1, 0, fg, bg, flags | TailBit)
    else
      val target = activeRow(row)
      clearOrphanedWidePair(target, col)
      target.setCell(col, cp, fg, bg, flags & ~(LeadBit | TailBit))

  /** Writes a raw cell directly without wide-character wrapping or scrolling. */
  def writeRawCell(row: Int, col: Int, cp: Int, fg: Int, bg: Int, flags: Int): Unit =
    if row >= 0 && row < numRows && col >= 0 && col < numCols then
      activeRow(row).setCell(col, cp, fg, bg, flags)

  def setRowWrapped(row: Int, wrapped: Boolean): Unit =
    if row >= 0 && row < numRows then
      val r = activeRow(row)
      if r.wrapped != wrapped then
        r.wrapped = wrapped
        r.dirty = true

  def isRowWrapped(row: Int): Boolean =
    if row >= 0 && row < numRows then activeRow(row).wrapped else false

  def clearRow(row: Int, fillBg: Int = TermColor.Default): Unit =
    if row >= 0 && row < numRows then
      activeRow(row).clear(fillBg)

  def clearRowRange(
      row: Int,
      startCol: Int,
      endColExclusive: Int,
      fillBg: Int = TermColor.Default
  ): Unit =
    if row >= 0 && row < numRows then
      activeRow(row).clearRange(startCol, endColExclusive, fillBg)

  def clearScreen(fillBg: Int = TermColor.Default): Unit =
    val arr = if altActive then altRows else primaryRows
    var r = 0
    while r < arr.length do
      arr(r).clear(fillBg)
      r += 1
    viewportDirty = true

  def scrollUp(topRow: Int, bottomRow: Int, lines: Int, fillBg: Int = TermColor.Default): Unit =
    if numRows <= 0 || lines <= 0 then return
    val top = clampInt(topRow, 0, numRows - 1)
    val bottom = clampInt(bottomRow, top, numRows - 1)
    val regionLen = bottom - top + 1
    val n = math.min(lines, regionLen)
    val arr = if altActive then altRows else primaryRows
    val pushToScrollback = top == 0 && !altActive && safeScrollback > 0

    var i = 0
    while i < n do
      if pushToScrollback then
        scrollbackRing.pushCopy(arr(top + i))
      i += 1

    if pushToScrollback && vpOffset > 0 then
      vpOffset = clampInt(vpOffset + n, 0, scrollbackRing.size)
      viewportDirty = true

    if n < regionLen then
      val saved = new Array[GridRow](n)
      i = 0
      while i < n do
        saved(i) = arr(top + i)
        i += 1
      var r = top
      while r <= bottom - n do
        arr(r) = arr(r + n)
        arr(r).dirty = true
        r += 1
      i = 0
      while i < n do
        val recycled = saved(i)
        recycled.clear(fillBg)
        arr(bottom - n + 1 + i) = recycled
        i += 1
    else
      var r = top
      while r <= bottom do
        arr(r).clear(fillBg)
        r += 1

  def scrollDown(topRow: Int, bottomRow: Int, lines: Int, fillBg: Int = TermColor.Default): Unit =
    if numRows <= 0 || lines <= 0 then return
    val top = clampInt(topRow, 0, numRows - 1)
    val bottom = clampInt(bottomRow, top, numRows - 1)
    val regionLen = bottom - top + 1
    val n = math.min(lines, regionLen)
    val arr = if altActive then altRows else primaryRows

    if n < regionLen then
      val saved = new Array[GridRow](n)
      var i = 0
      while i < n do
        saved(i) = arr(bottom - n + 1 + i)
        i += 1
      var r = bottom
      while r >= top + n do
        arr(r) = arr(r - n)
        arr(r).dirty = true
        r -= 1
      i = 0
      while i < n do
        val recycled = saved(i)
        recycled.clear(fillBg)
        arr(top + i) = recycled
        i += 1
    else
      var r = top
      while r <= bottom do
        arr(r).clear(fillBg)
        r += 1

  def hasDirtyRows: Boolean =
    if viewportDirty then return true
    val arr = if altActive then altRows else primaryRows
    var r = 0
    while r < arr.length do
      if arr(r).dirty then return true
      r += 1
    false

  def isRowDirty(screenRow: Int): Boolean =
    if viewportDirty then true
    else if screenRow >= 0 && screenRow < numRows then activeRow(screenRow).dirty
    else false

  def markAllDirty(): Unit =
    viewportDirty = true
    val arr = if altActive then altRows else primaryRows
    var r = 0
    while r < arr.length do
      arr(r).dirty = true
      r += 1

  def clearDirty(): Unit =
    viewportDirty = false
    val arr = if altActive then altRows else primaryRows
    var r = 0
    while r < arr.length do
      arr(r).dirty = false
      r += 1

  /** Resizes the active buffer, clamping dimensions to at least `1×1`.
    *
    * On primary screen, horizontal changes run a single-pass soft-wrap reflow across
    * `[scrollback, primaryRows]`, remapping `cursor`, `viewportOffset`, and `selection`.
    * On alternate screen, no scrollback or reflow occurs; primary retains its history
    * and refits cleanly upon exiting alternate screen.
    */
  def resize(
      newCols: Int,
      newRows: Int,
      cursor: CursorPos,
      selection: Option[SelectionSpan]
  ): ResizeResult =
    val targetCols = if newCols < 1 then 1 else newCols
    val targetRows = if newRows < 1 then 1 else newRows

    if altActive then
      altRows = resizeAltArray(altRows, targetCols, targetRows)
      altCols = targetCols
      numCols = targetCols
      numRows = targetRows
      vpOffset = 0
      viewportDirty = true
      val nextCursor = CursorPos(
        clampInt(cursor.row, 0, targetRows - 1),
        clampInt(cursor.col, 0, targetCols - 1)
      )
      val nextSel = selection.map(span =>
        SelectionSpan(
          GridPoint(clampInt(span.start.row, 0, targetRows - 1), clampInt(span.start.col, 0, targetCols - 1)),
          GridPoint(clampInt(span.end.row, 0, targetRows - 1), clampInt(span.end.col, 0, targetCols - 1))
        )
      )
      ResizeResult(nextCursor, nextSel)
    else
      resizePrimary(targetCols, targetRows, cursor, selection)

  /** Exports the visible viewport directly into a flat 16-byte `TermaCell` buffer.
    *
    * Each cell occupies 4 consecutive `Int`s (`codepoint`, `fg_rgba`, `bg_rgba`, `flags`).
    */
  def exportViewport(
      dstPtr: Ptr[Byte],
      palette: Array[Int],
      defaultFg: Int,
      selection: Option[SelectionSpan]
  ): Unit =
    if dstPtr == null || numRows <= 0 || numCols <= 0 then return
    val out = dstPtr.asInstanceOf[Ptr[Int]]
    val hist = historySize
    val offset = if altActive then 0 else vpOffset
    val topLogical = clampInt(hist - offset, 0, math.max(0, hist))

    var hasSel = false
    var selStartRow = 0
    var selStartCol = 0
    var selEndRow = 0
    var selEndCol = 0
    selection match
      case Some(span) =>
        val (s, e) = span.normalized
        hasSel = true
        selStartRow = s.row
        selStartCol = s.col
        selEndRow = e.row
        selEndCol = e.col
      case None => ()

    var r = 0
    while r < numRows do
      val logicalRow = topLogical + r
      val row = rowAtLogical(logicalRow)
      val rowInSel = hasSel && logicalRow >= selStartRow && logicalRow <= selEndRow
      val rowBase = r * numCols
      var c = 0
      while c < numCols do
        val base = (rowBase + c) * 4
        out(base) = row.codepoints(c)
        out(base + 1) = TermColor.resolveRgba(row.fg(c), palette, defaultFg)
        out(base + 2) = TermColor.resolveRgba(row.bg(c), palette, 0x00000000)
        val f = row.flags(c)
        val selected =
          rowInSel &&
            (logicalRow > selStartRow || c >= selStartCol) &&
            (logicalRow < selEndRow || c <= selEndCol)
        out(base + 3) = if selected then f | SelectedBit else f
        c += 1
      r += 1

  private def resizePrimary(
      targetCols: Int,
      targetRows: Int,
      cursor: CursorPos,
      selection: Option[SelectionSpan]
  ): ResizeResult =
    val oldHist = scrollbackRing.size
    val oldRowCount = primaryRows.length
    val oldCursorRow = clampInt(cursor.row, 0, math.max(0, oldRowCount - 1))
    val oldCursorCol = clampInt(cursor.col, 0, math.max(0, primaryCols - 1))
    val oldVpTop = clampInt(oldHist - vpOffset, 0, oldHist)
    val wasAtBottom = vpOffset == 0

    if targetCols != primaryCols then
      val combined = new Array[GridRow](oldHist + oldRowCount)
      var i = 0
      while i < oldHist do
        combined(i) = scrollbackRing.getRow(i)
        i += 1
      i = 0
      while i < oldRowCount do
        combined(oldHist + i) = primaryRows(i)
        i += 1

      val tracked = selection match
        case Some(span) =>
          Array(
            GridPoint(oldHist + oldCursorRow, oldCursorCol),
            GridPoint(oldVpTop, 0),
            span.start,
            span.end
          )
        case None =>
          Array(
            GridPoint(oldHist + oldCursorRow, oldCursorCol),
            GridPoint(oldVpTop, 0)
          )

      val res = Reflow.reflow(combined, targetCols, tracked)
      val allNew = res.rows
      val newCursorAbs = res.remappedPoints(0)
      val newVpTopAbs = res.remappedPoints(1)

      var lastNeeded = newCursorAbs.row
      var r = allNew.length - 1
      while r > lastNeeded do
        if allNew(r).lastNonEmptyCol() >= 0 then
          lastNeeded = r
          r = -1
        else
          r -= 1

      selection match
        case Some(_) =>
          val selMax = math.max(res.remappedPoints(2).row, res.remappedPoints(3).row)
          if selMax > lastNeeded then
            lastNeeded = math.min(selMax, allNew.length - 1)
        case None => ()

      val effectiveTotal = math.min(allNew.length, math.max(1, lastNeeded + 1))
      val screenStart = math.max(0, effectiveTotal - targetRows)
      val dropped = scrollbackRing.replaceFrom(targetCols, allNew, 0, screenStart)

      val nextPrimary = new Array[GridRow](targetRows)
      i = 0
      while i < targetRows do
        val idx = screenStart + i
        if idx < effectiveTotal then
          val row = allNew(idx)
          row.dirty = true
          nextPrimary(i) = row
        else
          nextPrimary(i) = new GridRow(targetCols)
        i += 1

      primaryRows = nextPrimary
      primaryCols = targetCols
      numCols = targetCols
      numRows = targetRows

      vpOffset =
        if wasAtBottom then 0
        else clampInt(screenStart - newVpTopAbs.row, 0, scrollbackRing.size)
      viewportDirty = true

      val nextCursor = CursorPos(
        clampInt(newCursorAbs.row - screenStart, 0, targetRows - 1),
        clampInt(newCursorAbs.col, 0, targetCols - 1)
      )
      val newTotal = scrollbackRing.size + targetRows
      val nextSel = selection.flatMap(span =>
        remapSelection(res.remappedPoints(2), res.remappedPoints(3), dropped, newTotal, targetCols)
      )
      ResizeResult(nextCursor, nextSel)
    else
      // Pure vertical resize: keep scrollback content intact with zero reflow.
      var dropped = 0
      var vpDelta = 0
      var nextCursorRow = oldCursorRow
      val nextPrimary = Array.tabulate(targetRows)(_ => new GridRow(targetCols))

      if targetRows < oldRowCount then
        var lastNeeded = oldCursorRow
        var r = oldRowCount - 1
        while r > lastNeeded do
          if primaryRows(r).lastNonEmptyCol() >= 0 then
            lastNeeded = r
            r = -1
          else
            r -= 1
        val pushed = math.max(0, lastNeeded + 1 - targetRows)
        vpDelta = pushed
        var i = 0
        while i < pushed do
          if scrollbackRing.size == safeScrollback && safeScrollback > 0 then
            dropped += 1
          else if safeScrollback == 0 then
            dropped += 1
          scrollbackRing.pushCopy(primaryRows(i))
          i += 1
        i = 0
        while i < targetRows do
          val srcIdx = pushed + i
          if srcIdx < oldRowCount then
            nextPrimary(i) = primaryRows(srcIdx)
            nextPrimary(i).dirty = true
          i += 1
        nextCursorRow = clampInt(oldCursorRow - pushed, 0, targetRows - 1)
      else if targetRows > oldRowCount then
        val pull = math.min(targetRows - oldRowCount, scrollbackRing.size)
        vpDelta = -pull
        var i = pull - 1
        while i >= 0 do
          scrollbackRing.popNewestInto(nextPrimary(i))
          i -= 1
        i = 0
        while i < oldRowCount do
          nextPrimary(pull + i) = primaryRows(i)
          nextPrimary(pull + i).dirty = true
          i += 1
        nextCursorRow = clampInt(oldCursorRow + pull, 0, targetRows - 1)
      else
        var i = 0
        while i < targetRows do
          nextPrimary(i) = primaryRows(i)
          i += 1

      primaryRows = nextPrimary
      primaryCols = targetCols
      numCols = targetCols
      numRows = targetRows

      vpOffset =
        if wasAtBottom then 0
        else clampInt(vpOffset + vpDelta, 0, scrollbackRing.size)
      viewportDirty = true

      val newTotal = scrollbackRing.size + targetRows
      val nextSel = selection.flatMap(span =>
        remapSelection(span.start, span.end, dropped, newTotal, targetCols)
      )
      ResizeResult(CursorPos(nextCursorRow, clampInt(oldCursorCol, 0, targetCols - 1)), nextSel)

  private def resizeAltArray(oldArr: Array[GridRow], targetCols: Int, targetRows: Int): Array[GridRow] =
    val next = Array.tabulate(targetRows)(_ => new GridRow(targetCols))
    val copyRows = math.min(oldArr.length, targetRows)
    var r = 0
    while r < copyRows do
      next(r).copyFrom(oldArr(r))
      // Clear any WIDE_LEAD stranded at the right margin after truncation.
      val lastCol = targetCols - 1
      if lastCol >= 0 && (next(r).flags(lastCol) & LeadBit) != 0 then
        next(r).setCell(lastCol, 0, TermColor.Default, TermColor.Default, 0)
      r += 1
    next

  private def clearOrphanedWidePair(row: GridRow, col: Int): Unit =
    val f = row.flags(col)
    if (f & LeadBit) != 0 && col + 1 < row.cols && (row.flags(col + 1) & TailBit) != 0 then
      row.setCell(col + 1, 0, TermColor.Default, TermColor.Default, 0)
    else if (f & TailBit) != 0 && col - 1 >= 0 && (row.flags(col - 1) & LeadBit) != 0 then
      row.setCell(col - 1, 0, TermColor.Default, TermColor.Default, 0)

  private def remapSelection(
      start: GridPoint,
      end: GridPoint,
      dropped: Int,
      newTotal: Int,
      targetCols: Int
  ): Option[SelectionSpan] =
    val sr = start.row - dropped
    val er = end.row - dropped
    if sr < 0 && er < 0 then None
    else
      val nextStart =
        if sr < 0 then GridPoint(0, 0)
        else GridPoint(clampInt(sr, 0, newTotal - 1), clampInt(start.col, 0, targetCols - 1))
      val nextEnd =
        if er < 0 then GridPoint(0, 0)
        else GridPoint(clampInt(er, 0, newTotal - 1), clampInt(end.col, 0, targetCols - 1))
      Some(SelectionSpan(nextStart, nextEnd))

  private inline def clampInt(v: Int, lo: Int, hi: Int): Int =
    if v < lo then lo
    else if v > hi then hi
    else v
