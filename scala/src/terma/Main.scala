package terma

import java.nio.charset.StandardCharsets
import scala.scalanative.libc.{stdlib, string}
import scala.scalanative.posix.unistd
import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*
import terma.config.{Config, LogoMode, Theme}
import terma.deck.{BuiltinArt, DeckController, DeckLayout, StaticSysInfo, TelemetrySnapshot}
import terma.ffi.*
import terma.grid.{GridPoint, ScreenBuffer}
import terma.input.{KeyEncoder, KeyMod, SdlKey, Selection, ShortcutAction, ShortcutRouter}
import terma.vt.{MouseMode, TerminalCallbacks, TerminalEmulator}

/** Non-blocking FIFO outgoing byte queue for PTY writes so `EAGAIN` / partial writes never drop data. */
final class PtyWriteQueue(initialCapacity: Int = 4096):
  private var buf: Array[Byte] = new Array[Byte](math.max(64, initialCapacity))
  private var head: Int = 0
  private var tail: Int = 0

  def isEmpty: Boolean = head >= tail

  def nonEmpty: Boolean = head < tail

  def pendingBytes: Int = tail - head

  def clear(): Unit =
    head = 0
    tail = 0

  def enqueue(bytes: Array[Byte], offset: Int = 0, len: Int = -1): Unit =
    if bytes == null || bytes.isEmpty then return
    val safeOffset = math.max(0, math.min(offset, bytes.length))
    val requestedLen = if len < 0 then bytes.length - safeOffset else len
    val safeLen = math.max(0, math.min(requestedLen, bytes.length - safeOffset))
    if safeLen == 0 then return

    ensureSpace(safeLen)
    System.arraycopy(bytes, safeOffset, buf, tail, safeLen)
    tail += safeLen

  /** Writes bytes directly when queue is empty (zero copy fast path); queues unwritten tail on partial/`EAGAIN`.
    *
    * Returns `false` only on a hard write error (`writer < 0`).
    */
  def writeOrEnqueue(
      bytes: Array[Byte],
      offset: Int,
      len: Int,
      writer: (Array[Byte], Int, Int) => Long
  ): Boolean =
    if bytes == null || bytes.isEmpty then return true
    val safeOffset = math.max(0, math.min(offset, bytes.length))
    val safeLen = math.max(0, math.min(len, bytes.length - safeOffset))
    if safeLen == 0 then return true

    if isEmpty then
      var pos = safeOffset
      val end = safeOffset + safeLen
      while pos < end do
        val written = writer(bytes, pos, end - pos)
        if written > 0L then
          pos += math.min(end - pos, written.toInt)
        else if written == 0L then
          enqueue(bytes, pos, end - pos)
          return true
        else
          clear()
          return false
      true
    else
      enqueue(bytes, safeOffset, safeLen)
      flush(writer)

  /** Flushes queued bytes through `writer` until empty, `EAGAIN` (`0`), or hard error (`< 0`).
    *
    * Returns `false` (and clears the queue) only when `writer` returns `< 0`.
    */
  def flush(writer: (Array[Byte], Int, Int) => Long): Boolean =
    while head < tail do
      val written = writer(buf, head, tail - head)
      if written > 0L then
        head += math.min(tail - head, written.toInt)
      else if written == 0L then
        return true
      else
        clear()
        return false
    clear()
    true

  private def ensureSpace(incoming: Int): Unit =
    val used = tail - head
    if buf.length - tail >= incoming then return
    if buf.length - used >= incoming then
      if used > 0 then System.arraycopy(buf, head, buf, 0, used)
      head = 0
      tail = used
      return
    var nextCap = buf.length
    val needed = used + incoming
    while nextCap < needed do
      nextCap = if nextCap > (Int.MaxValue / 2) then needed else nextCap * 2
    val grown = new Array[Byte](nextCap)
    if used > 0 then System.arraycopy(buf, head, grown, 0, used)
    buf = grown
    head = 0
    tail = used

/** Result of resolving a live-reload logo change without discarding a working texture on error. */
final case class LogoReloadOutcome(
    logoMode: LogoMode,
    logoPath: String,
    logoTexId: Int,
    texToUnload: Int,
    rolledBack: Boolean
)

