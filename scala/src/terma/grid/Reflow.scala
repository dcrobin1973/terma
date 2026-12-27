package terma.grid

import scala.collection.mutable.ArrayBuffer
import scala.scalanative.unsigned.*
import terma.ffi.TermaAbi

/** Absolute logical grid coordinate in history-inclusive coordinates.
  *
  * `row == 0` is the oldest row currently retained in scrollback history;
  * `row == historySize + screenRow` addresses active screen row `screenRow`.
  * `col` is 0-indexed (`0 <= col < cols`).
  */
final case class GridPoint(row: Int, col: Int)

/** Screen-relative cursor position (`0 <= row < rows`, `0 <= col < cols`). */
final case class CursorPos(row: Int, col: Int)

/** Inclusive selection span `[start, end]` in absolute logical [[GridPoint]] coordinates. */
final case class SelectionSpan(start: GridPoint, end: GridPoint):
  def normalized: (GridPoint, GridPoint) =
    if start.row < end.row || (start.row == end.row && start.col <= end.col) then (start, end)
    else (end, start)

final case class ReflowResult(rows: Array[GridRow], remappedPoints: Array[GridPoint])

/** Horizontal soft-wrap reflow engine preserving logical lines and wide-glyph atomicity.
  *
  * Consecutive rows linked by `wrapped == true` are grouped into logical lines,
  * trailing empty cells (and right-margin wide-wrap spacer padding cells) are
  * stripped, cells are re-emitted at `newCols` without ever splitting a
  * `WIDE_LEAD`/`WIDE_TAIL` pair across rows, and all `trackedPoints` are
  * remapped in the same single pass.
  */
