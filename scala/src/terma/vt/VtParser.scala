package terma.vt

object VtParser:
  private inline val MaxParams = 32
  private inline val MaxIntermediates = 4
  private inline val MaxOscLength = 65536
  private inline val ParamOverflowCutoff = 214748364 // Int.MaxValue / 10

  // Exact 14 states of Paul Williams' VT500 state machine
  private inline val Ground = 0
  private inline val Escape = 1
  private inline val EscapeIntermediate = 2
  private inline val CsiEntry = 3
  private inline val CsiParam = 4
  private inline val CsiIntermediate = 5
  private inline val CsiIgnore = 6
  private inline val DcsEntry = 7
  private inline val DcsParam = 8
  private inline val DcsIntermediate = 9
  private inline val DcsPassthrough = 10
  private inline val DcsIgnore = 11
  private inline val OscString = 12
  private inline val SosPmApcString = 13

  // Immutable action caches keep ASCII Print, C0 Execute, U+FFFD, and DcsPut zero-allocation
  private val AsciiPrint: Array[VtAction.Print] =
    Array.tabulate(128)(cp => VtAction.Print(cp))
  private val ReplacementPrint: VtAction.Print =
    VtAction.Print(Utf8Decoder.ReplacementChar)
  private val ExecuteCache: Array[VtAction.Execute] =
    Array.tabulate(32)(b => VtAction.Execute(b))
  private val DcsPutCache: Array[VtAction.DcsPut] =
    Array.tabulate(128)(b => VtAction.DcsPut(b))

/** Pure streaming 14-state Paul Williams VT500 parser with UTF-8 decoding in
  * `Ground` and `OscString`, colon subparameter tracking, and reusable
  * primitive parameter/OSC buffers.
  *
  * Raw bytes `0x80..0x9F` are intentionally routed as UTF-8 rather than 8-bit
  * C1 controls so multi-byte sequences containing those bytes (e.g. `✓`, UTF-8
  * `E2 9C 93`) decode without corruption.
  */
