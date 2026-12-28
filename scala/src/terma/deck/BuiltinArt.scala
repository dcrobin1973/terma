package terma.deck

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}
import terma.vt.CharWidth

/** Built-in ASCII Terma emblem and safe custom ASCII logo loader for the live fastfetch deck. */
object BuiltinArt:
  val DefaultRows: Int = 5
  val MaxArtWidth: Int = 24

  val Logo: Vector[String] = Vector(
    ".--------.",
    "| >_     |",
    "| TERMA  |",
    "|  ====  |",
    "'--------'"
  )

  /** Loads up to `DefaultRows` lines of custom ASCII art from `path`, falling back to [[Logo]] on any error. */
  def loadAsciiLogo(path: String): Vector[String] =
    if path == null || path.trim.isEmpty then return Logo
    try
      val p = Paths.get(path.trim)
      if !Files.isRegularFile(p) then return Logo
      val raw = new String(Files.readAllBytes(p), StandardCharsets.UTF_8)
      val lines = raw
        .split("\n", -1)
        .toVector
        .map(line => stripTrailingCr(line).replace("\t", "  "))
      val trimmed = trimBlankEdgeLines(lines).take(DefaultRows)
      if trimmed.isEmpty || trimmed.forall(_.trim.isEmpty) then Logo
      else trimmed
    catch
      case _: Exception => Logo

  /** Computes the display column width of `lines`, clamped to `[1, MaxArtWidth]`. */
  def widthOf(lines: Vector[String]): Int =
    var maxW = 0
    var i = 0
    while i < lines.length do
      val w = displayWidth(lines(i))
      if w > maxW then maxW = w
      i += 1
    if maxW <= 0 then 1
    else if maxW > MaxArtWidth then MaxArtWidth
    else maxW

  private def displayWidth(s: String): Int =
    var w = 0
    var i = 0
    while i < s.length do
      val cp = s.codePointAt(i)
      w += math.max(0, CharWidth.width(cp))
      i += Character.charCount(cp)
    w

  private def stripTrailingCr(line: String): String =
    if line.endsWith("\r") then line.substring(0, line.length - 1)
    else line

  private def trimBlankEdgeLines(lines: Vector[String]): Vector[String] =
    var start = 0
    while start < lines.length && lines(start).trim.isEmpty do start += 1
    var end = lines.length
    while end > start && lines(end - 1).trim.isEmpty do end -= 1
    lines.slice(start, end)
