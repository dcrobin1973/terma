package terma.vt

import scala.collection.mutable.ArrayBuffer

class VtParserSpec extends munit.FunSuite:

  private case class RecordedCsi(
      params: List[Int],
      subparamMask: Int,
      intermediates: Int,
      finalByte: Int
  )

  private case class RecordedDcs(
      params: List[Int],
      subparamMask: Int,
      intermediates: Int,
      finalByte: Int
  )

  private def feedAll(bytes: Array[Byte], chunkSize: Int = -1): List[VtAction] =
    val parser = new VtParser()
    val out = ArrayBuffer.empty[VtAction]
    val handler: VtAction => Unit =
      case VtAction.CsiDispatch(params, count, mask, inter, fin) =>
        out += VtAction.CsiDispatch(params.slice(0, count), count, mask, inter, fin)
      case VtAction.DcsHook(params, count, mask, inter, fin) =>
        out += VtAction.DcsHook(params.slice(0, count), count, mask, inter, fin)
      case other =>
        out += other
    if chunkSize <= 0 || bytes.isEmpty then
      parser.feed(bytes, 0, bytes.length, handler)
    else
      var off = 0
      while off < bytes.length do
        val n = math.min(chunkSize, bytes.length - off)
        parser.feed(bytes, off, n, handler)
        off += n
    out.toList

  private def csisOf(actions: List[VtAction]): List[RecordedCsi] =
    actions.collect:
      case VtAction.CsiDispatch(params, count, mask, inter, fin) =>
        RecordedCsi(params.take(count).toList, mask, inter, fin)

  private def dcsHooksOf(actions: List[VtAction]): List[RecordedDcs] =
    actions.collect:
      case VtAction.DcsHook(params, count, mask, inter, fin) =>
        RecordedDcs(params.take(count).toList, mask, inter, fin)

  private def utf8(s: String): Array[Byte] =
    s.getBytes(java.nio.charset.StandardCharsets.UTF_8)

  private def codepointsOf(actions: List[VtAction]): List[Int] =
    actions.collect:
      case VtAction.Print(cp) => cp

  test("1. split multi-byte UTF-8 decodes identically across 1-byte chunks and whole buffer"):
    val sample = "日本語\uE0B0✓ok"
    val bytes = utf8(sample)
    val whole = codepointsOf(feedAll(bytes, chunkSize = bytes.length))
    val oneByOne = codepointsOf(feedAll(bytes, chunkSize = 1))
    val expected = List(
      0x65E5, // 日
      0x672C, // 本
      0x8A9E, // 語
      0xE0B0, // Nerd Font powerline arrow
      0x2713, // ✓ (UTF-8 E2 9C 93 - contains byte 0x9C)
      'o'.toInt,
      'k'.toInt
    )
    assertEquals(whole, expected)
    assertEquals(oneByOne, expected)

    // Also test Utf8Decoder directly byte-by-byte
    val dec = new Utf8Decoder()
    val decoded = ArrayBuffer.empty[Int]
    var i = 0
    while i < bytes.length do
      val cp = dec.feed(bytes(i))
      if cp >= 0 then decoded += cp
      i += 1
    assertEquals(decoded.toList, expected)

  test("2. invalid UTF-8 emits U+FFFD and recovers cleanly without eating valid lead bytes"):
    // Standalone invalid bytes followed by ASCII
    val standalone = Array[Byte](0xFF.toByte, 0x80.toByte, 'A'.toByte)
    assertEquals(codepointsOf(feedAll(standalone)), List(0xFFFD, 0xFFFD, 'A'.toInt))

    // Truncated 3-byte lead followed directly by ASCII (must NOT eat 'A')
    val truncatedAscii = Array[Byte](0xE6.toByte, 'A'.toByte)
    assertEquals(codepointsOf(feedAll(truncatedAscii, chunkSize = 1)), List(0xFFFD, 'A'.toInt))

    // Truncated lead followed directly by a valid 2-byte UTF-8 sequence (é = C3 A9)
    val truncatedUtf8 = Array[Byte](0xE6.toByte, 0xC3.toByte, 0xA9.toByte)
    assertEquals(codepointsOf(feedAll(truncatedUtf8, chunkSize = 1)), List(0xFFFD, 0x00E9))

    // Overlong 2-byte encoding of '/' (C0 AF)
    val overlong2 = Array[Byte](0xC0.toByte, 0xAF.toByte, 'x'.toByte)
    assertEquals(codepointsOf(feedAll(overlong2)), List(0xFFFD, 0xFFFD, 'x'.toInt))

    // Overlong 3-byte encoding of '/' (E0 80 AF)
    val overlong3 = Array[Byte](0xE0.toByte, 0x80.toByte, 0xAF.toByte, 'y'.toByte)
    assertEquals(codepointsOf(feedAll(overlong3)), List(0xFFFD, 0xFFFD, 0xFFFD, 'y'.toInt))

    // Overlong 4-byte encoding (F0 80 80 AF)
    val overlong4 = Array[Byte](0xF0.toByte, 0x80.toByte, 0x80.toByte, 0xAF.toByte, 'z'.toByte)
    assertEquals(codepointsOf(feedAll(overlong4)), List(0xFFFD, 0xFFFD, 0xFFFD, 0xFFFD, 'z'.toInt))

    // UTF-16 surrogate half U+D800 (ED A0 80) and U+DFFF (ED BF BF)
    val surrogateLo = Array[Byte](0xED.toByte, 0xA0.toByte, 0x80.toByte, 's'.toByte)
    assertEquals(codepointsOf(feedAll(surrogateLo)), List(0xFFFD, 0xFFFD, 0xFFFD, 's'.toInt))
    val surrogateHi = Array[Byte](0xED.toByte, 0xBF.toByte, 0xBF.toByte, 't'.toByte)
    assertEquals(codepointsOf(feedAll(surrogateHi)), List(0xFFFD, 0xFFFD, 0xFFFD, 't'.toInt))

    // Codepoint > U+10FFFF (U+110000 = F4 90 80 80)
    val aboveMax = Array[Byte](0xF4.toByte, 0x90.toByte, 0x80.toByte, 0x80.toByte, '!'.toByte)
    assertEquals(codepointsOf(feedAll(aboveMax)), List(0xFFFD, 0xFFFD, 0xFFFD, 0xFFFD, '!'.toInt))

    // Valid boundary codepoints: U+0080, U+0800, U+D7FF, U+E000, U+10000, U+10FFFF
    val boundaries = new String(Array(0x0080, 0x0800, 0xD7FF, 0xE000, 0x10000, 0x10FFFF), 0, 6)
    assertEquals(
      codepointsOf(feedAll(utf8(boundaries), chunkSize = 1)),
      List(0x0080, 0x0800, 0xD7FF, 0xE000, 0x10000, 0x10FFFF)
    )

  test("3. CharWidth classifies variation selectors, combining marks, CJK wide, ASCII, and Nerd Font PUA"):
    assertEquals(CharWidth.width(0xFE0E), 0)
    assertEquals(CharWidth.width(0xFE0F), 0)
    assertEquals(CharWidth.width(0x0301), 0)
    assertEquals(CharWidth.width(0x200D), 0) // ZWJ
    assertEquals(CharWidth.width(0x3099), 0) // Combining katakana-hiragana voiced sound mark
    assertEquals(CharWidth.width(0xE0100), 0) // Variation selector supplement
    assertEquals(CharWidth.width(0x0000), 0) // C0 control

    assertEquals(CharWidth.width(0x4E2D), 2) // 中
    assertEquals(CharWidth.width(0x65E5), 2) // 日
    assertEquals(CharWidth.width(0xFF21), 2) // Fullwidth A
    assertEquals(CharWidth.width(0xAC00), 2) // Hangul GA

    assertEquals(CharWidth.width('A'.toInt), 1)
    assertEquals(CharWidth.width(' '.toInt), 1)
    assertEquals(CharWidth.width(0xE0B0), 1) // Nerd Font PUA (BMP)
    assertEquals(CharWidth.width(0xF000), 1) // Nerd Font PUA (BMP)
    assertEquals(CharWidth.width(0xF0001), 1) // Nerd Font PUA (Plane 15)
    assertEquals(CharWidth.width(0xFF61), 1) // Halfwidth katakana

  test("4. split CSI sequence and colon subparam SGR emit exact CsiDispatch params"):
    val parser = new VtParser()
    val recorded = ArrayBuffer.empty[RecordedCsi]
    val handler: VtAction => Unit =
      case VtAction.CsiDispatch(params, count, mask, inter, fin) =>
        recorded += RecordedCsi(params.slice(0, count).toList, mask, inter, fin)
      case _ => ()

    val part1 = utf8("\u001b[38;2;")
    val part2 = utf8("120;200;255m")
    parser.feed(part1, 0, part1.length, handler)
    assertEquals(recorded.length, 0)
    parser.feed(part2, 0, part2.length, handler)
    assertEquals(
      recorded.toList,
      List(RecordedCsi(List(38, 2, 120, 200, 255), 0, 0, 'm'.toInt))
    )

    // Colon subparam SGR: \x1b[38:2::120:200:255m
    val colonActions = feedAll(utf8("\u001b[38:2::120:200:255m"), chunkSize = 1)
    assertEquals(
      csisOf(colonActions),
      List(RecordedCsi(List(38, 2, 0, 120, 200, 255), 0b111110, 0, 'm'.toInt))
    )

    // Mixed semicolon and colon: \x1b[1;38:2::120:200:255;4:3m
    val mixed = feedAll(utf8("\u001b[1;38:2::120:200:255;4:3m"))
    val expectedMask = (1 << 2) | (1 << 3) | (1 << 4) | (1 << 5) | (1 << 6) | (1 << 8)
    assertEquals(
      csisOf(mixed),
      List(RecordedCsi(List(1, 38, 2, 0, 120, 200, 255, 4, 3), expectedMask, 0, 'm'.toInt))
    )

    // Private mode prefix '?' stored in intermediates
    val priv = feedAll(utf8("\u001b[?25h"))
    assertEquals(csisOf(priv), List(RecordedCsi(List(25), 0, '?'.toInt, 'h'.toInt)))

    // Empty CSI parameter list
    assertEquals(csisOf(feedAll(utf8("\u001b[m"))), List(RecordedCsi(Nil, 0, 0, 'm'.toInt)))
    assertEquals(csisOf(feedAll(utf8("\u001b[;m"))), List(RecordedCsi(List(0, 0), 0, 0, 'm'.toInt)))

  test("5. OSC title terminated by BEL and ST emits OscDispatch(0, \"terma\")"):
    val bel = feedAll(utf8("\u001b]0;terma\u0007"))
    assertEquals(bel, List(VtAction.OscDispatch(0, "terma")))

    val st = feedAll(utf8("\u001b]0;terma\u001b\\"), chunkSize = 1)
    assertEquals(st, List(VtAction.OscDispatch(0, "terma")))

    // UTF-8 title and extra semicolons preserved in payload
    val utf8Title = feedAll(utf8("\u001b]2;日本語;title\u0007"), chunkSize = 1)
    assertEquals(utf8Title, List(VtAction.OscDispatch(2, "日本語;title")))

    // Interrupted OSC followed by CSI does not emit a bogus OSC
    val interruptedOsc = feedAll(utf8("\u001b]0;partial\u001b[3m"))
    assertEquals(interruptedOsc.collect { case o: VtAction.OscDispatch => o }, Nil)
    assertEquals(csisOf(interruptedOsc), List(RecordedCsi(List(3), 0, 0, 'm'.toInt)))

  test("6. interrupted escape resets cleanly to the new CSI without corruption"):
    val actions = feedAll(utf8("\u001b[1;2\u001b[3m"))
    assertEquals(csisOf(actions), List(RecordedCsi(List(3), 0, 0, 'm'.toInt)))

    // Also test CAN (0x18) aborting CSI and returning to Ground
    val cancelled = feedAll(utf8("\u001b[1;2\u0018ok"))
    assertEquals(csisOf(cancelled), Nil)
    assertEquals(cancelled.collect { case VtAction.Execute(b) => b }, List(0x18))
    assertEquals(codepointsOf(cancelled), List('o'.toInt, 'k'.toInt))

  test("7. ESC, DCS hook/put/unhook, and SOS/PM/APC ignore work per VT500"):
    val esc = feedAll(utf8("\u001b(B"))
    assertEquals(esc, List(VtAction.EscDispatch('('.toInt, 'B'.toInt)))

    val dcs = feedAll(utf8("\u001bP1;2qabc\u001b\\"))
    assertEquals(dcsHooksOf(dcs), List(RecordedDcs(List(1, 2), 0, 0, 'q'.toInt)))
    assertEquals(dcs.collect { case VtAction.DcsPut(b) => b }, List('a'.toInt, 'b'.toInt, 'c'.toInt))
    assert(dcs.contains(VtAction.DcsUnhook))
    assertEquals(dcs.last, VtAction.EscDispatch(0, '\\'.toInt))

    // SOS/PM/APC strings are swallowed until ESC \
    val apc = feedAll(utf8("\u001b_ignored payload\u001b\\A"))
    assertEquals(codepointsOf(apc), List('A'.toInt))
