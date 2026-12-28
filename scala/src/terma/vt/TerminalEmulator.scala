package terma.vt

import java.nio.charset.StandardCharsets
import scala.scalanative.unsigned.*
import terma.ffi.TermaAbi
import terma.grid.{CursorPos, ScreenBuffer, SelectionSpan, TermColor}

object TerminalEmulator:
  /** Auto-expiry deadline for DEC synchronized output (`?2026h`) so a crashed TUI cannot freeze frames. */
  inline val SyncOutputTimeoutMs = 100L

  private val LeadBit: Int = TermaAbi.FlagWideLead.toInt
  private val TailBit: Int = TermaAbi.FlagWideTail.toInt
  private val BoldBit: Int = TermaAbi.FlagBold.toInt
  private val ItalicBit: Int = TermaAbi.FlagItalic.toInt
  private val UnderlineBit: Int = TermaAbi.FlagUnderline.toInt
  private val StrikeBit: Int = TermaAbi.FlagStrike.toInt
  private val InverseBit: Int = TermaAbi.FlagInverse.toInt
  private val DimBit: Int = TermaAbi.FlagDim.toInt

  private val Da1Reply: Array[Byte] =
    "\u001b[?62;22c".getBytes(StandardCharsets.US_ASCII)
  private val Da2Reply: Array[Byte] =
    "\u001b[>0;0;0c".getBytes(StandardCharsets.US_ASCII)
  private val DsrOkReply: Array[Byte] =
    "\u001b[0n".getBytes(StandardCharsets.US_ASCII)

  private final class SavedCursor(
      var row: Int = 0,
      var col: Int = 0,
      var pendingWrap: Boolean = false,
      var fg: Int = TermColor.Default,
      var bg: Int = TermColor.Default,
      var flags: Int = 0,
      var originMode: Boolean = false,
      var autoWrap: Boolean = true,
      var g0Charset: Int = 0,
      var g1Charset: Int = 0,
      var activeCharset: Int = 0
  ):
    def reset(): Unit =
      row = 0
      col = 0
      pendingWrap = false
      fg = TermColor.Default
      bg = TermColor.Default
      flags = 0
      originMode = false
      autoWrap = true
      g0Charset = 0
      g1Charset = 0
      activeCharset = 0

  /** Maps VT100 DEC Special Graphics (`ESC ( 0` / `ESC ) 0`) bytes `0x5F..0x7E` to Unicode. */
  private def mapDecGraphics(cp: Int): Int = cp match
    case 0x5F => ' '.toInt
    case 0x60 => 0x25C6 // ◆
    case 0x61 => 0x2592 // ▒
    case 0x62 => 0x2409 // ␉
    case 0x63 => 0x240C // ␌
    case 0x64 => 0x240D // ␍
    case 0x65 => 0x240A // ␊
    case 0x66 => 0x00B0 // °
    case 0x67 => 0x00B1 // ±
    case 0x68 => 0x2424 // ␤
    case 0x69 => 0x240B // ␋
    case 0x6A => 0x2518 // ┘
    case 0x6B => 0x2510 // ┐
    case 0x6C => 0x250C // ┌
    case 0x6D => 0x2514 // └
    case 0x6E => 0x253C // ┼
    case 0x6F => 0x23BA // ⎺
    case 0x70 => 0x23BB // ⎻
    case 0x71 => 0x2500 // ─
    case 0x72 => 0x23BC // ⎼
    case 0x73 => 0x23BD // ⎽
    case 0x74 => 0x251C // ├
    case 0x75 => 0x2524 // ┤
    case 0x76 => 0x2534 // ┴
    case 0x77 => 0x252C // ┬
    case 0x78 => 0x2502 // │
    case 0x79 => 0x2264 // ≤
    case 0x7A => 0x2265 // ≥
    case 0x7B => 0x03C0 // π
    case 0x7C => 0x2260 // ≠
    case 0x7D => 0x00A3 // £
    case 0x7E => 0x00B7 // ·
    case other => other

  private def decodeBase64(input: String): Option[Array[Byte]] =
    val len = input.length
    val buf = new Array[Byte]((len / 4 + 1) * 3)
    var outLen = 0
    var accum = 0
    var bits = 0
    var paddingSeen = false
    var i = 0
    while i < len do
      val ch = input.charAt(i)
      if ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n' then
        ()
      else if ch == '=' then
        paddingSeen = true
      else
        if paddingSeen then return None
        val v =
          if ch >= 'A' && ch <= 'Z' then ch - 'A'
          else if ch >= 'a' && ch <= 'z' then ch - 'a' + 26
          else if ch >= '0' && ch <= '9' then ch - '0' + 52
          else if ch == '+' then 62
          else if ch == '/' then 63
          else return None
        accum = (accum << 6) | v
        bits += 6
        if bits >= 8 then
          bits -= 8
          buf(outLen) = ((accum >>> bits) & 0xFF).toByte
          outLen += 1
      i += 1
    if bits == 6 then return None
    val result = new Array[Byte](outLen)
    System.arraycopy(buf, 0, result, 0, outLen)
    Some(result)