/** Pure host/loop helpers extracted from [[Main]] for headless unit testing. */
object MainLoopHelpers:
  val DefaultWinW: Int = 1280
  val DefaultWinH: Int = 720
  val PtyBatchBytes: Int = 65536
  val PtyBatchNs: Long = 4_000_000L
  val WheelScrollLines: Int = 3
  val FontZoomStep: Float = 1.0f

  /** Computes `terma_wait_events` timeout (`-1` = block indefinitely until SDL/PTY event).
    *
    * When `deckVisible` is `false`, telemetry ticks are suppressed so the hidden deck never wakes
    * the process at 1 Hz. Pending PTY reads wake immediately (`0`), pending non-blocking PTY
    * writes retry promptly (`1` ms), and active `?2026h` sync output stays bounded by its deadline.
    */
  def computeWaitTimeoutMs(
      syncRemainingMs: Int,
      telemetryRemainingMs: Long,
      deckVisible: Boolean = true,
      hasPendingWrites: Boolean = false,
      hasPendingPtyRead: Boolean = false
  ): Int =
    if hasPendingPtyRead then 0
    else
      var best: Long = -1L
      if syncRemainingMs > 0 then
        best = syncRemainingMs.toLong
      if deckVisible then
        val telClamped =
          if telemetryRemainingMs <= 0L then 0L
          else if telemetryRemainingMs > Int.MaxValue.toLong then Int.MaxValue.toLong
          else telemetryRemainingMs
        best = if best < 0L then telClamped else math.min(best, telClamped)
      if hasPendingWrites then
        best = if best < 0L then 1L else math.min(best, 1L)
      if best < 0L then -1 else best.toInt

  /** Resolves deck logo reload transitions, rolling back on load failure when a working texture exists. */
  def resolveLogoReload(
      currentMode: LogoMode,
      currentPath: String,
      currentTexId: Int,
      nextMode: LogoMode,
      nextPath: String,
      logoChanged: Boolean,
      loadImage: String => Int
  ): LogoReloadOutcome =
    if !logoChanged then
      LogoReloadOutcome(nextMode, nextPath, currentTexId, texToUnload = 0, rolledBack = false)
    else if nextMode != LogoMode.Image then
      LogoReloadOutcome(nextMode, nextPath, logoTexId = 0, texToUnload = currentTexId, rolledBack = false)
    else
      val loadedTexId = loadImage(nextPath)
      if loadedTexId != 0 then
        LogoReloadOutcome(nextMode, nextPath, logoTexId = loadedTexId, texToUnload = currentTexId, rolledBack = false)
      else if currentTexId != 0 then
        LogoReloadOutcome(currentMode, currentPath, logoTexId = currentTexId, texToUnload = 0, rolledBack = true)
      else
        LogoReloadOutcome(nextMode, nextPath, logoTexId = 0, texToUnload = 0, rolledBack = false)

  /** Returns `true` when drawable dimensions are non-positive (e.g. minimized/unmapped `0x0`),
    * so layout and scrollback reflow are skipped until a valid size arrives.
    */
  def shouldSkipResize(winW: Int, winH: Int): Boolean =
    winW <= 0 || winH <= 0

  /** Computes terminal column count from drawable width, cell width, and horizontal window padding. */
  def computeCols(winW: Int, cellW: Int, padX: Int = 0): Int =
    val safeCellW = math.max(1, cellW)
    val usableW = math.max(0, winW - 2 * math.max(0, padX))
    math.max(1, usableW / safeCellW)

  /** Gates one-shot shortcuts (`ToggleDeck`, `ReloadConfig`, `Copy`) against key auto-repeat events. */
  def shouldTriggerShortcut(action: ShortcutAction, isRepeat: Boolean): Boolean =
    if !isRepeat then true
    else
      action match
        case ShortcutAction.ToggleDeck | ShortcutAction.ReloadConfig | ShortcutAction.Copy =>
          false
        case ShortcutAction.FontIncrease | ShortcutAction.FontDecrease |
             ShortcutAction.ScrollPageUp | ShortcutAction.ScrollPageDown |
             ShortcutAction.Paste =>
          true

  /** Maps drawable pixel coordinates `(xPx, yPx)` to 0-based shell `(col, row)`, matching `renderer.zig`.
    *
    * Returns `None` when the pointer lies above the first rendered shell row (`yPx < deckHeightPx + padY`).
    */
  def pixelToShellCell(
      xPx: Int,
      yPx: Int,
      deckHeightPx: Int,
      cellW: Int,
      cellH: Int,
      cols: Int,
      shellRows: Int,
      padX: Int = 0,
      padY: Int = 0
  ): Option[(Int, Int)] =
    if cellW <= 0 || cellH <= 0 || cols <= 0 || shellRows <= 0 then None
    else
      val safePadX = math.max(0, padX)
      val safePadY = math.max(0, padY)
      val shellY = yPx - (math.max(0, deckHeightPx) + safePadY)
      if shellY < 0 then None
      else
        val col = clampInt(math.max(0, xPx - safePadX) / cellW, 0, cols - 1)
        val row = clampInt(shellY / cellH, 0, shellRows - 1)
        Some((col, row))

  /** Clamps pixel coordinates into the visible shell cell range for drag/release tracking. */
  def pixelToShellCellClamped(
      xPx: Int,
      yPx: Int,
      deckHeightPx: Int,
      cellW: Int,
      cellH: Int,
      cols: Int,
      shellRows: Int,
      padX: Int = 0,
      padY: Int = 0
  ): (Int, Int) =
    if cols <= 0 || shellRows <= 0 then (0, 0)
    else
      val safeCellW = math.max(1, cellW)
      val safeCellH = math.max(1, cellH)
      val safePadX = math.max(0, padX)
      val safePadY = math.max(0, padY)
      val shellX = math.max(0, xPx - safePadX)
      val shellY = math.max(0, yPx - (math.max(0, deckHeightPx) + safePadY))
      val col = clampInt(shellX / safeCellW, 0, cols - 1)
      val row = clampInt(shellY / safeCellH, 0, shellRows - 1)
      (col, row)

  /** Converts a shell-local `(col, screenRow)` into an absolute logical [[GridPoint]] including scrollback. */
  def shellCellToLogical(screen: ScreenBuffer, col: Int, screenRow: Int): GridPoint =
    val topLogical = math.max(0, screen.historySize - screen.viewportOffset)
    val maxRow = math.max(0, screen.totalLines - 1)
    GridPoint(clampInt(topLogical + screenRow, 0, maxRow), col)

  /** Decides whether a `TERMA_EVENT_KEY` should be forwarded to [[KeyEncoder.encodeKey]].
    *
    * Because `SDL_StartTextInput` delivers printable characters via `TERMA_EVENT_TEXT`, plain
    * printable keys and keypad digits/operators (when not in application keypad mode) are skipped
    * here so characters are never emitted twice.
    */
  def shouldEncodeKey(sdlKey: Int, mods: Int, appKeypad: Boolean): Boolean =
    if sdlKey == SdlKey.Unknown then return false
    if (sdlKey >= SdlKey.Lctrl && sdlKey <= SdlKey.Rgui) ||
      sdlKey == SdlKey.CapsLock ||
      sdlKey == SdlKey.NumLockClear ||
      sdlKey == SdlKey.ScrollLock
    then return false

    val hasCtrl = (mods & KeyMod.Ctrl) != 0
    val hasAlt = (mods & KeyMod.Alt) != 0
    val hasGui = (mods & KeyMod.Gui) != 0
    if hasGui then return false
    if hasCtrl || hasAlt then return true

    sdlKey match
      case SdlKey.Up | SdlKey.Down | SdlKey.Left | SdlKey.Right |
           SdlKey.Home | SdlKey.End |
           SdlKey.Insert | SdlKey.Delete | SdlKey.PageUp | SdlKey.PageDown |
           SdlKey.F1 | SdlKey.F2 | SdlKey.F3 | SdlKey.F4 |
           SdlKey.F5 | SdlKey.F6 | SdlKey.F7 | SdlKey.F8 |
           SdlKey.F9 | SdlKey.F10 | SdlKey.F11 | SdlKey.F12 |
           SdlKey.Return | SdlKey.Backspace | SdlKey.Tab | SdlKey.Escape |
           SdlKey.KpEnter =>
        true
      case SdlKey.KpDivide | SdlKey.KpMultiply | SdlKey.KpMinus | SdlKey.KpPlus |
           SdlKey.KpEquals | SdlKey.KpPeriod |
           SdlKey.Kp0 | SdlKey.Kp1 | SdlKey.Kp2 | SdlKey.Kp3 | SdlKey.Kp4 |
           SdlKey.Kp5 | SdlKey.Kp6 | SdlKey.Kp7 | SdlKey.Kp8 | SdlKey.Kp9 =>
        appKeypad && (mods & KeyMod.Num) == 0
      case _ =>
        false

  def clampFontSize(size: Float): Float =
    math.max(Config.MinFontSize.toFloat, math.min(Config.MaxFontSize.toFloat, size))

  def expandHome(rawPath: String, home: String): String =
    BuiltinArt.expandHome(rawPath, home)

  def sdlMouseButtonToXterm(sdlButton: Int): Option[Int] = sdlButton match
    case 1 => Some(0)
    case 2 => Some(1)
    case 3 => Some(2)
    case _ => None

  def sdlButtonMaskToXterm(buttonMask: Int): Int =
    if (buttonMask & 0x01) != 0 then 0
    else if (buttonMask & 0x02) != 0 then 1
    else if (buttonMask & 0x04) != 0 then 2
    else 3

  final case class CliOptions(
      dir: Option[String] = None,
      appId: Option[String] = None,
      title: Option[String] = None,
      command: IndexedSeq[String] = IndexedSeq.empty
  )

  def parseCliArgs(args: Array[String]): CliOptions =
    var dir: Option[String] = None
    var appId: Option[String] = None
    var title: Option[String] = None
    val cmd = IndexedSeq.newBuilder[String]
    var i = 0
    while i < args.length do
      val a = args(i)
      if a == "-e" || a == "--" then
        var j = i + 1
        while j < args.length do
          cmd += args(j)
          j += 1
        i = args.length
      else if a.startsWith("--dir=") then
        dir = Some(a.substring("--dir=".length))
        i += 1
      else if a.startsWith("--working-directory=") then
        dir = Some(a.substring("--working-directory=".length))
        i += 1
      else if (a == "--dir" || a == "--working-directory") && i + 1 < args.length then
        dir = Some(args(i + 1))
        i += 2
      else if a.startsWith("--app-id=") then
        appId = Some(a.substring("--app-id=".length))
        i += 1
      else if a.startsWith("--class=") then
        appId = Some(a.substring("--class=".length))
        i += 1
      else if (a == "--app-id" || a == "--class") && i + 1 < args.length then
        appId = Some(args(i + 1))
        i += 2
      else if a.startsWith("--title=") then
        title = Some(a.substring("--title=".length))
        i += 1
      else if (a == "--title" || a == "-T") && i + 1 < args.length then
        title = Some(args(i + 1))
        i += 2
      else if !a.startsWith("-") then
        var j = i
        while j < args.length do
          cmd += args(j)
          j += 1
        i = args.length
      else
        i += 1
    CliOptions(
      dir = dir.filter(_.nonEmpty),
      appId = appId.filter(_.nonEmpty),
      title = title.filter(_.nonEmpty),
      command = cmd.result()
    )

  def sanitizeCString(raw: String): String =
    if raw == null then ""
    else if raw.indexOf('\u0000') < 0 then raw
    else raw.replace("\u0000", "")

  private inline def clampInt(v: Int, lo: Int, hi: Int): Int =
    if v < lo then lo
    else if v > hi then hi
    else v

