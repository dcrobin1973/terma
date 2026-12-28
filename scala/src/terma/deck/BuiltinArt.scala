package terma.deck

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}
import terma.vt.CharWidth

/** Built-in ASCII Terma emblem and safe custom ASCII logo loader for the live fastfetch deck. */
object BuiltinArt:
  val DefaultRows: Int = 5
  val MaxArtWidth: Int = 24
  val MaxLogoBytes: Long = 65536L

  val Logo: Vector[String] = Vector(
    ".--------.",
    "| >_     |",
    "| TERMA  |",
    "|  ====  |",
    "'--------'"
  )

  /** Expands a leading `~` or `~/` using `home`. */
  def expandHome(rawPath: String, home: String): String =
    if rawPath == null then ""
    else
      val trimmed = rawPath.trim
      if trimmed == "~" && home.nonEmpty then home
      else if trimmed.startsWith("~/") && home.nonEmpty then home + trimmed.substring(1)
      else trimmed

  /** Loads up to `DefaultRows` lines of custom ASCII art from `path` (expanding leading `~/`),
    * rejecting files larger than `MaxLogoBytes` and falling back to [[Logo]] with a stderr warning on error.
    */
  def loadAsciiLogo(
      path: String,
      homeDir: String = sys.env.getOrElse("HOME", "")
  ): Vector[String] =
    val expanded = expandHome(path, homeDir)
    if expanded.isEmpty then return Logo
    try
      val p = Paths.get(expanded)
      if !Files.isRegularFile(p) then
        System.err.println(
          s"[terma] Warning: ASCII logo file '$expanded' does not exist or is not a regular file; falling back to built-in logo"
        )
        return Logo
      val size = Files.size(p)
      if size > MaxLogoBytes then
        System.err.println(
          s"[terma] Warning: ASCII logo file '$expanded' exceeds $MaxLogoBytes bytes ($size bytes); falling back to built-in logo"
        )
        return Logo
      val limit = MaxLogoBytes.toInt
      val buf = new Array[Byte](limit + 1)
      var total = 0
      val in = Files.newInputStream(p)
      try
        var n = in.read(buf, total, buf.length - total)
        while n > 0 && total < buf.length do
          total += n
          if total < buf.length then
            n = in.read(buf, total, buf.length - total)
      finally in.close()
      if total > limit then
        System.err.println(
          s"[terma] Warning: ASCII logo file '$expanded' exceeds $MaxLogoBytes bytes; falling back to built-in logo"
        )
        return Logo
      val raw = new String(buf, 0, total, StandardCharsets.UTF_8)
      val lines = raw
        .split("\n", -1)
        .toVector
        .map(line => stripTrailingCr(line).replace("\t", "  "))
      val trimmed = trimBlankEdgeLines(lines).take(DefaultRows)
      if trimmed.isEmpty || trimmed.forall(_.trim.isEmpty) then
        System.err.println(
          s"[terma] Warning: ASCII logo file '$expanded' is empty; falling back to built-in logo"
        )
        Logo
      else trimmed
    catch
      case e: Exception =>
        val reason = Option(e.getMessage).getOrElse(e.getClass.getSimpleName)
        System.err.println(
          s"[terma] Warning: failed to load ASCII logo '$expanded': $reason; falling back to built-in logo"
        )
        Logo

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