object Reflow:
  private val LeadBit: Int = TermaAbi.FlagWideLead.toInt
  private val TailBit: Int = TermaAbi.FlagWideTail.toInt
  private val WideBits: Int = LeadBit | TailBit

  def reflow(
      rows: Array[GridRow],
      newCols: Int,
      trackedPoints: Array[GridPoint]
  ): ReflowResult =
    val targetCols = if newCols < 1 then 1 else newCols
    val ptCount = if trackedPoints == null then 0 else trackedPoints.length
    val remapped = new Array[GridPoint](ptCount)

    if rows == null || rows.length == 0 then
      var i = 0
      while i < ptCount do
        remapped(i) = GridPoint(0, 0)
        i += 1
      return ReflowResult(Array.empty[GridRow], remapped)

    val rowCount = rows.length
    // Intrusive per-row linked list of tracked point indices (zero boxing).
    val rowPointHead = Array.fill(rowCount)(-1)
    val pointNext = Array.fill(ptCount)(-1)
    val assigned = new Array[Boolean](ptCount)

    var p = 0
    while p < ptCount do
      val pt = trackedPoints(p)
      if pt.row < 0 then
        remapped(p) = GridPoint(0, 0)
        assigned(p) = true
      else if pt.row < rowCount then
        pointNext(p) = rowPointHead(pt.row)
        rowPointHead(pt.row) = p
      // Points with pt.row >= rowCount are clamped after output rows are finalized.
      p += 1

    val outRows = new ArrayBuffer[GridRow](rowCount)
    val pendingPoints = new ArrayBuffer[Int](4)
    val linePoints = new ArrayBuffer[Int](4)

    var lineStart = 0
    while lineStart < rowCount do
      var lineEnd = lineStart
      while lineEnd < rowCount - 1 && rows(lineEnd).wrapped do
        lineEnd += 1
      val trailingWrap = rows(lineEnd).wrapped

      linePoints.clear()
      var checkR = lineStart
      while checkR <= lineEnd do
        var idx = rowPointHead(checkR)
        while idx != -1 do
          linePoints += idx
          idx = pointNext(idx)
        checkR += 1

      // Locate last cell with actual content inside this logical line.
      var lastContentRow = -1
      var lastContentLen = 0
      var scanR = lineEnd
      while scanR >= lineStart && lastContentRow == -1 do
        val src = rows(scanR)
        val effLen =
          if scanR == lineEnd then trimLineEndLen(src)
          else trimWrappedRowLen(src, rows(scanR + 1))
        if effLen > 0 then
          lastContentRow = scanR
          lastContentLen = effLen
        scanR -= 1

      var curOut = new GridRow(targetCols)
      outRows += curOut
      var outRowIdx = outRows.length - 1
      var outCol = 0
      pendingPoints.clear()

      def assignPointsAt(r: Int, c: Int, outR: Int, outC: Int): Unit =
        var i = 0
        while i < pendingPoints.length do
          val pi = pendingPoints(i)
          remapped(pi) = GridPoint(outR, outC)
          assigned(pi) = true
          i += 1
        pendingPoints.clear()
        if rowPointHead(r) != -1 then
          var idx = rowPointHead(r)
          while idx != -1 do
            if !assigned(idx) && trackedPoints(idx).col == c then
              remapped(idx) = GridPoint(outR, outC)
              assigned(idx) = true
            idx = pointNext(idx)

      def queuePointsAt(r: Int, c: Int): Unit =
        if rowPointHead(r) != -1 then
          var idx = rowPointHead(r)
          while idx != -1 do
            if !assigned(idx) && trackedPoints(idx).col == c then
              pendingPoints += idx
            idx = pointNext(idx)

      def advanceRow(): Unit =
        curOut.wrapped = true
        curOut = new GridRow(targetCols)
        outRows += curOut
        outRowIdx = outRows.length - 1
        outCol = 0

      if lastContentRow != -1 then
        var r = lineStart
        while r <= lastContentRow do
          val src = rows(r)
          val srcEnd =
            if r == lastContentRow then lastContentLen
            else trimWrappedRowLen(src, rows(r + 1))
          var c = 0
          while c < srcEnd do
            val cp = src.codepoints(c)
            val fg = src.fg(c)
            val bg = src.bg(c)
            val f = src.flags(c)
            if (f & LeadBit) != 0 then
              val hasTail = c + 1 < srcEnd && (src.flags(c + 1) & TailBit) != 0
              if hasTail && targetCols >= 2 then
                if outCol >= targetCols then advanceRow()
                else if outCol == targetCols - 1 then
                  // Leave final column empty spacer and wrap wide glyph atomically.
                  curOut.setCell(outCol, 0, TermColor.Default, TermColor.Default, 0)
                  advanceRow()
                curOut.setCell(outCol, cp, fg, bg, f)
                curOut.setCell(
                  outCol + 1,
                  0,
                  src.fg(c + 1),
                  src.bg(c + 1),
                  src.flags(c + 1) | TailBit
                )
                assignPointsAt(r, c, outRowIdx, outCol)
                assignPointsAt(r, c + 1, outRowIdx, outCol + 1)
                outCol += 2
                c += 2
              else if hasTail then
                // targetCols == 1: cannot fit 2-column glyph, strip wide bits cleanly.
                if outCol >= 1 then advanceRow()
                curOut.setCell(0, cp, fg, bg, f & ~WideBits)
                assignPointsAt(r, c, outRowIdx, 0)
                assignPointsAt(r, c + 1, outRowIdx, 0)
                outCol = 1
                c += 2
              else
                // Unpaired WIDE_LEAD: emit as single-width cell without dangling flag.
                if outCol >= targetCols then advanceRow()
                curOut.setCell(outCol, cp, fg, bg, f & ~LeadBit)
                assignPointsAt(r, c, outRowIdx, outCol)
                outCol += 1
                c += 1
            else if (f & TailBit) != 0 then
              // Orphaned WIDE_TAIL without preceding lead: skip cleanly.
              queuePointsAt(r, c)
              c += 1
            else
              if outCol >= targetCols then advanceRow()
              curOut.setCell(outCol, cp, fg, bg, f)
              assignPointsAt(r, c, outRowIdx, outCol)
              outCol += 1
              c += 1
          // Any tracked points sitting on skipped trailing spacer cols attach to the next cell.
          if rowPointHead(r) != -1 && srcEnd < src.cols then
            var idx = rowPointHead(r)
            while idx != -1 do
              if !assigned(idx) && trackedPoints(idx).col >= srcEnd then
                if r < lastContentRow then pendingPoints += idx
              idx = pointNext(idx)
          r += 1

      curOut.wrapped = trailingWrap

      // Flush pending spacer points and points sitting inside trimmed trailing region.
      if linePoints.nonEmpty then
        val fallbackCol = clampCol(outCol, targetCols)
        var i = 0
        while i < pendingPoints.length do
          val pi = pendingPoints(i)
          remapped(pi) = GridPoint(outRowIdx, fallbackCol)
          assigned(pi) = true
          i += 1
        pendingPoints.clear()

        i = 0
        while i < linePoints.length do
          val pi = linePoints(i)
          if !assigned(pi) then
            val pt = trackedPoints(pi)
            val extra =
              if lastContentRow == -1 then
                math.max(0, pt.col)
              else
                countSkippedColsAfter(rows, lastContentRow, lastContentLen, pt.row, pt.col)
            val mappedCol = clampCol(outCol + extra, targetCols)
            remapped(pi) = GridPoint(outRowIdx, mappedCol)
            assigned(pi) = true
          i += 1

      lineStart = lineEnd + 1

    val finalRows = outRows.toArray
    val maxOutRow = math.max(0, finalRows.length - 1)
    p = 0
    while p < ptCount do
      if !assigned(p) then
        val pt = trackedPoints(p)
        remapped(p) = GridPoint(maxOutRow, clampCol(pt.col, targetCols))
      p += 1

    ReflowResult(finalRows, remapped)

  private def trimLineEndLen(row: GridRow): Int =
    var len = row.cols
    while len > 0 && isTrimmableLineEndCell(row, len - 1) do
      len -= 1
    len

  private def trimWrappedRowLen(row: GridRow, nextRow: GridRow): Int =
    var len = row.cols
    if len > 0 && isWideWrapSpacer(row, len - 1, nextRow) then
      len -= 1
    while len > 0 && row.isDefaultEmptyCell(len - 1) do
      len -= 1
    len

  private inline def isTrimmableLineEndCell(row: GridRow, col: Int): Boolean =
    val cp = row.codepoints(col)
    (cp == 0 || cp == ' '.toInt) &&
      row.fg(col) == TermColor.Default &&
      row.bg(col) == TermColor.Default &&
      row.flags(col) == 0

  private inline def isWideWrapSpacer(row: GridRow, col: Int, nextRow: GridRow): Boolean =
    row.codepoints(col) == 0 &&
      (row.flags(col) & TailBit) == 0 &&
      nextRow.cols > 0 &&
      (nextRow.flags(0) & LeadBit) != 0

  private def countSkippedColsAfter(
      rows: Array[GridRow],
      lastContentRow: Int,
      lastContentLen: Int,
      ptRow: Int,
      ptCol: Int
  ): Int =
    if ptRow < lastContentRow then 0
    else if ptRow == lastContentRow then math.max(0, ptCol - lastContentLen)
    else
      var total = math.max(0, rows(lastContentRow).cols - lastContentLen)
      var r = lastContentRow + 1
      while r < ptRow do
        total += rows(r).cols
        r += 1
      total + math.max(0, ptCol)

  private inline def clampCol(col: Int, cols: Int): Int =
    if col <= 0 then 0
    else if col >= cols then cols - 1
    else col
