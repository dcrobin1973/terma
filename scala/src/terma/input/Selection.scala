package terma.input

import scala.scalanative.unsigned.*
import terma.ffi.TermaAbi
import terma.grid.{GridPoint, ScreenBuffer, SelectionSpan}

/** Mutable mouse text selection state in inclusive absolute logical [[GridPoint]] coordinates.
  *
  * Row `0` addresses the oldest retained row in scrollback history; `historySize + screenRow`
  * addresses active viewport row `screenRow`. Reuses `terma.grid.{GridPoint, SelectionSpan}`.
  */
final class Selection:
  private val TailBit: Int = TermaAbi.FlagWideTail.toInt

  private var anchor: Option[GridPoint] = None
  private var focus: Option[GridPoint] = None
  private var dragging: Boolean = false

  def isDragging: Boolean = dragging

  def startDrag(point: GridPoint): Unit =
    anchor = Some(point)
    focus = Some(point)
    dragging = true

  def updateDrag(point: GridPoint): Unit =
    if dragging then
      focus = Some(point)

  def endDrag(): Unit =
    dragging = false

  def endDrag(point: GridPoint): Unit =
    if dragging then
      focus = Some(point)
    dragging = false

  def setSpan(span: Option[SelectionSpan]): Unit =
    dragging = false
    span match
      case Some(s) =>
        anchor = Some(s.start)
        focus = Some(s.end)
      case None =>
        anchor = None
        focus = None

  def clear(): Unit =
    anchor = None
    focus = None
    dragging = false

  def currentSpan: Option[SelectionSpan] =
    (anchor, focus) match
      case (Some(a), Some(f)) => Some(SelectionSpan(a, f))
      case _                  => None

  /** Extracts selected text from `screen`, joining soft-wrapped rows without inserting `\n`.
    *
    * Hard line breaks (`!row.wrapped`) insert `\n` and trim trailing empty/space cells.
    * Soft-wrapped rows preserve literal trailing spaces while stripping empty cells (such as
    * right-margin wide-glyph wrap spacers). Interior empty cells emit spaces to preserve
    * column spacing, and `WIDE_TAIL` continuation cells are skipped cleanly.
    */
  def extractText(screen: ScreenBuffer): String =
    val span = currentSpan match
      case Some(s) => s
      case None    => return ""

    val totalLines = screen.totalLines
    val cols = screen.cols
    if totalLines <= 0 || cols <= 0 then return ""

    val (rawStart, rawEnd) = span.normalized
    if rawEnd.row < 0 || rawStart.row >= totalLines then return ""

    val startRow = if rawStart.row < 0 then 0 else rawStart.row
    val startCol = if rawStart.row < 0 then 0 else clampInt(rawStart.col, 0, cols - 1)
    val endRow = if rawEnd.row >= totalLines then totalLines - 1 else rawEnd.row
    val endCol = if rawEnd.row >= totalLines then cols - 1 else clampInt(rawEnd.col, 0, cols - 1)

    if startRow > endRow || (startRow == endRow && startCol > endCol) then return ""

    val sb = new java.lang.StringBuilder()
    var r = startRow
    while r <= endRow do
      val row = screen.rowAtLogical(r)
      val cStart = if r == startRow then startCol else 0
      val cEnd = if r == endRow then math.min(endCol, row.cols - 1) else row.cols - 1
      val softWrapJoin = r < endRow && row.wrapped

      var lastEmitCol = cEnd
      if softWrapJoin then
        // Preserve literal trailing spaces on soft-wrapped rows; trim only empty/spacer cells.
        while lastEmitCol >= cStart && row.codepoints(lastEmitCol) == 0 do
          lastEmitCol -= 1
      else
        while lastEmitCol >= cStart && isTrailingTrimCell(row.codepoints(lastEmitCol)) do
          lastEmitCol -= 1

      var c = cStart
      while c <= lastEmitCol do
        val cp = row.codepoints(c)
        if (row.flags(c) & TailBit) != 0 then
          ()
        else if cp == 0 then
          sb.append(' ')
        else
          sb.appendCodePoint(cp)
        c += 1

      if r < endRow && !row.wrapped then
        sb.append('\n')
      r += 1

    sb.toString

  private inline def isTrailingTrimCell(cp: Int): Boolean =
    cp == 0 || cp == ' '.toInt

  private inline def clampInt(v: Int, lo: Int, hi: Int): Int =
    if v < lo then lo
    else if v > hi then hi
    else v
