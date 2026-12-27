package terma.vt

object Utf8Decoder:
  inline val ReplacementChar = 0xFFFD

/** Streaming byte-by-byte UTF-8 decoder enforcing Unicode Table 3-7 / RFC 3629
  * validity (rejects overlong encodings, UTF-16 surrogates U+D800..U+DFFF, and
  * codepoints > U+10FFFF).
  *
  * When an unexpected byte interrupts an in-progress multi-byte sequence,
  * [[feed]] resets to the initial state, sets [[needsReconsume]] to `true`, and
  * returns [[Utf8Decoder.ReplacementChar]] so callers such as [[VtParser]] can
  * re-feed the interrupting byte without swallowing a valid lead byte.
  */
final class Utf8Decoder:
  private var codepoint: Int = 0
  private var remaining: Int = 0
  private var lower: Int = 0x80
  private var upper: Int = 0xBF
  private var _reconsume: Boolean = false

  def isIncomplete: Boolean = remaining > 0
  def needsReconsume: Boolean = _reconsume

  def reset(): Unit =
    codepoint = 0
    remaining = 0
    lower = 0x80
    upper = 0xBF
    _reconsume = false

  /** Feed one byte.
    *
    * @return decoded Unicode codepoint (`0..0x10FFFF`), `-1` if more bytes are
    *         needed, or `0xFFFD` on an invalid sequence.
    */
  def feed(byte: Byte): Int =
    val b = byte & 0xFF
    _reconsume = false

    if remaining == 0 then
      if b < 0x80 then b
      else if b >= 0xC2 && b <= 0xDF then
        codepoint = b & 0x1F
        remaining = 1
        lower = 0x80
        upper = 0xBF
        -1
      else if b == 0xE0 then
        codepoint = 0
        remaining = 2
        lower = 0xA0 // Reject overlong 3-byte (< U+0800)
        upper = 0xBF
        -1
      else if (b >= 0xE1 && b <= 0xEC) || b == 0xEE || b == 0xEF then
        codepoint = b & 0x0F
        remaining = 2
        lower = 0x80
        upper = 0xBF
        -1
      else if b == 0xED then
        codepoint = 0x0D
        remaining = 2
        lower = 0x80
        upper = 0x9F // Reject UTF-16 surrogates (U+D800..U+DFFF)
        -1
      else if b == 0xF0 then
        codepoint = 0
        remaining = 3
        lower = 0x90 // Reject overlong 4-byte (< U+10000)
        upper = 0xBF
        -1
      else if b >= 0xF1 && b <= 0xF3 then
        codepoint = b & 0x07
        remaining = 3
        lower = 0x80
        upper = 0xBF
        -1
      else if b == 0xF4 then
        codepoint = 0x04
        remaining = 3
        lower = 0x80
        upper = 0x8F // Reject codepoints > U+10FFFF
        -1
      else Utf8Decoder.ReplacementChar
    else if b < lower || b > upper then
      reset()
      _reconsume = true
      Utf8Decoder.ReplacementChar
    else
      lower = 0x80
      upper = 0xBF
      codepoint = (codepoint << 6) | (b & 0x3F)
      remaining -= 1
      if remaining == 0 then
        val result = codepoint
        codepoint = 0
        result
      else -1