/** `xterm-256color` terminal emulator wiring [[VtParser]] to [[ScreenBuffer]].
  *
  * Owns cursor state (including deferred pending-wrap and separate primary/alt
  * saved cursors), scroll margins (`DECSTBM`), SGR attributes (16/256/24-bit
  * semicolon & colon subparameter forms), DEC private modes, OSC 0/2/8/52,
  * DSR/DA1/DA2 replies, and `?2026` synchronized output with 100 ms auto-expiry.
  */
final class TerminalEmulator(
    initialCols: Int,
    initialRows: Int,
    scrollbackLimit: Int = 10000,
    callbacks: TerminalCallbacks = TerminalCallbacks.Noop,
    clockMs: () => Long = () => System.currentTimeMillis()
) extends VtEngine:
  import TerminalEmulator.*

  private val parser = new VtParser()
  private val screenBuf = new ScreenBuffer(initialCols, initialRows, scrollbackLimit)
  private val parserHandler: VtAction => Unit = action => handleAction(action)

  private var curRow: Int = 0
  private var curCol: Int = 0
  private var pendingWrap: Boolean = false
  private var scrollTop: Int = 0
  private var scrollBottom: Int = math.max(0, screenBuf.rows - 1)

  private var curFg: Int = TermColor.Default
  private var curBg: Int = TermColor.Default
  private var curFlags: Int = 0

  private var g0Charset: Int = 0
  private var g1Charset: Int = 0
  private var activeCharset: Int = 0
  private var insertMode: Boolean = false
  private var lastPrintedCp: Int = 0
  private var activeHyperlinkUri: Option[String] = None

  private var tabStops: Array[Boolean] = buildDefaultTabStops(screenBuf.cols)

  private val savedPrimary = new SavedCursor()
  private val savedAlt = new SavedCursor()

  private var appCursorKeys: Boolean = false
  private var appKeypad: Boolean = false
  private var autoWrap: Boolean = true
  private var originMode: Boolean = false
  private var bracketedPaste: Boolean = false
  private var focusReporting: Boolean = false
  private var mouseMode: MouseMode = MouseMode.None
  private var mouseSgr: Boolean = false
  private var cursorVisible: Boolean = true
  private var cursorStyle: CursorStyle = CursorStyle.Block
  private var cachedModes: TerminalModes = buildModes()
  private var modesDirty: Boolean = false

  private var syncActive: Boolean = false
  private var syncDeadlineMs: Long = 0L

  override def screen: ScreenBuffer = screenBuf

  override def isAltScreen: Boolean = screenBuf.isAltScreen

  def cursorRow: Int = curRow

  def cursorCol: Int = curCol

  def isPendingWrap: Boolean = pendingWrap

  def activeHyperlink: Option[String] = activeHyperlinkUri

  def syncOutputDeadlineMs: Long = if syncActive then syncDeadlineMs else 0L

  override def modes: TerminalModes =
    if modesDirty then
      cachedModes = buildModes()
      modesDirty = false
    cachedModes

  override def isSyncOutputActive(nowMs: Long): Boolean =
    if !syncActive then false
    else if nowMs >= syncDeadlineMs then
      syncActive = false
      syncDeadlineMs = 0L
      false
    else true

  def remainingSyncMs(nowMs: Long): Int =
    if isSyncOutputActive(nowMs) then
      math.min(Int.MaxValue.toLong, syncDeadlineMs - nowMs).toInt
    else 0

  override def feed(bytes: Array[Byte], len: Int): Unit =
    if bytes == null || len <= 0 then return
    val safeLen = math.min(len, bytes.length)
    if safeLen > 0 then parser.feed(bytes, 0, safeLen, parserHandler)

  override def resize(cols: Int, rows: Int): Unit =
    resizeWithSelection(cols, rows, None)

  /** Resizes the terminal and remaps an active selection across horizontal reflow. */
  def resizeWithSelection(
      cols: Int,
      rows: Int,
      selection: Option[SelectionSpan]
  ): Option[SelectionSpan] =
    val oldCols = screenBuf.cols
    val oldRows = screenBuf.rows
    val wasFullRegion = scrollTop == 0 && scrollBottom >= oldRows - 1

    val res = screenBuf.resize(cols, rows, CursorPos(curRow, curCol), selection)
    curRow = res.cursor.row
    curCol = res.cursor.col
    pendingWrap = false

    if wasFullRegion || scrollBottom >= screenBuf.rows || scrollTop >= scrollBottom then
      scrollTop = 0
      scrollBottom = math.max(0, screenBuf.rows - 1)

    if screenBuf.cols != oldCols then
      tabStops = resizeTabStops(tabStops, screenBuf.cols)

    res.selection

  private def buildModes(): TerminalModes =
    TerminalModes(
      appCursorKeys = appCursorKeys,
      appKeypad = appKeypad,
      autoWrap = autoWrap,
      originMode = originMode,
      bracketedPaste = bracketedPaste,
      focusReporting = focusReporting,
      mouseMode = mouseMode,
      mouseSgr = mouseSgr,
      cursorVisible = cursorVisible,
      cursorStyle = cursorStyle
    )

  private def handleAction(action: VtAction): Unit = action match
    case VtAction.Print(cp) =>
      handlePrint(cp)
    case VtAction.Execute(byte) =>
      handleExecute(byte)
    case VtAction.EscDispatch(intermediates, finalByte) =>
      handleEscDispatch(intermediates, finalByte)
    case VtAction.CsiDispatch(params, paramCount, subparamMask, intermediates, finalByte) =>
      handleCsiDispatch(params, paramCount, subparamMask, intermediates, finalByte)
    case VtAction.OscDispatch(cmd, payload) =>
      handleOscDispatch(cmd, payload)
    case VtAction.DcsHook(_, _, _, _, _) | VtAction.DcsPut(_) | VtAction.DcsUnhook =>
      ()

  private def handlePrint(rawCp: Int): Unit =
    val charset = if activeCharset == 0 then g0Charset else g1Charset
    val cp =
      if charset == 1 && rawCp >= 0x5F && rawCp <= 0x7E then mapDecGraphics(rawCp)
      else rawCp

    val w = CharWidth.width(cp)
    if w == 0 then return

    val cols = screenBuf.cols
    if pendingWrap && autoWrap then
      screenBuf.setRowWrapped(curRow, true)
      curCol = 0
      lineFeed()
      pendingWrap = false

    if w == 2 then
      if cols == 1 then
        screenBuf.writeCell(curRow, 0, cp, curFg, curBg, curFlags)
        curCol = 0
        pendingWrap = autoWrap
      else if curCol == cols - 1 then
        if autoWrap then
          screenBuf.writeRawCell(curRow, curCol, 0, TermColor.Default, TermColor.Default, 0)
          screenBuf.setRowWrapped(curRow, true)
          curCol = 0
          lineFeed()
          screenBuf.writeCell(curRow, 0, cp, curFg, curBg, curFlags)
          if 2 < cols then
            curCol = 2
            pendingWrap = false
          else
            curCol = cols - 1
            pendingWrap = true
        else return
      else
        if insertMode then insertBlankChars(2)
        screenBuf.writeCell(curRow, curCol, cp, curFg, curBg, curFlags)
        if curCol + 2 < cols then
          curCol += 2
          pendingWrap = false
        else
          curCol = cols - 1
          pendingWrap = autoWrap
    else
      if insertMode then insertBlankChars(1)
      screenBuf.writeCell(curRow, curCol, cp, curFg, curBg, curFlags)
      if curCol < cols - 1 then
        curCol += 1
        pendingWrap = false
      else
        pendingWrap = autoWrap

    lastPrintedCp = rawCp

  private def handleExecute(b: Int): Unit = b match
    case 0x07 => // BEL
      callbacks.onBell()
    case 0x08 => // BS
      pendingWrap = false
      if curCol > 0 then curCol -= 1
    case 0x09 => // HT
      pendingWrap = false
      advanceTabs(1)
    case 0x0A | 0x0B | 0x0C => // LF, VT, FF
      pendingWrap = false
      lineFeed()
    case 0x0D => // CR
      pendingWrap = false
      curCol = 0
    case 0x0E => // SO (Shift Out -> G1)
      activeCharset = 1
    case 0x0F => // SI (Shift In -> G0)
      activeCharset = 0
    case _ =>
      ()

  private def handleEscDispatch(intermediates: Int, finalByte: Int): Unit =
    if intermediates == 0 then
      finalByte match
        case '7' => saveCursor()
        case '8' => restoreCursor()
        case 'D' =>
          pendingWrap = false
          lineFeed()
        case 'E' =>
          pendingWrap = false
          curCol = 0
          lineFeed()
        case 'H' =>
          if curCol >= 0 && curCol < tabStops.length then tabStops(curCol) = true
        case 'M' =>
          pendingWrap = false
          reverseIndex()
        case 'c' =>
          fullReset()
        case '=' =>
          if !appKeypad then
            appKeypad = true
            modesDirty = true
        case '>' =>
          if appKeypad then
            appKeypad = false
            modesDirty = true
        case '\\' =>
          () // ST terminator after DCS/SOS/PM/APC
        case _ =>
          ()
    else if intermediates == '('.toInt then
      g0Charset = if finalByte == '0' then 1 else 0
    else if intermediates == ')'.toInt then
      g1Charset = if finalByte == '0' then 1 else 0
    else if intermediates == '#'.toInt && finalByte == '8' then
      decaln()

  private def handleCsiDispatch(
      params: Array[Int],
      count: Int,
      subparamMask: Int,
      intermediates: Int,
      finalByte: Int
  ): Unit =
    if intermediates == '?'.toInt then
      if finalByte == 'h' then handleDecPrivateMode(params, count, enable = true)
      else if finalByte == 'l' then handleDecPrivateMode(params, count, enable = false)
      return

    if intermediates == '>'.toInt then
      if finalByte == 'c' then callbacks.onPtyReply(Da2Reply)
      return

    if intermediates == ' '.toInt then
      if finalByte == 'q' then
        val next = rawParamAt(params, count, 0, 0) match
          case 3 | 4 => CursorStyle.Underline
          case 5 | 6 => CursorStyle.Bar
          case _     => CursorStyle.Block
        if next != cursorStyle then
          cursorStyle = next
          modesDirty = true
      return

    if intermediates != 0 then return

    finalByte match
      case '@' =>
        insertBlankChars(paramAt(params, count, 0, 1))
        pendingWrap = false
      case 'A' =>
        moveUp(paramAt(params, count, 0, 1))
      case 'B' | 'e' =>
        moveDown(paramAt(params, count, 0, 1))
      case 'C' | 'a' =>
        curCol = addClamp(curCol, paramAt(params, count, 0, 1), curCol, screenBuf.cols - 1)
        pendingWrap = false
      case 'D' =>
        curCol = math.max(0, curCol - paramAt(params, count, 0, 1))
        pendingWrap = false
      case 'E' =>
        moveDown(paramAt(params, count, 0, 1))
        curCol = 0
      case 'F' =>
        moveUp(paramAt(params, count, 0, 1))
        curCol = 0
      case 'G' | '`' =>
        curCol = clampInt(paramAt(params, count, 0, 1) - 1, 0, screenBuf.cols - 1)
        pendingWrap = false
      case 'H' | 'f' =>
        val row1 = paramAt(params, count, 0, 1)
        val col1 = paramAt(params, count, 1, 1)
        setCursorPosition(row1, col1)
      case 'I' =>
        advanceTabs(paramAt(params, count, 0, 1))
        pendingWrap = false
      case 'J' =>
        eraseDisplay(rawParamAt(params, count, 0, 0))
      case 'K' =>
        eraseLine(rawParamAt(params, count, 0, 0))
      case 'L' =>
        if curRow >= scrollTop && curRow <= scrollBottom then
          screenBuf.scrollDown(curRow, scrollBottom, paramAt(params, count, 0, 1), curBg)
        pendingWrap = false
      case 'M' =>
        if curRow >= scrollTop && curRow <= scrollBottom then
          screenBuf.scrollUp(curRow, scrollBottom, paramAt(params, count, 0, 1), curBg)
        pendingWrap = false
      case 'P' =>
        deleteChars(paramAt(params, count, 0, 1))
        pendingWrap = false
      case 'S' =>
        screenBuf.scrollUp(scrollTop, scrollBottom, paramAt(params, count, 0, 1), curBg)
      case 'T' =>
        screenBuf.scrollDown(scrollTop, scrollBottom, paramAt(params, count, 0, 1), curBg)
      case 'X' =>
        val n = paramAt(params, count, 0, 1)
        eraseRange(curRow, curCol, addClamp(curCol, n, curCol, screenBuf.cols))
        pendingWrap = false
      case 'Z' =>
        backwardTabs(paramAt(params, count, 0, 1))
        pendingWrap = false
      case 'b' =>
        if lastPrintedCp != 0 then
          val n = math.min(paramAt(params, count, 0, 1), screenBuf.cols * screenBuf.rows)
          var i = 0
          while i < n do
            handlePrint(lastPrintedCp)
            i += 1
      case 'c' =>
        if rawParamAt(params, count, 0, 0) == 0 then callbacks.onPtyReply(Da1Reply)
      case 'd' =>
        val row1 = paramAt(params, count, 0, 1)
        curRow =
          if originMode then addClamp(scrollTop, row1 - 1, scrollTop, scrollBottom)
          else clampInt(row1 - 1, 0, screenBuf.rows - 1)
        pendingWrap = false
      case 'g' =>
        rawParamAt(params, count, 0, 0) match
          case 0 =>
            if curCol >= 0 && curCol < tabStops.length then tabStops(curCol) = false
          case 3 =>
            java.util.Arrays.fill(tabStops, false)
          case _ => ()
      case 'h' =>
        handleAnsiMode(params, count, enable = true)
      case 'l' =>
        handleAnsiMode(params, count, enable = false)
      case 'm' =>
        handleSgr(params, count, subparamMask)
      case 'n' =>
        rawParamAt(params, count, 0, 0) match
          case 5 => callbacks.onPtyReply(DsrOkReply)
          case 6 =>
            val reportRow = if originMode then curRow - scrollTop + 1 else curRow + 1
            val reportCol = curCol + 1
            val reply = s"\u001b[$reportRow;${reportCol}R".getBytes(StandardCharsets.US_ASCII)
            callbacks.onPtyReply(reply)
          case _ => ()
      case 'r' =>
        val top1 = paramAt(params, count, 0, 1)
        val bot1 = paramAt(params, count, 1, screenBuf.rows)
        val top0 = clampInt(top1 - 1, 0, screenBuf.rows - 1)
        val bot0 = clampInt(bot1 - 1, 0, screenBuf.rows - 1)
        if top0 < bot0 then
          scrollTop = top0
          scrollBottom = bot0
          curRow = if originMode then scrollTop else 0
          curCol = 0
          pendingWrap = false
      case 's' =>
        if count == 0 then saveCursor()
      case 'u' =>
        restoreCursor()
      case _ =>
        ()

  private def handleAnsiMode(params: Array[Int], count: Int, enable: Boolean): Unit =
    var i = 0
    while i < count do
      if params(i) == 4 then insertMode = enable
      i += 1

  private def handleDecPrivateMode(params: Array[Int], count: Int, enable: Boolean): Unit =
    var i = 0
    while i < count do
      params(i) match
        case 1 =>
          if appCursorKeys != enable then
            appCursorKeys = enable
            modesDirty = true
        case 6 =>
          if originMode != enable then
            originMode = enable
            modesDirty = true
          curRow = if originMode then scrollTop else 0
          curCol = 0
          pendingWrap = false
        case 7 =>
          if autoWrap != enable then
            autoWrap = enable
            modesDirty = true
          if !autoWrap then pendingWrap = false
        case 9 =>
          updateMouseMode(MouseMode.X10, enable)
        case 25 =>
          if cursorVisible != enable then
            cursorVisible = enable
            modesDirty = true
        case 47 =>
          setAltScreenBasic(enable, clearOnExit = false)
        case 1000 =>
          updateMouseMode(MouseMode.Normal, enable)
        case 1002 =>
          updateMouseMode(MouseMode.ButtonEvent, enable)
        case 1003 =>
          updateMouseMode(MouseMode.AnyEvent, enable)
        case 1004 =>
          if focusReporting != enable then
            focusReporting = enable
            modesDirty = true
        case 1006 =>
          if mouseSgr != enable then
            mouseSgr = enable
            modesDirty = true
        case 1047 =>
          setAltScreenBasic(enable, clearOnExit = true)
        case 1048 =>
          if enable then saveCursor() else restoreCursor()
        case 1049 =>
          setAltScreen1049(enable)
        case 2004 =>
          if bracketedPaste != enable then
            bracketedPaste = enable
            modesDirty = true
        case 2026 =>
          if enable then
            syncActive = true
            syncDeadlineMs = clockMs() + SyncOutputTimeoutMs
          else
            syncActive = false
            syncDeadlineMs = 0L
        case _ =>
          ()
      i += 1

  private def updateMouseMode(target: MouseMode, enable: Boolean): Unit =
    val next =
      if enable then target
      else if mouseMode == target then MouseMode.None
      else mouseMode
    if next != mouseMode then
      mouseMode = next
      modesDirty = true

  private def setAltScreenBasic(enable: Boolean, clearOnExit: Boolean): Unit =
    if enable && !screenBuf.isAltScreen then
      screenBuf.useAltScreen(true)
      clampCursor()
      pendingWrap = false
      callbacks.onAltScreenChanged(true)
    else if !enable && screenBuf.isAltScreen then
      if clearOnExit then screenBuf.clearScreen()
      val remapped = screenBuf.useAltScreen(false, CursorPos(curRow, curCol))
      curRow = remapped.row
      curCol = remapped.col
      clampCursor()
      pendingWrap = false
      scrollTop = 0
      scrollBottom = math.max(0, screenBuf.rows - 1)
      callbacks.onAltScreenChanged(false)

  private def setAltScreen1049(enable: Boolean): Unit =
    if enable && !screenBuf.isAltScreen then
      saveCursorInto(savedPrimary)
      screenBuf.useAltScreen(true)
      screenBuf.clearScreen()
      savedAlt.reset()
      curRow = 0
      curCol = 0
      pendingWrap = false
      scrollTop = 0
      scrollBottom = math.max(0, screenBuf.rows - 1)
      if originMode then
        originMode = false
        modesDirty = true
      callbacks.onAltScreenChanged(true)
    else if !enable && screenBuf.isAltScreen then
      val origRow = savedPrimary.row
      val origCol = savedPrimary.col
      val remapped = screenBuf.useAltScreen(false, CursorPos(origRow, origCol))
      savedPrimary.row = remapped.row
      savedPrimary.col = remapped.col
      if remapped.row != origRow || remapped.col != origCol then
        savedPrimary.pendingWrap = false
      restoreCursorFrom(savedPrimary)
      scrollTop = 0
      scrollBottom = math.max(0, screenBuf.rows - 1)
      callbacks.onAltScreenChanged(false)

  private def handleSgr(params: Array[Int], count: Int, subparamMask: Int): Unit =
    if count == 0 then
      curFg = TermColor.Default
      curBg = TermColor.Default
      curFlags = 0
      return

    var i = 0
    while i < count do
      val p = params(i)
      val hasSub = i + 1 < count && isSubparam(subparamMask, i + 1)
      if p == 38 || p == 48 || p == 58 then
        val nextIdx = parseExtendedColor(params, count, subparamMask, i, p)
        i = nextIdx
      else if p == 4 && hasSub then
        if params(i + 1) == 0 then curFlags &= ~UnderlineBit
        else curFlags |= UnderlineBit
        i = skipSubparams(subparamMask, count, i + 1)
      else
        p match
          case 0 =>
            curFg = TermColor.Default
            curBg = TermColor.Default
            curFlags = 0
          case 1 => curFlags |= BoldBit
          case 2 => curFlags |= DimBit
          case 3 => curFlags |= ItalicBit
          case 4 => curFlags |= UnderlineBit
          case 7 => curFlags |= InverseBit
          case 9 => curFlags |= StrikeBit
          case 22 => curFlags &= ~(BoldBit | DimBit)
          case 23 => curFlags &= ~ItalicBit
          case 24 => curFlags &= ~UnderlineBit
          case 27 => curFlags &= ~InverseBit
          case 29 => curFlags &= ~StrikeBit
          case 39 => curFg = TermColor.Default
          case 49 => curBg = TermColor.Default
          case n if n >= 30 && n <= 37 => curFg = TermColor.ansi(n - 30)
          case n if n >= 40 && n <= 47 => curBg = TermColor.ansi(n - 40)
          case n if n >= 90 && n <= 97 => curFg = TermColor.ansi(n - 90 + 8)
          case n if n >= 100 && n <= 107 => curBg = TermColor.ansi(n - 100 + 8)
          case _ => ()
        i = if hasSub then skipSubparams(subparamMask, count, i + 1) else i + 1

  private def parseExtendedColor(
      params: Array[Int],
      count: Int,
      subparamMask: Int,
      startIdx: Int,
      code: Int
  ): Int =
    val isSub = startIdx + 1 < count && isSubparam(subparamMask, startIdx + 1)
    if isSub then
      val subEnd = skipSubparams(subparamMask, count, startIdx + 1)
      val subCount = subEnd - (startIdx + 1)
      val mode = params(startIdx + 1)
      val color =
        if mode == 5 && subCount >= 2 then
          TermColor.indexed(params(startIdx + 2))
        else if mode == 2 && subCount >= 5 then
          TermColor.rgb(params(startIdx + 3), params(startIdx + 4), params(startIdx + 5))
        else if mode == 2 && subCount == 4 then
          TermColor.rgb(params(startIdx + 2), params(startIdx + 3), params(startIdx + 4))
        else -1
      if color != -1 then applyExtendedColor(code, color)
      subEnd
    else if startIdx + 2 < count && params(startIdx + 1) == 5 then
      applyExtendedColor(code, TermColor.indexed(params(startIdx + 2)))
      startIdx + 3
    else if startIdx + 4 < count && params(startIdx + 1) == 2 then
      applyExtendedColor(
        code,
        TermColor.rgb(params(startIdx + 2), params(startIdx + 3), params(startIdx + 4))
      )
      startIdx + 5
    else startIdx + 1

  private def applyExtendedColor(code: Int, color: Int): Unit =
    if code == 38 then curFg = color
    else if code == 48 then curBg = color

  private def handleOscDispatch(cmd: Int, payload: String): Unit = cmd match
    case 0 | 2 =>
      callbacks.onTitleChanged(payload)
    case 8 =>
      val sep = payload.indexOf(';')
      if sep >= 0 then
        val uri = payload.substring(sep + 1)
        activeHyperlinkUri = if uri.isEmpty then None else Some(uri)
    case 52 =>
      val sep = payload.indexOf(';')
      if sep >= 0 then
        val data = payload.substring(sep + 1)
        // Security: never reply to OSC 52 clipboard read queries ("?").
        if data != "?" then
          decodeBase64(data) match
            case Some(decoded) =>
              callbacks.onClipboardWrite(new String(decoded, StandardCharsets.UTF_8))
            case None =>
              ()
    case _ =>
      ()

  private def saveCursor(): Unit =
    saveCursorInto(if screenBuf.isAltScreen then savedAlt else savedPrimary)

  private def restoreCursor(): Unit =
    restoreCursorFrom(if screenBuf.isAltScreen then savedAlt else savedPrimary)

  private def saveCursorInto(slot: SavedCursor): Unit =
    slot.row = curRow
    slot.col = curCol
    slot.pendingWrap = pendingWrap
    slot.fg = curFg
    slot.bg = curBg
    slot.flags = curFlags
    slot.originMode = originMode
    slot.autoWrap = autoWrap
    slot.g0Charset = g0Charset
    slot.g1Charset = g1Charset
    slot.activeCharset = activeCharset

  private def restoreCursorFrom(slot: SavedCursor): Unit =
    curRow = clampInt(slot.row, 0, screenBuf.rows - 1)
    curCol = clampInt(slot.col, 0, screenBuf.cols - 1)
    pendingWrap = slot.pendingWrap && curCol == screenBuf.cols - 1 && slot.autoWrap
    curFg = slot.fg
    curBg = slot.bg
    curFlags = slot.flags
    if originMode != slot.originMode || autoWrap != slot.autoWrap then
      originMode = slot.originMode
      autoWrap = slot.autoWrap
      modesDirty = true
    g0Charset = slot.g0Charset
    g1Charset = slot.g1Charset
    activeCharset = slot.activeCharset

  private def lineFeed(): Unit =
    if curRow == scrollBottom then
      screenBuf.scrollUp(scrollTop, scrollBottom, 1, curBg)
    else if curRow < screenBuf.rows - 1 then
      curRow += 1

  private def reverseIndex(): Unit =
    if curRow == scrollTop then
      screenBuf.scrollDown(scrollTop, scrollBottom, 1, curBg)
    else if curRow > 0 then
      curRow -= 1

  private def moveUp(n: Int): Unit =
    val floor = if curRow >= scrollTop then scrollTop else 0
    curRow = math.max(floor, curRow - n)
    pendingWrap = false

  private def moveDown(n: Int): Unit =
    val ceil = if curRow <= scrollBottom then scrollBottom else screenBuf.rows - 1
    curRow = addClamp(curRow, n, curRow, ceil)
    pendingWrap = false

  private def setCursorPosition(row1: Int, col1: Int): Unit =
    curRow =
      if originMode then addClamp(scrollTop, row1 - 1, scrollTop, scrollBottom)
      else clampInt(row1 - 1, 0, screenBuf.rows - 1)
    curCol = clampInt(col1 - 1, 0, screenBuf.cols - 1)
    pendingWrap = false

  private def advanceTabs(n: Int): Unit =
    val maxCol = screenBuf.cols - 1
    var remaining = n
    while remaining > 0 && curCol < maxCol do
      var c = curCol + 1
      while c < maxCol && !tabStops(c) do c += 1
      curCol = c
      remaining -= 1

  private def backwardTabs(n: Int): Unit =
    var remaining = n
    while remaining > 0 && curCol > 0 do
      var c = curCol - 1
      while c > 0 && !tabStops(c) do c -= 1
      curCol = c
      remaining -= 1

  private def eraseRange(row: Int, startCol: Int, endColExclusive: Int): Unit =
    val cols = screenBuf.cols
    val from = clampInt(startCol, 0, cols)
    val to = clampInt(endColExclusive, from, cols)
    if from >= to then return
    val gr = screenBuf.activeRow(row)
    if (gr.flags(from) & TailBit) != 0 && from > 0 && (gr.flags(from - 1) & LeadBit) != 0 then
      gr.setCell(from - 1, 0, TermColor.Default, curBg, 0)
    if (gr.flags(to - 1) & LeadBit) != 0 && to < cols && (gr.flags(to) & TailBit) != 0 then
      gr.setCell(to, 0, TermColor.Default, curBg, 0)
    screenBuf.clearRowRange(row, from, to, curBg)

  private def eraseDisplay(mode: Int): Unit = mode match
    case 0 =>
      eraseRange(curRow, curCol, screenBuf.cols)
      screenBuf.setRowWrapped(curRow, false)
      var r = curRow + 1
      while r < screenBuf.rows do
        screenBuf.clearRow(r, curBg)
        r += 1
    case 1 =>
      var r = 0
      while r < curRow do
        screenBuf.clearRow(r, curBg)
        r += 1
      eraseRange(curRow, 0, curCol + 1)
    case 2 =>
      screenBuf.clearScreen(curBg)
    case 3 =>
      if !screenBuf.isAltScreen then
        screenBuf.scrollback.clear()
        screenBuf.setViewportOffset(0)
        screenBuf.markAllDirty()
    case _ =>
      ()

  private def eraseLine(mode: Int): Unit = mode match
    case 0 =>
      eraseRange(curRow, curCol, screenBuf.cols)
      screenBuf.setRowWrapped(curRow, false)
    case 1 =>
      eraseRange(curRow, 0, curCol + 1)
    case 2 =>
      screenBuf.clearRow(curRow, curBg)
    case _ =>
      ()

  private def insertBlankChars(count: Int): Unit =
    val cols = screenBuf.cols
    val n = clampInt(count, 0, cols - curCol)
    if n <= 0 then return
    val gr = screenBuf.activeRow(curRow)
    // Clear an orphaned wide glyph split at the insertion cursor.
    if (gr.flags(curCol) & TailBit) != 0 && curCol > 0 && (gr.flags(curCol - 1) & LeadBit) != 0 then
      gr.setCell(curCol - 1, 0, TermColor.Default, curBg, 0)
      gr.setCell(curCol, 0, TermColor.Default, curBg, 0)
    val moveLen = cols - curCol - n
    if moveLen > 0 then
      System.arraycopy(gr.codepoints, curCol, gr.codepoints, curCol + n, moveLen)
      System.arraycopy(gr.fg, curCol, gr.fg, curCol + n, moveLen)
      System.arraycopy(gr.bg, curCol, gr.bg, curCol + n, moveLen)
      System.arraycopy(gr.flags, curCol, gr.flags, curCol + n, moveLen)
    gr.clearRange(curCol, curCol + n, curBg)
    if (gr.flags(cols - 1) & LeadBit) != 0 then
      gr.setCell(cols - 1, 0, TermColor.Default, curBg, 0)
    gr.wrapped = false
    gr.dirty = true

  private def deleteChars(count: Int): Unit =
    val cols = screenBuf.cols
    val n = clampInt(count, 0, cols - curCol)
    if n <= 0 then return
    val gr = screenBuf.activeRow(curRow)
    if (gr.flags(curCol) & TailBit) != 0 && curCol > 0 && (gr.flags(curCol - 1) & LeadBit) != 0 then
      gr.setCell(curCol - 1, 0, TermColor.Default, curBg, 0)
    val cutEnd = curCol + n
    if cutEnd < cols && (gr.flags(cutEnd) & TailBit) != 0 then
      gr.setCell(cutEnd, 0, TermColor.Default, curBg, 0)
    val moveLen = cols - cutEnd
    if moveLen > 0 then
      System.arraycopy(gr.codepoints, cutEnd, gr.codepoints, curCol, moveLen)
      System.arraycopy(gr.fg, cutEnd, gr.fg, curCol, moveLen)
      System.arraycopy(gr.bg, cutEnd, gr.bg, curCol, moveLen)
      System.arraycopy(gr.flags, cutEnd, gr.flags, curCol, moveLen)
    gr.clearRange(cols - n, cols, curBg)
    gr.wrapped = false
    gr.dirty = true

  private def decaln(): Unit =
    var r = 0
    while r < screenBuf.rows do
      var c = 0
      while c < screenBuf.cols do
        screenBuf.writeRawCell(r, c, 'E'.toInt, TermColor.Default, TermColor.Default, 0)
        c += 1
      screenBuf.setRowWrapped(r, false)
      r += 1
    curRow = 0
    curCol = 0
    pendingWrap = false

  private def fullReset(): Unit =
    if screenBuf.isAltScreen then
      screenBuf.useAltScreen(false)
      callbacks.onAltScreenChanged(false)
    screenBuf.clearScreen()
    curRow = 0
    curCol = 0
    pendingWrap = false
    scrollTop = 0
    scrollBottom = math.max(0, screenBuf.rows - 1)
    curFg = TermColor.Default
    curBg = TermColor.Default
    curFlags = 0
    g0Charset = 0
    g1Charset = 0
    activeCharset = 0
    insertMode = false
    lastPrintedCp = 0
    activeHyperlinkUri = None
    tabStops = buildDefaultTabStops(screenBuf.cols)
    savedPrimary.reset()
    savedAlt.reset()
    appCursorKeys = false
    appKeypad = false
    autoWrap = true
    originMode = false
    bracketedPaste = false
    focusReporting = false
    mouseMode = MouseMode.None
    mouseSgr = false
    cursorVisible = true
    cursorStyle = CursorStyle.Block
    modesDirty = true
    syncActive = false
    syncDeadlineMs = 0L

  private def clampCursor(): Unit =
    curRow = clampInt(curRow, 0, screenBuf.rows - 1)
    curCol = clampInt(curCol, 0, screenBuf.cols - 1)

  private def buildDefaultTabStops(cols: Int): Array[Boolean] =
    val stops = new Array[Boolean](math.max(1, cols))
    var c = 8
    while c < stops.length do
      stops(c) = true
      c += 8
    stops

  private def resizeTabStops(oldStops: Array[Boolean], newCols: Int): Array[Boolean] =
    val stops = new Array[Boolean](math.max(1, newCols))
    val copyLen = math.min(oldStops.length, stops.length)
    System.arraycopy(oldStops, 0, stops, 0, copyLen)
    var c = copyLen
    while c < stops.length do
      if c > 0 && (c % 8) == 0 then stops(c) = true
      c += 1
    stops

  private inline def paramAt(params: Array[Int], count: Int, idx: Int, defaultVal: Int): Int =
    if idx < count && params(idx) > 0 then params(idx) else defaultVal

  private inline def rawParamAt(params: Array[Int], count: Int, idx: Int, defaultVal: Int): Int =
    if idx < count then params(idx) else defaultVal

  private inline def isSubparam(subparamMask: Int, idx: Int): Boolean =
    idx >= 0 && idx < 32 && (subparamMask & (1 << idx)) != 0

  private def skipSubparams(subparamMask: Int, count: Int, startIdx: Int): Int =
    var i = startIdx
    while i < count && isSubparam(subparamMask, i) do i += 1
    i

  private inline def clampInt(v: Int, lo: Int, hi: Int): Int =
    if v < lo then lo
    else if v > hi then hi
    else v

  private inline def addClamp(base: Int, delta: Int, lo: Int, hi: Int): Int =
    val sum = base.toLong + delta.toLong
    if sum < lo.toLong then lo
    else if sum > hi.toLong then hi
    else sum.toInt
