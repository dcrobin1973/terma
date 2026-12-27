package terma.grid

/** Unboxed terminal grid row storing parallel primitive arrays (zero heap objects per cell).
  *
  * Empty and wide-char continuation cells use `codepoints(c) == 0`.
  * `wrapped == true` indicates this row soft-wraps onto the immediately following row.
  */
final class GridRow(val cols: Int):
  private val safeCols: Int = if cols < 0 then 0 else cols

  val codepoints: Array[Int] = new Array[Int](safeCols)
  val fg: Array[Int] = new Array[Int](safeCols)
  val bg: Array[Int] = new Array[Int](safeCols)
  val flags: Array[Int] = new Array[Int](safeCols)
  var wrapped: Boolean = false
  var dirty: Boolean = true

  def clear(fillBg: Int = TermColor.Default, fillFg: Int = TermColor.Default): Unit =
    var c = 0
    while c < safeCols do
      codepoints(c) = 0
      fg(c) = fillFg
      bg(c) = fillBg
      flags(c) = 0
      c += 1
    wrapped = false
    dirty = true

  def clearRange(
      startCol: Int,
      endColExclusive: Int,
      fillBg: Int = TermColor.Default,
      fillFg: Int = TermColor.Default
  ): Unit =
    val from = if startCol < 0 then 0 else startCol
    val to = if endColExclusive > safeCols then safeCols else endColExclusive
    var c = from
    while c < to do
      codepoints(c) = 0
      fg(c) = fillFg
      bg(c) = fillBg
      flags(c) = 0
      c += 1
    if from < to then dirty = true

  def setCell(col: Int, cp: Int, fgColor: Int, bgColor: Int, cellFlags: Int): Unit =
    if col >= 0 && col < safeCols then
      codepoints(col) = cp
      fg(col) = fgColor
      bg(col) = bgColor
      flags(col) = cellFlags
      dirty = true

  def copyFrom(src: GridRow): Unit =
    val copyLen = math.min(safeCols, src.cols)
    if copyLen > 0 then
      System.arraycopy(src.codepoints, 0, codepoints, 0, copyLen)
      System.arraycopy(src.fg, 0, fg, 0, copyLen)
      System.arraycopy(src.bg, 0, bg, 0, copyLen)
      System.arraycopy(src.flags, 0, flags, 0, copyLen)
    if copyLen < safeCols then
      clearRange(copyLen, safeCols)
    wrapped = src.wrapped
    dirty = true

  def copyCellFrom(dstCol: Int, src: GridRow, srcCol: Int): Unit =
    if dstCol >= 0 && dstCol < safeCols && srcCol >= 0 && srcCol < src.cols then
      codepoints(dstCol) = src.codepoints(srcCol)
      fg(dstCol) = src.fg(srcCol)
      bg(dstCol) = src.bg(srcCol)
      flags(dstCol) = src.flags(srcCol)
      dirty = true

  inline def isDefaultEmptyCell(col: Int): Boolean =
    codepoints(col) == 0 && fg(col) == TermColor.Default && bg(col) == TermColor.Default && flags(col) == 0

  def lastNonEmptyCol(): Int =
    var c = safeCols - 1
    while c >= 0 && isDefaultEmptyCell(c) do
      c -= 1
    c
