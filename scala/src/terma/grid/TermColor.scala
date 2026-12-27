package terma.grid

/** Zero-allocation packed `Int` semantic terminal color encoding.
  *
  * Bit layout (bits 24..25 hold the tag):
  *   - `0` (`0x00000000`): `Default` (inherits terminal default fg or transparent bg)
  *   - `1` (`0x010000XX`): `Indexed(0..255)` (covers ANSI `0..15` and xterm-256 `16..255`)
  *   - `2` (`0x02RRGGBB`): 24-bit truecolor `Rgb(r, g, b)`
  *
  * Palette arrays passed to [[resolveRgba]] store `0xRRGGBBAA` colors; resolved
  * explicit colors (Indexed/ANSI/RGB) are always emitted opaque (`0xRRGGBBFF`).
  * When `encoded` is [[Default]], [[resolveRgba]] returns `defaultRgba` unchanged
  * so callers can pass `0x00000000` for backgrounds (alpha = 0 signals Zig's
  * renderer to inherit pane background opacity per Spec §5.2).
  */
object TermColor:
  private inline val TagShift = 24
  private inline val TagMask = 0x3

  inline val TagDefault = 0
  inline val TagIndexed = 1
  inline val TagRgb = 2

  val Default: Int = 0

  inline def ansi(index: Int): Int =
    (TagIndexed << TagShift) | (index & 0x0F)

  inline def indexed(index: Int): Int =
    (TagIndexed << TagShift) | (index & 0xFF)

  inline def rgb(r: Int, g: Int, b: Int): Int =
    (TagRgb << TagShift) | ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF)

  inline def tag(encoded: Int): Int =
    (encoded >>> TagShift) & TagMask

  inline def isDefault(encoded: Int): Boolean =
    tag(encoded) == TagDefault

  inline def isIndexed(encoded: Int): Boolean =
    tag(encoded) == TagIndexed

  inline def isRgb(encoded: Int): Boolean =
    tag(encoded) == TagRgb

  inline def indexOf(encoded: Int): Int =
    encoded & 0xFF

  /** Resolves a packed semantic color into `0xRRGGBBAA`.
    *
    * @param encoded     packed color from [[Default]], [[ansi]], [[indexed]], or [[rgb]]
    * @param palette     active theme palette in `0xRRGGBBAA` format (indices `0..255`)
    * @param defaultRgba RGBA returned when `encoded` is [[Default]] (use `0x00000000` for bg)
    */
  def resolveRgba(encoded: Int, palette: Array[Int], defaultRgba: Int): Int =
    tag(encoded) match
      case TagDefault =>
        defaultRgba
      case TagIndexed =>
        val idx = encoded & 0xFF
        if palette != null && idx < palette.length then palette(idx) | 0xFF
        else if idx >= 16 then xterm256FallbackRgba(idx)
        else defaultRgba
      case TagRgb =>
        ((encoded & 0x00FFFFFF) << 8) | 0xFF
      case _ =>
        defaultRgba

  private def xterm256FallbackRgba(idx: Int): Int =
    if idx < 232 then
      val c = idx - 16
      val r = cubeComponent(c / 36)
      val g = cubeComponent((c / 6) % 6)
      val b = cubeComponent(c % 6)
      (r << 24) | (g << 16) | (b << 8) | 0xFF
    else
      val v = 8 + (idx - 232) * 10
      (v << 24) | (v << 16) | (v << 8) | 0xFF

  private def cubeComponent(level: Int): Int =
    if level == 0 then 0 else 55 + level * 40
