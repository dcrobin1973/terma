package terma.config

/** Built-in or user-overridden terminal color palette.
  *
  * All `*Rgb` fields and `ansi16` entries store 24-bit `0xRRGGBB` colors.
  * [[fullPalette256]] expands `ansi16` plus the xterm-256 cube and grayscale ramp
  * into 256 `0xRRGGBBAA` entries (with `AA = 0xFF`) compatible with
  * `terma.grid.TermColor.resolveRgba`.
  */
final case class Theme(
    name: String,
    bgRgb: Int,
    fgRgb: Int,
    cursorRgb: Int,
    accentRgb: Int,
    borderRgb: Int,
    ansi16: Array[Int]
):
  require(ansi16 != null && ansi16.length == 16, "Theme.ansi16 must contain exactly 16 entries")

  lazy val fullPalette256: Array[Int] =
    val pal = new Array[Int](256)
    var i = 0
    while i < 16 do
      pal(i) = ((ansi16(i) & 0x00ffffff) << 8) | 0xff
      i += 1
    while i < 232 do
      val c = i - 16
      val r = Theme.cubeComponent(c / 36)
      val g = Theme.cubeComponent((c / 6) % 6)
      val b = Theme.cubeComponent(c % 6)
      pal(i) = (r << 24) | (g << 16) | (b << 8) | 0xff
      i += 1
    while i < 256 do
      val v = 8 + (i - 232) * 10
      pal(i) = (v << 24) | (v << 16) | (v << 8) | 0xff
      i += 1
    pal

  def fgRgba: Int = Theme.withAlpha(fgRgb, 1.0f)
  def cursorRgba: Int = Theme.withAlpha(cursorRgb, 1.0f)
  def accentRgba: Int = Theme.withAlpha(accentRgb, 1.0f)
  def borderRgba: Int = Theme.withAlpha(borderRgb, 1.0f)
  def bgRgba(opacity: Float): Int = Theme.withAlpha(bgRgb, opacity)

  override def equals(other: Any): Boolean = other match
    case that: Theme =>
      name == that.name &&
      bgRgb == that.bgRgb &&
      fgRgb == that.fgRgb &&
      cursorRgb == that.cursorRgb &&
      accentRgb == that.accentRgb &&
      borderRgb == that.borderRgb &&
      Theme.arraysEqual(ansi16, that.ansi16)
    case _ => false

  override def hashCode(): Int =
    var h = name.hashCode
    h = 31 * h + bgRgb
    h = 31 * h + fgRgb
    h = 31 * h + cursorRgb
    h = 31 * h + accentRgb
    h = 31 * h + borderRgb
    var i = 0
    while i < ansi16.length do
      h = 31 * h + ansi16(i)
      i += 1
    h

object Theme:
  val TokyoNight: Theme = Theme(
    name = "tokyo-night",
    bgRgb = 0x1a1b26,
    fgRgb = 0xc0caf5,
    cursorRgb = 0xc0caf5,
    accentRgb = 0x7aa2f7,
    borderRgb = 0x292e42,
    ansi16 = Array(
      0x15161e, 0xf7768e, 0x9ece6a, 0xe0af68,
      0x7aa2f7, 0xbb9af7, 0x7dcfff, 0xa9b1d6,
      0x414868, 0xf7768e, 0x9ece6a, 0xe0af68,
      0x7aa2f7, 0xbb9af7, 0x7dcfff, 0xc0caf5
    )
  )

  val CatppuccinMocha: Theme = Theme(
    name = "catppuccin-mocha",
    bgRgb = 0x1e1e2e,
    fgRgb = 0xcdd6f4,
    cursorRgb = 0xf5e0dc,
    accentRgb = 0x89b4fa,
    borderRgb = 0x45475a,
    ansi16 = Array(
      0x45475a, 0xf38ba8, 0xa6e3a1, 0xf9e2af,
      0x89b4fa, 0xf5c2e7, 0x94e2d5, 0xbac2de,
      0x585b70, 0xf38ba8, 0xa6e3a1, 0xf9e2af,
      0x89b4fa, 0xf5c2e7, 0x94e2d5, 0xa6adc8
    )
  )

  val GruvboxDark: Theme = Theme(
    name = "gruvbox-dark",
    bgRgb = 0x282828,
    fgRgb = 0xebdbb2,
    cursorRgb = 0xebdbb2,
    accentRgb = 0xfe8019,
    borderRgb = 0x504945,
    ansi16 = Array(
      0x282828, 0xcc241d, 0x98971a, 0xd79921,
      0x458588, 0xb16286, 0x689d6a, 0xa89984,
      0x928374, 0xfb4934, 0xb8bb26, 0xfabd2f,
      0x83a598, 0xd3869b, 0x8ec07c, 0xebdbb2
    )
  )

  val presets: Map[String, Theme] = Map(
    TokyoNight.name -> TokyoNight,
    CatppuccinMocha.name -> CatppuccinMocha,
    GruvboxDark.name -> GruvboxDark
  )

  def findByName(name: String): Option[Theme] =
    if name == null then None
    else presets.get(asciiLower(name.trim))

  def byName(name: String): Theme =
    findByName(name).getOrElse(TokyoNight)

  /** Packs a 24-bit `0xRRGGBB` color and `0.0..1.0` opacity into `0xRRGGBBAA`. */
  def withAlpha(rgb24: Int, opacity: Float): Int =
    val clamped =
      if opacity.isNaN then 1.0f
      else math.max(0.0f, math.min(1.0f, opacity))
    val alpha = math.round(clamped * 255.0f) & 0xff
    ((rgb24 & 0x00ffffff) << 8) | alpha

  /** Parses `#RRGGBB` into a 24-bit `0xRRGGBB` integer. */
  def parseHexColor(raw: String): Either[String, Int] =
    if raw == null then Left("Color value cannot be null")
    else
      val s = raw.trim
      if s.length != 7 || s.charAt(0) != '#' then
        Left(s"Invalid hex color '$raw': expected '#RRGGBB'")
      else
        var acc = 0
        var i = 1
        while i < 7 do
          val nibble = hexDigit(s.charAt(i))
          if nibble < 0 then
            return Left(s"Invalid hex color '$raw': non-hex digit '${s.charAt(i)}'")
          acc = (acc << 4) | nibble
          i += 1
        Right(acc)

  private[config] def asciiLower(s: String): String =
    val len = s.length
    var i = 0
    while i < len do
      val ch = s.charAt(i)
      if ch >= 'A' && ch <= 'Z' then
        val sb = new java.lang.StringBuilder(len)
        sb.append(s, 0, i)
        var j = i
        while j < len do
          val c = s.charAt(j)
          sb.append(if c >= 'A' && c <= 'Z' then (c + 32).toChar else c)
          j += 1
        return sb.toString
      i += 1
    s

  private def hexDigit(ch: Char): Int =
    if ch >= '0' && ch <= '9' then ch - '0'
    else if ch >= 'a' && ch <= 'f' then ch - 'a' + 10
    else if ch >= 'A' && ch <= 'F' then ch - 'A' + 10
    else -1

  private def cubeComponent(level: Int): Int =
    if level == 0 then 0 else 55 + level * 40

  private def arraysEqual(a: Array[Int], b: Array[Int]): Boolean =
    if a eq b then true
    else if a == null || b == null || a.length != b.length then false
    else
      var i = 0
      while i < a.length do
        if a(i) != b(i) then return false
        i += 1
      true