final class VtParser:
  import VtParser.*

  private var state: Int = Ground
  private val utf8 = new Utf8Decoder()

  private val params = new Array[Int](MaxParams)
  private var paramCount: Int = 0
  private var currentParam: Int = 0
  private var paramStarted: Boolean = false
  private var nextIsSubparam: Boolean = false
  private var subparamMask: Int = 0

  private var intermediates: Int = 0
  private var intermediateCount: Int = 0
  private var intermediateOverflow: Boolean = false

  private val oscBuf = new java.lang.StringBuilder(256)
  private var oscPendingSt: Boolean = false

  def reset(): Unit =
    state = Ground
    utf8.reset()
    clear()
    oscBuf.setLength(0)
    oscPendingSt = false

  def feed(bytes: Array[Byte], offset: Int, len: Int, handler: VtAction => Unit): Unit =
    var i = offset
    val end = offset + len
    while i < end do
      val b = bytes(i) & 0xFF
      state match
        case Ground             => handleGround(b, handler)
        case Escape             => handleEscape(b, handler)
        case EscapeIntermediate => handleEscapeIntermediate(b, handler)
        case CsiEntry           => handleCsiEntry(b, handler)
        case CsiParam           => handleCsiParam(b, handler)
        case CsiIntermediate    => handleCsiIntermediate(b, handler)
        case CsiIgnore          => handleCsiIgnore(b, handler)
        case DcsEntry           => handleDcsEntry(b, handler)
        case DcsParam           => handleDcsParam(b, handler)
        case DcsIntermediate    => handleDcsIntermediate(b, handler)
        case DcsPassthrough     => handleDcsPassthrough(b, handler)
        case DcsIgnore          => handleDcsIgnore(b, handler)
        case OscString          => handleOscString(b, handler)
        case SosPmApcString     => handleSosPmApcString(b, handler)
      i += 1

  private def clear(): Unit =
    paramCount = 0
    currentParam = 0
    paramStarted = false
    nextIsSubparam = false
    subparamMask = 0
    intermediates = 0
    intermediateCount = 0
    intermediateOverflow = false

  private def collect(b: Int): Unit =
    if intermediateCount < MaxIntermediates then
      intermediates = (intermediates << 8) | b
      intermediateCount += 1
    else intermediateOverflow = true

  private def commitParam(): Unit =
    if paramCount < MaxParams then
      params(paramCount) = currentParam
      if nextIsSubparam then subparamMask |= (1 << paramCount)
      paramCount += 1
    currentParam = 0

  private def collectParam(b: Int): Unit =
    if b >= 0x30 && b <= 0x39 then
      val digit = b - 0x30
      if currentParam < ParamOverflowCutoff ||
        (currentParam == ParamOverflowCutoff && digit <= 7)
      then currentParam = currentParam * 10 + digit
      else currentParam = Int.MaxValue
      paramStarted = true
    else if b == 0x3B then // ';'
      commitParam()
      nextIsSubparam = false
      paramStarted = true
    else if b == 0x3A then // ':'
      commitParam()
      nextIsSubparam = true
      paramStarted = true

  private inline def emitPrint(cp: Int, handler: VtAction => Unit): Unit =
    if cp < 128 then handler(AsciiPrint(cp))
    else if cp == Utf8Decoder.ReplacementChar then handler(ReplacementPrint)
    else handler(VtAction.Print(cp))

  private inline def emitExecute(b: Int, handler: VtAction => Unit): Unit =
    handler(ExecuteCache(b))

  private inline def emitDcsPut(b: Int, handler: VtAction => Unit): Unit =
    handler(DcsPutCache(b))

  private inline def flushGroundUtf8(handler: VtAction => Unit): Unit =
    if utf8.isIncomplete then
      utf8.reset()
      handler(ReplacementPrint)

  private inline def flushOscUtf8(): Unit =
    if utf8.isIncomplete then
      utf8.reset()
      appendOscCodepoint(Utf8Decoder.ReplacementChar)

  private def appendOscCodepoint(cp: Int): Unit =
    val needed = if cp <= 0xFFFF then 1 else 2
    if oscBuf.length() + needed <= MaxOscLength then
      if cp <= 0xFFFF then oscBuf.append(cp.toChar)
      else
        val adj = cp - 0x10000
        oscBuf.append((0xD800 | (adj >> 10)).toChar)
        oscBuf.append((0xDC00 | (adj & 0x3FF)).toChar)

  private def dispatchCsi(finalByte: Int, handler: VtAction => Unit): Unit =
    if !intermediateOverflow then
      if paramStarted then commitParam()
      handler(VtAction.CsiDispatch(params, paramCount, subparamMask, intermediates, finalByte))

  private def hookDcs(finalByte: Int, handler: VtAction => Unit): Unit =
    if intermediateOverflow then state = DcsIgnore
    else
      if paramStarted then commitParam()
      handler(VtAction.DcsHook(params, paramCount, subparamMask, intermediates, finalByte))
      state = DcsPassthrough

  private def dispatchOsc(handler: VtAction => Unit): Unit =
    val len = oscBuf.length()
    var i = 0
    var cmd = 0
    var hasDigits = false
    while i < len do
      val ch = oscBuf.charAt(i)
      if ch >= '0' && ch <= '9' then
        if cmd < 100000 then cmd = cmd * 10 + (ch - '0')
        hasDigits = true
        i += 1
      else if ch == ';' then
        val payload = oscBuf.substring(i + 1, len)
        oscBuf.setLength(0)
        handler(VtAction.OscDispatch(if hasDigits then cmd else -1, payload))
        return
      else
        val payload = oscBuf.substring(0, len)
        oscBuf.setLength(0)
        handler(VtAction.OscDispatch(-1, payload))
        return
    oscBuf.setLength(0)
    if hasDigits then handler(VtAction.OscDispatch(cmd, ""))

  private def handleGround(b: Int, handler: VtAction => Unit): Unit =
    if b >= 0x20 && b <= 0x7E then
      if utf8.isIncomplete then
        utf8.reset()
        handler(ReplacementPrint)
      handler(AsciiPrint(b))
    else if b >= 0x80 then
      var done = false
      while !done do
        val cp = utf8.feed(b.toByte)
        if cp >= 0 then
          emitPrint(cp, handler)
          done = !utf8.needsReconsume
        else done = true
    else if b == 0x1B then
      flushGroundUtf8(handler)
      clear()
      state = Escape
    else if b == 0x7F then
      flushGroundUtf8(handler)
    else if b == 0x18 || b == 0x1A then
      flushGroundUtf8(handler)
      emitExecute(b, handler)
    else
      flushGroundUtf8(handler)
      emitExecute(b, handler)

  private def handleEscape(b: Int, handler: VtAction => Unit): Unit =
    if oscPendingSt then
      oscPendingSt = false
      if b == 0x5C then // ST: ESC \
        dispatchOsc(handler)
        state = Ground
        return
      else oscBuf.setLength(0)

    if b == 0x1B then clear()
    else if b == 0x18 || b == 0x1A then
      emitExecute(b, handler)
      state = Ground
    else if b < 0x20 then emitExecute(b, handler)
    else if b <= 0x2F then
      collect(b)
      state = EscapeIntermediate
    else if b == 0x5B then // '['
      clear()
      state = CsiEntry
    else if b == 0x50 then // 'P'
      clear()
      state = DcsEntry
    else if b == 0x5D then // ']'
      oscBuf.setLength(0)
      utf8.reset()
      state = OscString
    else if b == 0x58 || b == 0x5E || b == 0x5F then // 'X' SOS, '^' PM, '_' APC
      state = SosPmApcString
    else if b <= 0x7E then
      if !intermediateOverflow then handler(VtAction.EscDispatch(intermediates, b))
      state = Ground

  private def handleEscapeIntermediate(b: Int, handler: VtAction => Unit): Unit =
    if b == 0x1B then
      clear()
      state = Escape
    else if b == 0x18 || b == 0x1A then
      emitExecute(b, handler)
      state = Ground
    else if b < 0x20 then emitExecute(b, handler)
    else if b <= 0x2F then collect(b)
    else if b <= 0x7E then
      if !intermediateOverflow then handler(VtAction.EscDispatch(intermediates, b))
      state = Ground

  private def handleCsiEntry(b: Int, handler: VtAction => Unit): Unit =
    if b == 0x1B then
      clear()
      state = Escape
    else if b == 0x18 || b == 0x1A then
      emitExecute(b, handler)
      state = Ground
    else if b < 0x20 then emitExecute(b, handler)
    else if b <= 0x2F then
      collect(b)
      state = CsiIntermediate
    else if b <= 0x3B then
      collectParam(b)
      state = CsiParam
    else if b <= 0x3F then
      collect(b)
      state = CsiParam
    else if b <= 0x7E then
      dispatchCsi(b, handler)
      state = Ground

  private def handleCsiParam(b: Int, handler: VtAction => Unit): Unit =
    if b >= 0x30 && b <= 0x3B then collectParam(b)
    else if b >= 0x40 && b <= 0x7E then
      dispatchCsi(b, handler)
      state = Ground
    else if b == 0x1B then
      clear()
      state = Escape
    else if b == 0x18 || b == 0x1A then
      emitExecute(b, handler)
      state = Ground
    else if b < 0x20 then emitExecute(b, handler)
    else if b <= 0x2F then
      collect(b)
      state = CsiIntermediate
    else if b <= 0x3F then state = CsiIgnore

  private def handleCsiIntermediate(b: Int, handler: VtAction => Unit): Unit =
    if b == 0x1B then
      clear()
      state = Escape
    else if b == 0x18 || b == 0x1A then
      emitExecute(b, handler)
      state = Ground
    else if b < 0x20 then emitExecute(b, handler)
    else if b <= 0x2F then collect(b)
    else if b <= 0x3F then state = CsiIgnore
    else if b <= 0x7E then
      dispatchCsi(b, handler)
      state = Ground

  private def handleCsiIgnore(b: Int, handler: VtAction => Unit): Unit =
    if b == 0x1B then
      clear()
      state = Escape
    else if b == 0x18 || b == 0x1A then
      emitExecute(b, handler)
      state = Ground
    else if b < 0x20 then emitExecute(b, handler)
    else if b >= 0x40 && b <= 0x7E then state = Ground

  private def handleDcsEntry(b: Int, handler: VtAction => Unit): Unit =
    if b == 0x1B then
      clear()
      state = Escape
    else if b == 0x18 || b == 0x1A then
      emitExecute(b, handler)
      state = Ground
    else if b < 0x20 || b == 0x7F then ()
    else if b <= 0x2F then
      collect(b)
      state = DcsIntermediate
    else if b <= 0x3B then
      collectParam(b)
      state = DcsParam
    else if b <= 0x3F then
      collect(b)
      state = DcsParam
    else if b <= 0x7E then hookDcs(b, handler)

  private def handleDcsParam(b: Int, handler: VtAction => Unit): Unit =
    if b >= 0x30 && b <= 0x3B then collectParam(b)
    else if b >= 0x40 && b <= 0x7E then hookDcs(b, handler)
    else if b == 0x1B then
      clear()
      state = Escape
    else if b == 0x18 || b == 0x1A then
      emitExecute(b, handler)
      state = Ground
    else if b < 0x20 || b == 0x7F then ()
    else if b <= 0x2F then
      collect(b)
      state = DcsIntermediate
    else if b <= 0x3F then state = DcsIgnore

  private def handleDcsIntermediate(b: Int, handler: VtAction => Unit): Unit =
    if b == 0x1B then
      clear()
      state = Escape
    else if b == 0x18 || b == 0x1A then
      emitExecute(b, handler)
      state = Ground
    else if b < 0x20 || b == 0x7F then ()
    else if b <= 0x2F then collect(b)
    else if b <= 0x3F then state = DcsIgnore
    else if b <= 0x7E then hookDcs(b, handler)

  private def handleDcsPassthrough(b: Int, handler: VtAction => Unit): Unit =
    if b == 0x1B then
      handler(VtAction.DcsUnhook)
      clear()
      state = Escape
    else if b == 0x18 || b == 0x1A then
      handler(VtAction.DcsUnhook)
      emitExecute(b, handler)
      state = Ground
    else if b < 0x7F then emitDcsPut(b, handler)

  private def handleDcsIgnore(b: Int, handler: VtAction => Unit): Unit =
    if b == 0x1B then
      clear()
      state = Escape
    else if b == 0x18 || b == 0x1A then
      emitExecute(b, handler)
      state = Ground

  private def handleOscString(b: Int, handler: VtAction => Unit): Unit =
    if b >= 0x20 && b <= 0x7E then
      if utf8.isIncomplete then
        utf8.reset()
        appendOscCodepoint(Utf8Decoder.ReplacementChar)
      if oscBuf.length() < MaxOscLength then oscBuf.append(b.toChar)
    else if b >= 0x80 then
      var done = false
      while !done do
        val cp = utf8.feed(b.toByte)
        if cp >= 0 then
          appendOscCodepoint(cp)
          done = !utf8.needsReconsume
        else done = true
    else if b == 0x07 then // BEL terminates OSC
      flushOscUtf8()
      dispatchOsc(handler)
      state = Ground
    else if b == 0x1B then // Possible ST (ESC \)
      flushOscUtf8()
      oscPendingSt = true
      clear()
      state = Escape
    else if b == 0x18 || b == 0x1A then
      utf8.reset()
      oscBuf.setLength(0)
      oscPendingSt = false
      emitExecute(b, handler)
      state = Ground
    else flushOscUtf8()

  private def handleSosPmApcString(b: Int, handler: VtAction => Unit): Unit =
    if b == 0x1B then
      clear()
      state = Escape
    else if b == 0x18 || b == 0x1A then
      emitExecute(b, handler)
      state = Ground