object Main:
  private val EventCap: Int = 64
  private val ClipboardCap: Int = 262144
  private val FocusInBytes: Array[Byte] = "\u001b[I".getBytes(StandardCharsets.US_ASCII)
  private val FocusOutBytes: Array[Byte] = "\u001b[O".getBytes(StandardCharsets.US_ASCII)

  private final class CellBuffer:
    var ptr: Ptr[Byte] = null
    private var capacityCells: Int = 0

    def ensureCapacity(cells: Int): Boolean =
      val needed = math.max(1, cells)
      if ptr != null && needed <= capacityCells then return true
      val bytes = needed.toLong * 16L
      val next = stdlib.malloc(bytes.toCSize)
      if next == null then false
      else
        if ptr != null then stdlib.free(ptr)
        ptr = next
        capacityCells = needed
        true

    def free(): Unit =
      if ptr != null then
        stdlib.free(ptr)
        ptr = null
        capacityCells = 0

  def main(args: Array[String]): Unit =
    val cli = MainLoopHelpers.parseCliArgs(args)
    val code = run(cli)
    if code != 0 then sys.exit(code)

  private def run(cli: MainLoopHelpers.CliOptions): Int =
    val configPath = Config.defaultPath
    val homeDir = sys.env.getOrElse("HOME", "")
    var config = Config.loadOrDefault(configPath)
    var theme = config.resolvedTheme
    var shortcutRouter = config.keybinds.toShortcutRouter
    var activeFontSize = config.font.size

    cli.dir.foreach { rawDir =>
      val targetDir = MainLoopHelpers.expandHome(MainLoopHelpers.sanitizeCString(rawDir), homeDir)
      if targetDir.nonEmpty then
        Zone {
          val rc = unistd.chdir(toCString(targetDir))
          if rc != 0 then
            System.err.println(s"[terma] Warning: failed to chdir to '$targetDir'")
        }
    }

    val effectiveAppId = MainLoopHelpers.sanitizeCString(cli.appId.getOrElse("terma"))
    Zone {
      NativeApi.terma_set_app_id(toCString(effectiveAppId))
    }

    val initRc = Zone {
      NativeApi.terma_init(
        toCString(config.font.family),
        config.font.size,
        boolToUByte(config.font.ligatures),
        MainLoopHelpers.DefaultWinW,
        MainLoopHelpers.DefaultWinH
      )
    }
    if initRc != 0 then
      System.err.println(s"[terma] Error: failed to initialize native window/font/renderer (code $initRc)")
      return 1

    cli.title.foreach { rawTitle =>
      val safeTitle = MainLoopHelpers.sanitizeCString(rawTitle)
      Zone {
        NativeApi.terma_set_window_title(toCString(safeTitle))
      }
    }

    NativeApi.terma_set_padding(config.window.paddingX, config.window.paddingY)

    val shellBuf = new CellBuffer()
    val deckBuf = new CellBuffer()
    val ptyReadPtr = stdlib.malloc(MainLoopHelpers.PtyBatchBytes.toCSize).asInstanceOf[Ptr[CUnsignedChar]]
    val clipPtr = stdlib.malloc(ClipboardCap.toCSize).asInstanceOf[Ptr[CChar]]
    val eventPtr = stdlib.malloc((EventCap.toLong * sizeof[TermaEvent].toLong).toCSize).asInstanceOf[Ptr[TermaEvent]]
    val cursorPtr = stdlib.malloc(sizeof[TermaCursor]).asInstanceOf[Ptr[TermaCursor]]
    val deckFramePtr = stdlib.malloc(sizeof[TermaDeckFrame]).asInstanceOf[Ptr[TermaDeckFrame]]
    val metricsPtr = stdlib.malloc(sizeof[TermaMetrics]).asInstanceOf[Ptr[TermaMetrics]]
    val telemetryPtr = stdlib.malloc(sizeof[TermaTelemetry]).asInstanceOf[Ptr[TermaTelemetry]]
    val sysInfoPtr = stdlib.malloc(sizeof[TermaStaticSysInfo]).asInstanceOf[Ptr[TermaStaticSysInfo]]
    val shellNamePtr = stdlib.malloc(128.toCSize).asInstanceOf[Ptr[CChar]]

    var logoTexId: Int = 0
    var ptySpawned: Boolean = false

    try
      if ptyReadPtr == null || clipPtr == null || eventPtr == null ||
        cursorPtr == null || deckFramePtr == null || metricsPtr == null ||
        telemetryPtr == null || sysInfoPtr == null || shellNamePtr == null
      then
        System.err.println("[terma] Error: failed to allocate native buffers")
        return 1

      val ptyScalaBuf = new Array[Byte](MainLoopHelpers.PtyBatchBytes)
      val textScalaBuf = new Array[Byte](32)

      var staticSysInfo = readStaticSysInfo(sysInfoPtr)
      var latestTelemetry = pollTelemetry(telemetryPtr, TelemetrySnapshot(0.0f, 0L, 0L, Float.NaN, 0L))
      var nextTelemetryMs = System.currentTimeMillis() + config.deck.refreshMs.toLong

      if config.deck.logoMode == LogoMode.Image then
        logoTexId = loadLogo(config.deck.logoPath, homeDir)

      val deckController = new DeckController(config, logoTexId)
      val selection = new Selection()
      val ptyWriteQueue = new PtyWriteQueue()
      val nativePtyWriter: (Array[Byte], Int, Int) => Long = (bytes, offset, len) =>
        val ptr = bytes.at(offset).asInstanceOf[Ptr[CUnsignedChar]]
        NativeApi.terma_pty_write(ptr, len.toCSize).toLong

      var cellW = 10
      var cellH = 20
      var winW = MainLoopHelpers.DefaultWinW
      var winH = MainLoopHelpers.DefaultWinH
      if NativeApi.terma_get_metrics(metricsPtr) == 0 then
        cellW = math.max(1, metricsPtr._1)
        cellH = math.max(1, metricsPtr._2)
        if !MainLoopHelpers.shouldSkipResize(metricsPtr._3, metricsPtr._4) then
          winW = metricsPtr._3
          winH = metricsPtr._4

      var layout = deckController.computeLayout(
        winW,
        winH,
        cellW,
        cellH,
        config.window.paddingX,
        config.window.paddingY
      )
      var cols = MainLoopHelpers.computeCols(winW, cellW, config.window.paddingX)
      var shellRows = math.max(1, layout.shellRows)

      if !shellBuf.ensureCapacity(shellRows * cols) ||
        (layout.visible && !deckBuf.ensureCapacity(layout.deckRows * cols))
      then
        System.err.println("[terma] Error: failed to allocate initial render cell buffers")
        return 1

      var shellDirty = true
      var deckDirty = true
      var needsLayoutSync = false
      var mouseTrackingDragButton: Option[Int] = None
      var lastMouseX: Int = 0
      var lastMouseY: Int = 0

      val callbacks = new TerminalCallbacks:
        override def onAltScreenChanged(active: Boolean): Unit =
          selection.clear()
          mouseTrackingDragButton = None
          if deckController.onAltScreenChanged(active) then
            needsLayoutSync = true
          shellDirty = true
          deckDirty = true

        override def onTitleChanged(title: String): Unit =
          val safeTitle = MainLoopHelpers.sanitizeCString(title)
          Zone {
            NativeApi.terma_set_window_title(toCString(safeTitle))
          }

        override def onClipboardWrite(text: String): Unit =
          setClipboard(text)

        override def onPtyReply(bytes: Array[Byte]): Unit =
          if bytes != null && bytes.nonEmpty then
            ptyWriteQueue.writeOrEnqueue(bytes, 0, bytes.length, nativePtyWriter)

      val emulator = new TerminalEmulator(
        initialCols = cols,
        initialRows = shellRows,
        scrollbackLimit = config.terminal.scrollback,
        callbacks = callbacks
      )

      def syncLayoutAndPty(forceResize: Boolean): Unit =
        val wasVisible = layout.visible
        if NativeApi.terma_get_metrics(metricsPtr) == 0 then
          if MainLoopHelpers.shouldSkipResize(metricsPtr._3, metricsPtr._4) then
            return
          cellW = math.max(1, metricsPtr._1)
          cellH = math.max(1, metricsPtr._2)
          winW = metricsPtr._3
          winH = metricsPtr._4
        val nextLayout = deckController.computeLayout(
          winW,
          winH,
          cellW,
          cellH,
          config.window.paddingX,
          config.window.paddingY
        )
        val nextCols = MainLoopHelpers.computeCols(winW, cellW, config.window.paddingX)
        val nextShellRows = math.max(1, nextLayout.shellRows)
        val changed =
          forceResize ||
            nextCols != cols ||
            nextShellRows != shellRows ||
            nextLayout != layout

        layout = nextLayout
        cols = nextCols
        shellRows = nextShellRows
        shellBuf.ensureCapacity(shellRows * cols)
        if layout.visible then
          deckBuf.ensureCapacity(layout.deckRows * cols)

        if !wasVisible && layout.visible then
          val nowMs = System.currentTimeMillis()
          latestTelemetry = pollTelemetry(telemetryPtr, latestTelemetry)
          staticSysInfo = refreshActiveShell(shellNamePtr, staticSysInfo)
          nextTelemetryMs = nowMs + config.deck.refreshMs.toLong
          deckDirty = true

        if changed then
          val remapped = emulator.resizeWithSelection(cols, shellRows, selection.currentSpan)
          selection.setSpan(remapped)
          val pxW = clampU16(cols * cellW)
          val pxH = clampU16(shellRows * cellH)
          if ptySpawned then
            NativeApi.terma_pty_resize(clampU16(cols), clampU16(shellRows), pxW, pxH)
          shellDirty = true
          deckDirty = true

      def snapViewportToBottom(): Unit =
        if emulator.screen.viewportOffset != 0 then
          emulator.screen.setViewportOffset(0)
          shellDirty = true

      def renderNow(): Unit =
        if !shellBuf.ensureCapacity(shellRows * cols) then return
        if layout.visible && !deckBuf.ensureCapacity(layout.deckRows * cols) then return

        val screen = emulator.screen
        screen.exportViewport(shellBuf.ptr, theme.fullPalette256, theme.fgRgba, selection.currentSpan)

        val modes = emulator.modes
        val cursorVisible = modes.cursorVisible && screen.viewportOffset == 0
        cursorPtr._1 = emulator.cursorRow
        cursorPtr._2 = emulator.cursorCol
        cursorPtr._3 = theme.cursorRgba.toUInt
        cursorPtr._4 = modes.cursorStyle.toAbiByte
        cursorPtr._5 = boolToUByte(cursorVisible)

        if layout.visible then
          deckController.renderCells(deckBuf.ptr, layout, cols, latestTelemetry, staticSysInfo, theme)
          val logoBounds = deckController.logoSlotBounds(
            layout,
            cellW,
            cellH,
            config.window.paddingX,
            config.window.paddingY
          )
          deckFramePtr._1 = 1.toUByte
          deckFramePtr._2 = layout.deckHeightPx
          deckFramePtr._3 = theme.bgRgba(config.deck.opacity).toUInt
          deckFramePtr._4 = theme.borderRgba.toUInt
          deckFramePtr._5 = deckBuf.ptr.asInstanceOf[Ptr[TermaCell]]
          deckFramePtr._6 = layout.deckRows
          deckFramePtr._7 = cols
          deckFramePtr._8 = logoTexId.toUInt
          deckFramePtr._9 = logoBounds.x
          deckFramePtr._10 = logoBounds.y
          deckFramePtr._11 = logoBounds.w
          deckFramePtr._12 = logoBounds.h
        else
          deckFramePtr._1 = 0.toUByte
          deckFramePtr._2 = 0
          deckFramePtr._3 = 0.toUInt
          deckFramePtr._4 = 0.toUInt
          deckFramePtr._5 = null
          deckFramePtr._6 = 0
          deckFramePtr._7 = 0
          deckFramePtr._8 = 0.toUInt
          deckFramePtr._9 = 0
          deckFramePtr._10 = 0
          deckFramePtr._11 = 0
          deckFramePtr._12 = 0

        NativeApi.terma_render_frame(
          shellBuf.ptr.asInstanceOf[Ptr[TermaCell]],
          shellRows,
          cols,
          theme.bgRgba(config.window.opacity).toUInt,
          cursorPtr,
          deckFramePtr
        )
        screen.clearDirty()
        shellDirty = false
        deckDirty = false

      def writePtyAll(bytes: Array[Byte]): Unit =
        if bytes != null && bytes.nonEmpty then
          ptyWriteQueue.writeOrEnqueue(bytes, 0, bytes.length, nativePtyWriter)

      def writePtySlice(bytes: Array[Byte], length: Int): Unit =
        if bytes != null && length > 0 then
          ptyWriteQueue.writeOrEnqueue(bytes, 0, length, nativePtyWriter)

      def handleShortcut(action: ShortcutAction): Unit = action match
        case ShortcutAction.ToggleDeck =>
          if deckController.toggleManual() then
            syncLayoutAndPty(forceResize = false)
            shellDirty = true
            deckDirty = true

        case ShortcutAction.ReloadConfig =>
          Config.reload(configPath, config) match
            case Left(err) =>
              System.err.println(s"[terma] Warning: failed to reload config '$configPath': $err; keeping current config")
            case Right(res) =>
              var nextFont = res.config.font
              var fontReloaded = false
              if res.fontChanged then
                if reloadFont(nextFont.family, nextFont.size, nextFont.ligatures) then
                  activeFontSize = nextFont.size
                  fontReloaded = true
                else
                  System.err.println(
                    s"[terma] Warning: failed to reload font '${nextFont.family}' at ${nextFont.size}pt; keeping previous font"
                  )
                  nextFont = config.font
              val logoOutcome = MainLoopHelpers.resolveLogoReload(
                currentMode = config.deck.logoMode,
                currentPath = config.deck.logoPath,
                currentTexId = logoTexId,
                nextMode = res.config.deck.logoMode,
                nextPath = res.config.deck.logoPath,
                logoChanged = res.logoChanged,
                loadImage = path => loadLogo(path, homeDir)
              )
              if logoOutcome.texToUnload != 0 then
                NativeApi.terma_unload_logo_image(logoOutcome.texToUnload.toUInt)
              if logoOutcome.rolledBack then
                System.err.println("[terma] Warning: keeping previous deck logo")
              logoTexId = logoOutcome.logoTexId

              val nextDeck = res.config.deck.copy(
                logoMode = logoOutcome.logoMode,
                logoPath = logoOutcome.logoPath
              )
              val nextCfg = res.config.copy(font = nextFont, deck = nextDeck)
              val paddingChanged =
                nextCfg.window.paddingX != config.window.paddingX ||
                  nextCfg.window.paddingY != config.window.paddingY
              config = nextCfg
              theme = nextCfg.resolvedTheme
              shortcutRouter = nextCfg.keybinds.toShortcutRouter
              NativeApi.terma_set_padding(nextCfg.window.paddingX, nextCfg.window.paddingY)
              val deckChanged = deckController.applyConfig(nextCfg, logoTexId)

              val nowMs = System.currentTimeMillis()
              if layout.visible && nextTelemetryMs - nowMs > nextCfg.deck.refreshMs.toLong then
                nextTelemetryMs = nowMs + nextCfg.deck.refreshMs.toLong

              if fontReloaded || deckChanged || paddingChanged then
                syncLayoutAndPty(forceResize = false)
              shellDirty = true
              deckDirty = true

        case ShortcutAction.Copy =>
          val text = selection.extractText(emulator.screen)
          if text.nonEmpty then setClipboard(text)

        case ShortcutAction.Paste =>
          val text = getClipboard(clipPtr)
          if text.nonEmpty then
            snapViewportToBottom()
            val encoded = KeyEncoder.encodePaste(text, emulator.modes.bracketedPaste)
            writePtyAll(encoded)

        case ShortcutAction.FontIncrease =>
          adjustFontSize(MainLoopHelpers.FontZoomStep)

        case ShortcutAction.FontDecrease =>
          adjustFontSize(-MainLoopHelpers.FontZoomStep)

        case ShortcutAction.ScrollPageUp =>
          val page = math.max(1, shellRows - 1)
          emulator.screen.scrollViewport(page)
          shellDirty = true

        case ShortcutAction.ScrollPageDown =>
          val page = math.max(1, shellRows - 1)
          emulator.screen.scrollViewport(-page)
          shellDirty = true

      def adjustFontSize(delta: Float): Unit =
        val nextSize = MainLoopHelpers.clampFontSize(activeFontSize + delta)
        if nextSize != activeFontSize then
          if reloadFont(config.font.family, nextSize, config.font.ligatures) then
            activeFontSize = nextSize
            syncLayoutAndPty(forceResize = false)
            shellDirty = true
            deckDirty = true
          else
            System.err.println(
              s"[terma] Warning: failed to reload font '${config.font.family}' at ${nextSize}pt"
            )

      def handleMouseDown(xPx: Int, yPx: Int, button: Int, mods: Int): Unit =
        lastMouseX = xPx
        lastMouseY = yPx
        val deckH = if layout.visible then layout.deckHeightPx else 0
        val modes = emulator.modes
        val trackMouse = modes.mouseMode != MouseMode.None && modes.mouseSgr && (mods & KeyMod.Shift) == 0

        MainLoopHelpers.pixelToShellCell(
          xPx,
          yPx,
          deckH,
          cellW,
          cellH,
          cols,
          shellRows,
          config.window.paddingX,
          config.window.paddingY
        ) match
          case None =>
            ()
          case Some((col, row)) =>
            if trackMouse then
              MainLoopHelpers.sdlMouseButtonToXterm(button).foreach { xtermBtn =>
                mouseTrackingDragButton = Some(xtermBtn)
                writePtyAll(KeyEncoder.encodeMouseSgr(xtermBtn, col + 1, row + 1, pressed = true, mods))
              }
            else if button == 1 then
              val pt = MainLoopHelpers.shellCellToLogical(emulator.screen, col, row)
              selection.startDrag(pt)
              shellDirty = true

      def handleMouseUp(xPx: Int, yPx: Int, button: Int, mods: Int): Unit =
        lastMouseX = xPx
        lastMouseY = yPx
        val deckH = if layout.visible then layout.deckHeightPx else 0
        val modes = emulator.modes
        val trackMouse = modes.mouseMode != MouseMode.None && modes.mouseSgr && (mods & KeyMod.Shift) == 0

        if mouseTrackingDragButton.isDefined then
          MainLoopHelpers.sdlMouseButtonToXterm(button).foreach { xtermBtn =>
            if modes.mouseMode != MouseMode.X10 && modes.mouseSgr then
              val (col, row) =
                MainLoopHelpers.pixelToShellCellClamped(
                  xPx,
                  yPx,
                  deckH,
                  cellW,
                  cellH,
                  cols,
                  shellRows,
                  config.window.paddingX,
                  config.window.paddingY
                )
              writePtyAll(KeyEncoder.encodeMouseSgr(xtermBtn, col + 1, row + 1, pressed = false, mods))
            if mouseTrackingDragButton.contains(xtermBtn) then
              mouseTrackingDragButton = None
          }
        else if selection.isDragging && button == 1 then
          val (col, row) =
            MainLoopHelpers.pixelToShellCellClamped(
              xPx,
              yPx,
              deckH,
              cellW,
              cellH,
              cols,
              shellRows,
              config.window.paddingX,
              config.window.paddingY
            )
          val pt = MainLoopHelpers.shellCellToLogical(emulator.screen, col, row)
          selection.endDrag(pt)
          selection.currentSpan.foreach { span =>
            if span.start == span.end then selection.clear()
          }
          shellDirty = true
        else if trackMouse && modes.mouseMode != MouseMode.X10 then
          MainLoopHelpers.pixelToShellCell(
            xPx,
            yPx,
            deckH,
            cellW,
            cellH,
            cols,
            shellRows,
            config.window.paddingX,
            config.window.paddingY
          ).foreach {
            case (col, row) =>
              MainLoopHelpers.sdlMouseButtonToXterm(button).foreach { xtermBtn =>
                writePtyAll(KeyEncoder.encodeMouseSgr(xtermBtn, col + 1, row + 1, pressed = false, mods))
              }
          }

      def handleMouseMove(xPx: Int, yPx: Int, buttonMask: Int, mods: Int): Unit =
        lastMouseX = xPx
        lastMouseY = yPx
        val deckH = if layout.visible then layout.deckHeightPx else 0
        val modes = emulator.modes
        val trackMouse = modes.mouseMode != MouseMode.None && modes.mouseSgr && (mods & KeyMod.Shift) == 0

        if selection.isDragging then
          val (col, row) =
            MainLoopHelpers.pixelToShellCellClamped(
              xPx,
              yPx,
              deckH,
              cellW,
              cellH,
              cols,
              shellRows,
              config.window.paddingX,
              config.window.paddingY
            )
          val pt = MainLoopHelpers.shellCellToLogical(emulator.screen, col, row)
          selection.updateDrag(pt)
          shellDirty = true
        else if trackMouse then
          val shouldReport =
            modes.mouseMode == MouseMode.AnyEvent ||
              (modes.mouseMode == MouseMode.ButtonEvent && buttonMask != 0)
          if shouldReport then
            val cellOpt =
              if buttonMask != 0 then
                Some(
                  MainLoopHelpers.pixelToShellCellClamped(
                    xPx,
                    yPx,
                    deckH,
                    cellW,
                    cellH,
                    cols,
                    shellRows,
                    config.window.paddingX,
                    config.window.paddingY
                  )
                )
              else
                MainLoopHelpers.pixelToShellCell(
                  xPx,
                  yPx,
                  deckH,
                  cellW,
                  cellH,
                  cols,
                  shellRows,
                  config.window.paddingX,
                  config.window.paddingY
                )
            cellOpt.foreach { case (col, row) =>
              val xtermBtn = mouseTrackingDragButton.getOrElse(MainLoopHelpers.sdlButtonMaskToXterm(buttonMask))
              writePtyAll(KeyEncoder.encodeMouseSgr(xtermBtn | 32, col + 1, row + 1, pressed = true, mods))
            }

      def handleMouseWheel(dy: Int, mods: Int): Unit =
        if dy == 0 then return
        val modes = emulator.modes
        val trackMouse = modes.mouseMode != MouseMode.None && modes.mouseSgr && (mods & KeyMod.Shift) == 0
        if trackMouse then
          val deckH = if layout.visible then layout.deckHeightPx else 0
          MainLoopHelpers.pixelToShellCell(
            lastMouseX,
            lastMouseY,
            deckH,
            cellW,
            cellH,
            cols,
            shellRows,
            config.window.paddingX,
            config.window.paddingY
          ).foreach {
            case (col, row) =>
              val btn = if dy > 0 then 64 else 65
              val repeats = math.min(10, math.abs(dy))
              var i = 0
              while i < repeats do
                writePtyAll(KeyEncoder.encodeMouseSgr(btn, col + 1, row + 1, pressed = true, mods))
                i += 1
          }
        else
          emulator.screen.scrollViewport(dy * MainLoopHelpers.WheelScrollLines)
          shellDirty = true

      val spawnRc =
        if cli.command.nonEmpty then
          Zone {
            val argc = cli.command.length
            val argvPtr = alloc[CString](argc)
            var idx = 0
            while idx < argc do
              argvPtr(idx) = toCString(MainLoopHelpers.sanitizeCString(cli.command(idx)))
              idx += 1
            NativeApi.terma_pty_spawn_argv(argvPtr, argc, clampU16(cols), clampU16(shellRows))
          }
        else
          val shellPath = config.terminal.resolvedShell
          Zone {
            NativeApi.terma_pty_spawn(toCString(shellPath), clampU16(cols), clampU16(shellRows))
          }
      if spawnRc != 0 then
        val desc = if cli.command.nonEmpty then cli.command.head else config.terminal.resolvedShell
        System.err.println(s"[terma] Error: failed to spawn '$desc' (code $spawnRc)")
        return 1
      ptySpawned = true
      staticSysInfo = refreshActiveShell(shellNamePtr, staticSysInfo)
      NativeApi.terma_pty_resize(
        clampU16(cols),
        clampU16(shellRows),
        clampU16(cols * cellW),
        clampU16(shellRows * cellH)
      )

      // Render initial frame immediately so the top deck and prompt frame appear without delay.
      renderNow()

      var running = true
      var ptyPending = false

      while running && NativeApi.terma_pty_is_alive().toInt == 1 do
        val nowMs = System.currentTimeMillis()
        val syncRem = emulator.remainingSyncMs(nowMs)
        val telRem = if layout.visible then math.max(0L, nextTelemetryMs - nowMs) else 0L
        val timeoutMs = MainLoopHelpers.computeWaitTimeoutMs(
          syncRemainingMs = syncRem,
          telemetryRemainingMs = telRem,
          deckVisible = layout.visible,
          hasPendingWrites = ptyWriteQueue.nonEmpty,
          hasPendingPtyRead = ptyPending
        )

        val evCount = NativeApi.terma_wait_events(timeoutMs, eventPtr, EventCap)
        var ptyReadable = ptyPending
        ptyPending = false
        var resizePending = false

        var i = 0
        while i < evCount && running do
          val ev = eventPtr + i
          ev._1 match
            case TermaAbi.EventQuit =>
              running = false
            case TermaAbi.EventPtyReadable =>
              ptyReadable = true
            case TermaAbi.EventResize =>
              resizePending = true
            case TermaAbi.EventFocus =>
              if emulator.modes.focusReporting then
                writePtyAll(if ev._2 != 0 then FocusInBytes else FocusOutBytes)
            case TermaAbi.EventKey =>
              val sdlKey = ev._2
              val isRepeat = ev._3 != 0
              val mods = ev._5.toInt
              shortcutRouter.matchKey(sdlKey, mods) match
                case Some(action) =>
                  if MainLoopHelpers.shouldTriggerShortcut(action, isRepeat) then
                    handleShortcut(action)
                case None =>
                  val modes = emulator.modes
                  if MainLoopHelpers.shouldEncodeKey(sdlKey, mods, modes.appKeypad) then
                    val encoded = KeyEncoder.encodeKey(sdlKey, mods, modes)
                    if encoded.nonEmpty then
                      snapViewportToBottom()
                      writePtyAll(encoded)
            case TermaAbi.EventText =>
              val len = math.min(32, ev._7.toInt)
              if len > 0 then
                val textPtr = ev.at6.asInstanceOf[Ptr[CChar]]
                var k = 0
                while k < len do
                  textScalaBuf(k) = textPtr(k)
                  k += 1
                snapViewportToBottom()
                writePtySlice(textScalaBuf, len)
            case TermaAbi.EventMouseDown =>
              handleMouseDown(ev._2, ev._3, ev._4, ev._5.toInt)
            case TermaAbi.EventMouseUp =>
              handleMouseUp(ev._2, ev._3, ev._4, ev._5.toInt)
            case TermaAbi.EventMouseMove =>
              handleMouseMove(ev._2, ev._3, ev._4, ev._5.toInt)
            case TermaAbi.EventMouseWheel =>
              handleMouseWheel(ev._3, ev._5.toInt)
            case _ =>
              ()
          i += 1

        if running && resizePending then
          syncLayoutAndPty(forceResize = false)

        if running && ptyReadable then
          val startNs = System.nanoTime()
          var totalRead = 0
          var keepReading = true
          while keepReading && totalRead < MainLoopHelpers.PtyBatchBytes do
            val remaining = MainLoopHelpers.PtyBatchBytes - totalRead
            val n = NativeApi.terma_pty_read(ptyReadPtr, remaining.toCSize).toLong
            if n > 0L then
              val chunk = n.toInt
              string.memcpy(ptyScalaBuf.at(0), ptyReadPtr.asInstanceOf[Ptr[Byte]], chunk.toCSize)
              emulator.feed(ptyScalaBuf, chunk)
              totalRead += chunk
              shellDirty = true
              if (System.nanoTime() - startNs) >= MainLoopHelpers.PtyBatchNs then
                ptyPending = true
                keepReading = false
            else if n == 0L then
              keepReading = false
            else
              running = false
              keepReading = false

          if running && totalRead >= MainLoopHelpers.PtyBatchBytes then
            ptyPending = true

        if running && needsLayoutSync then
          needsLayoutSync = false
          syncLayoutAndPty(forceResize = false)

        if running && ptyWriteQueue.nonEmpty then
          ptyWriteQueue.flush(nativePtyWriter)

        if running then
          val afterIoMs = System.currentTimeMillis()
          if layout.visible && afterIoMs >= nextTelemetryMs then
            latestTelemetry = pollTelemetry(telemetryPtr, latestTelemetry)
            staticSysInfo = refreshActiveShell(shellNamePtr, staticSysInfo)
            nextTelemetryMs = afterIoMs + config.deck.refreshMs.toLong
            deckDirty = true

          val canRender = !emulator.isSyncOutputActive(afterIoMs)
          if canRender && (shellDirty || deckDirty || emulator.screen.hasDirtyRows) then
            renderNow()
      0
    finally
      shellBuf.free()
      deckBuf.free()
      if ptyReadPtr != null then stdlib.free(ptyReadPtr.asInstanceOf[Ptr[Byte]])
      if clipPtr != null then stdlib.free(clipPtr.asInstanceOf[Ptr[Byte]])
      if eventPtr != null then stdlib.free(eventPtr.asInstanceOf[Ptr[Byte]])
      if cursorPtr != null then stdlib.free(cursorPtr.asInstanceOf[Ptr[Byte]])
      if deckFramePtr != null then stdlib.free(deckFramePtr.asInstanceOf[Ptr[Byte]])
      if metricsPtr != null then stdlib.free(metricsPtr.asInstanceOf[Ptr[Byte]])
      if telemetryPtr != null then stdlib.free(telemetryPtr.asInstanceOf[Ptr[Byte]])
      if sysInfoPtr != null then stdlib.free(sysInfoPtr.asInstanceOf[Ptr[Byte]])
      if shellNamePtr != null then stdlib.free(shellNamePtr.asInstanceOf[Ptr[Byte]])
      if logoTexId != 0 then
        NativeApi.terma_unload_logo_image(logoTexId.toUInt)
      if ptySpawned then
        NativeApi.terma_pty_close()
      NativeApi.terma_shutdown()

  private def loadLogo(rawPath: String, homeDir: String): Int =
    val expanded = MainLoopHelpers.expandHome(rawPath, homeDir)
    if expanded.isEmpty then 0
    else
      val texId = Zone {
        NativeApi.terma_load_logo_image(toCString(expanded)).toInt
      }
      if texId == 0 then
        System.err.println(s"[terma] Warning: failed to load deck logo image '$expanded'; falling back to ASCII logo")
      texId

  private def reloadFont(family: String, size: Float, ligatures: Boolean): Boolean =
    Zone {
      NativeApi.terma_reload_font(
        toCString(family),
        size,
        boolToUByte(ligatures)
      ) == 0
    }

  private def getClipboard(buf: Ptr[CChar]): String =
    val n = NativeApi.terma_clipboard_get(buf, ClipboardCap.toCSize)
    if n <= 0 then ""
    else
      val safeLen = math.min(n, ClipboardCap - 1)
      val bytes = new Array[Byte](safeLen)
      string.memcpy(bytes.at(0), buf.asInstanceOf[Ptr[Byte]], safeLen.toCSize)
      new String(bytes, StandardCharsets.UTF_8)

  private def setClipboard(text: String): Unit =
    val safe = MainLoopHelpers.sanitizeCString(text)
    Zone {
      NativeApi.terma_clipboard_set(toCString(safe))
    }

  private def refreshActiveShell(buf: Ptr[CChar], current: StaticSysInfo): StaticSysInfo =
    val n = NativeApi.terma_get_active_shell(buf, 128.toCSize)
    if n > 0 then
      val safeLen = math.min(n, 127)
      val bytes = new Array[Byte](safeLen)
      var i = 0
      while i < safeLen do
        bytes(i) = buf(i)
        i += 1
      val live = new String(bytes, StandardCharsets.UTF_8)
      if live != current.shellName then current.copy(shellName = live) else current
    else current

  private def pollTelemetry(
      telemetryPtr: Ptr[TermaTelemetry],
      fallback: TelemetrySnapshot
  ): TelemetrySnapshot =
    if NativeApi.terma_poll_telemetry(telemetryPtr) == 0 then
      TelemetrySnapshot(
        cpuPercent = telemetryPtr._1,
        memUsedBytes = telemetryPtr._2.toLong,
        memTotalBytes = telemetryPtr._3.toLong,
        tempCelsius = telemetryPtr._4,
        uptimeSeconds = telemetryPtr._5.toLong
      )
    else fallback

  private def readStaticSysInfo(infoPtr: Ptr[TermaStaticSysInfo]): StaticSysInfo =
    if NativeApi.terma_get_static_sysinfo(infoPtr) == 0 then
      StaticSysInfo(
        osName = readFixedCString(infoPtr.at1.asInstanceOf[Ptr[CChar]], 128),
        hostName = readFixedCString(infoPtr.at2.asInstanceOf[Ptr[CChar]], 128),
        kernel = readFixedCString(infoPtr.at3.asInstanceOf[Ptr[CChar]], 128),
        wmName = readFixedCString(infoPtr.at4.asInstanceOf[Ptr[CChar]], 128),
        shellName = readFixedCString(infoPtr.at5.asInstanceOf[Ptr[CChar]], 128)
      )
    else StaticSysInfo("Linux", "", "", "", "")

  private def readFixedCString(ptr: Ptr[CChar], maxLen: Int): String =
    val bytes = new Array[Byte](maxLen)
    var len = 0
    while len < maxLen && ptr(len) != 0.toByte do
      bytes(len) = ptr(len)
      len += 1
    new String(bytes, 0, len, StandardCharsets.UTF_8)

  private inline def boolToUByte(v: Boolean): UByte =
    if v then 1.toUByte else 0.toUByte

  private inline def clampU16(v: Int): UShort =
    if v < 0 then 0.toUShort
    else if v > 65535 then 65535.toUShort
    else v.toUShort
