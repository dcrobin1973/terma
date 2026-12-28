package terma

import java.nio.charset.StandardCharsets
import terma.config.LogoMode
import terma.grid.{GridPoint, ScreenBuffer}
import terma.input.{KeyMod, SdlKey, ShortcutAction}

class MainLoopSpec extends munit.FunSuite:

  test("computeWaitTimeoutMs bounds wait by ?2026h, telemetry tick, hidden deck, and pending IO"):
    assertEquals(MainLoopHelpers.computeWaitTimeoutMs(0, 1000L), 1000)
    assertEquals(MainLoopHelpers.computeWaitTimeoutMs(0, 0L), 0)
    assertEquals(MainLoopHelpers.computeWaitTimeoutMs(0, -50L), 0)
    assertEquals(MainLoopHelpers.computeWaitTimeoutMs(45, 950L), 45)
    assertEquals(MainLoopHelpers.computeWaitTimeoutMs(80, 20L), 20)
    assertEquals(MainLoopHelpers.computeWaitTimeoutMs(0, Long.MaxValue), Int.MaxValue)
    // Hidden deck blocks indefinitely (-1) when neither sync deadline nor pending IO needs waking.
    assertEquals(MainLoopHelpers.computeWaitTimeoutMs(0, 0L, deckVisible = false), -1)
    assertEquals(MainLoopHelpers.computeWaitTimeoutMs(0, 500L, deckVisible = false), -1)
    assertEquals(MainLoopHelpers.computeWaitTimeoutMs(45, 500L, deckVisible = false), 45)
    assertEquals(MainLoopHelpers.computeWaitTimeoutMs(0, 500L, deckVisible = false, hasPendingWrites = true), 1)
    assertEquals(MainLoopHelpers.computeWaitTimeoutMs(80, 500L, deckVisible = true, hasPendingWrites = true), 1)
    assertEquals(MainLoopHelpers.computeWaitTimeoutMs(0, 0L, deckVisible = true, hasPendingWrites = true), 0)
    assertEquals(MainLoopHelpers.computeWaitTimeoutMs(45, 500L, deckVisible = false, hasPendingPtyRead = true), 0)

  test("PtyWriteQueue preserves FIFO order across EAGAIN, partial writes, large pastes, and errors"):
    val q = new PtyWriteQueue(initialCapacity = 64)
    val sent = new java.io.ByteArrayOutputStream()
    var maxPerCall = 0
    var eagainBudget = 0

    val writer: (Array[Byte], Int, Int) => Long = (buf, off, len) =>
      if eagainBudget > 0 then
        eagainBudget -= 1
        0L
      else
        val n = math.min(len, maxPerCall)
        sent.write(buf, off, n)
        n.toLong

    // Partial write followed by EAGAIN preserves exact payload including bracketed paste terminator.
    val paste = ("\u001b[200~" + ("x" * 200) + "\u001b[201~").getBytes(StandardCharsets.UTF_8)
    maxPerCall = 16
    eagainBudget = 1
    assertEquals(q.writeOrEnqueue(paste, 0, paste.length, writer), true)
    assertEquals(q.pendingBytes, paste.length)

    // Subsequent writes while queued stay strictly ordered behind buffered paste bytes.
    val followUp = "NEXT".getBytes(StandardCharsets.UTF_8)
    eagainBudget = 1
    assertEquals(q.writeOrEnqueue(followUp, 0, followUp.length, writer), true)
    assertEquals(q.pendingBytes, paste.length + followUp.length)

    // Partial flush drains chunk by chunk without losing a single byte.
    maxPerCall = 37
    var guard = 0
    while q.nonEmpty && guard < 100 do
      assertEquals(q.flush(writer), true)
      guard += 1
    assertEquals(q.isEmpty, true)
    assertEquals(
      new String(sent.toByteArray, StandardCharsets.UTF_8),
      new String(paste ++ followUp, StandardCharsets.UTF_8)
    )

    // Fast path writes directly when queue is empty and buffer fits.
    sent.reset()
    val fast = "abc".getBytes(StandardCharsets.UTF_8)
    maxPerCall = 64
    assertEquals(q.writeOrEnqueue(fast, 0, fast.length, writer), true)
    assertEquals(q.isEmpty, true)
    assertEquals(new String(sent.toByteArray, StandardCharsets.UTF_8), "abc")

    // Hard write error (< 0) clears queued bytes and returns false.
    q.enqueue(followUp)
    assertEquals(q.nonEmpty, true)
    val failing: (Array[Byte], Int, Int) => Long = (_, _, _) => -1L
    assertEquals(q.flush(failing), false)
    assertEquals(q.isEmpty, true)

  test("resolveLogoReload keeps working texture and rolls back path on failure, unloads only on swap/exit"):
    // 1. No change -> preserve current tex, unload nothing.
    val unchanged = MainLoopHelpers.resolveLogoReload(
      LogoMode.Image, "/ok.png", currentTexId = 7,
      LogoMode.Image, "/ok.png", logoChanged = false,
      loadImage = _ => fail("should not call loadImage")
    )
    assertEquals(unchanged, LogoReloadOutcome(LogoMode.Image, "/ok.png", logoTexId = 7, texToUnload = 0, rolledBack = false))

    // 2. Bad replacement image while working texId=7 is active -> keep old texId and rollback mode/path.
    val failedSwap = MainLoopHelpers.resolveLogoReload(
      LogoMode.Image, "/ok.png", currentTexId = 7,
      LogoMode.Image, "/broken.png", logoChanged = true,
      loadImage = _ => 0
    )
    assertEquals(failedSwap, LogoReloadOutcome(LogoMode.Image, "/ok.png", logoTexId = 7, texToUnload = 0, rolledBack = true))

    // 3. After user fixes /broken.png, retry succeeds -> swap to new texId=12 and unload old texId=7.
    val goodSwap = MainLoopHelpers.resolveLogoReload(
      failedSwap.logoMode, failedSwap.logoPath, failedSwap.logoTexId,
      LogoMode.Image, "/broken.png", logoChanged = true,
      loadImage = _ => 12
    )
    assertEquals(goodSwap, LogoReloadOutcome(LogoMode.Image, "/broken.png", logoTexId = 12, texToUnload = 7, rolledBack = false))

    // 4. Switching away from Image to Ascii -> unload active texId=12.
    val toAscii = MainLoopHelpers.resolveLogoReload(
      LogoMode.Image, "/broken.png", currentTexId = 12,
      LogoMode.Ascii, "", logoChanged = true,
      loadImage = _ => fail("should not call loadImage")
    )
    assertEquals(toAscii, LogoReloadOutcome(LogoMode.Ascii, "", logoTexId = 0, texToUnload = 12, rolledBack = false))

    // 5. Failing initial image when no previous texture exists -> texId=0, unload nothing.
    val failedFromAscii = MainLoopHelpers.resolveLogoReload(
      LogoMode.Ascii, "", currentTexId = 0,
      LogoMode.Image, "/missing.png", logoChanged = true,
      loadImage = _ => 0
    )
    assertEquals(failedFromAscii, LogoReloadOutcome(LogoMode.Image, "/missing.png", logoTexId = 0, texToUnload = 0, rolledBack = false))

  test("pixelToShellCell ignores clicks in top deck and matches renderer origin (0, deckHeightPx)"):
    // Click inside deck or divider (y < 101) is ignored.
    assertEquals(MainLoopHelpers.pixelToShellCell(50, 0, 101, 10, 20, 80, 24), None)
    assertEquals(MainLoopHelpers.pixelToShellCell(50, 100, 101, 10, 20, 80, 24), None)
    // First pixel of shell maps to (0, 0).
    assertEquals(MainLoopHelpers.pixelToShellCell(0, 101, 101, 10, 20, 80, 24), Some((0, 0)))
    assertEquals(MainLoopHelpers.pixelToShellCell(25, 145, 101, 10, 20, 80, 24), Some((2, 2)))
    // Out-of-bounds right/bottom clamps to max valid cell.
    assertEquals(MainLoopHelpers.pixelToShellCell(999, 999, 101, 10, 20, 80, 24), Some((79, 23)))
    // Hidden deck (deckHeightPx = 0) uses top of window.
    assertEquals(MainLoopHelpers.pixelToShellCell(30, 40, 0, 10, 20, 80, 24), Some((3, 2)))

  test("pixelToShellCellClamped clamps drag coordinates that drift above deck or left edge"):
    assertEquals(MainLoopHelpers.pixelToShellCellClamped(-20, 15, 101, 10, 20, 80, 24), (0, 0))
    assertEquals(MainLoopHelpers.pixelToShellCellClamped(55, 1000, 101, 10, 20, 80, 24), (5, 23))

  test("pixelToShellCell and computeCols subtract window padding to match renderer.zig"):
    // Deck 5*20 + 2*8 + 1 = 117; shell row 0 starts at (padX=12, deckH+padY=125).
    assertEquals(MainLoopHelpers.pixelToShellCell(20, 116, 117, 10, 20, 80, 24, padX = 12, padY = 8), None)
    assertEquals(MainLoopHelpers.pixelToShellCell(20, 124, 117, 10, 20, 80, 24, padX = 12, padY = 8), None)
    assertEquals(MainLoopHelpers.pixelToShellCell(12, 125, 117, 10, 20, 80, 24, padX = 12, padY = 8), Some((0, 0)))
    assertEquals(MainLoopHelpers.pixelToShellCell(32, 165, 117, 10, 20, 80, 24, padX = 12, padY = 8), Some((2, 2)))
    assertEquals(MainLoopHelpers.pixelToShellCell(5, 125, 117, 10, 20, 80, 24, padX = 12, padY = 8), Some((0, 0)))
    assertEquals(MainLoopHelpers.pixelToShellCellClamped(4, 100, 117, 10, 20, 80, 24, padX = 12, padY = 8), (0, 0))
    assertEquals(MainLoopHelpers.pixelToShellCellClamped(32, 165, 117, 10, 20, 80, 24, padX = 12, padY = 8), (2, 2))
    assertEquals(MainLoopHelpers.computeCols(1280, 10, padX = 12), 125)
    assertEquals(MainLoopHelpers.computeCols(10, 10, padX = 12), 1)

  test("shouldSkipResize skips transient 0x0 or negative drawable sizes"):
    assertEquals(MainLoopHelpers.shouldSkipResize(0, 0), true)
    assertEquals(MainLoopHelpers.shouldSkipResize(0, 720), true)
    assertEquals(MainLoopHelpers.shouldSkipResize(1280, 0), true)
    assertEquals(MainLoopHelpers.shouldSkipResize(-1, 720), true)
    assertEquals(MainLoopHelpers.shouldSkipResize(1280, 720), false)
    assertEquals(MainLoopHelpers.shouldSkipResize(1, 1), false)

  test("shouldTriggerShortcut ignores auto-repeat only for one-shot shortcuts"):
    val oneShot = List(ShortcutAction.ToggleDeck, ShortcutAction.ReloadConfig, ShortcutAction.Copy)
    val repeatable = List(
      ShortcutAction.FontIncrease,
      ShortcutAction.FontDecrease,
      ShortcutAction.ScrollPageUp,
      ShortcutAction.ScrollPageDown,
      ShortcutAction.Paste
    )
    oneShot.foreach { action =>
      assertEquals(MainLoopHelpers.shouldTriggerShortcut(action, isRepeat = false), true, s"$action initial")
      assertEquals(MainLoopHelpers.shouldTriggerShortcut(action, isRepeat = true), false, s"$action repeat")
    }
    repeatable.foreach { action =>
      assertEquals(MainLoopHelpers.shouldTriggerShortcut(action, isRepeat = false), true, s"$action initial")
      assertEquals(MainLoopHelpers.shouldTriggerShortcut(action, isRepeat = true), true, s"$action repeat")
    }

  test("shellCellToLogical accounts for scrollback history and viewportOffset"):
    val sb = new ScreenBuffer(10, 3, scrollbackLimit = 10)
    sb.scrollUp(0, 2, 2)
    assertEquals(sb.historySize, 2)
    assertEquals(MainLoopHelpers.shellCellToLogical(sb, 4, 0), GridPoint(2, 4))
    sb.setViewportOffset(2)
    assertEquals(MainLoopHelpers.shellCellToLogical(sb, 4, 0), GridPoint(0, 4))
    assertEquals(MainLoopHelpers.shellCellToLogical(sb, 4, 2), GridPoint(2, 4))

  test("shouldEncodeKey avoids double-emitting printable text while encoding special/ctrl/alt keys"):
    // Plain printable keys & shifted letters arrive via TERMA_EVENT_TEXT.
    assertEquals(MainLoopHelpers.shouldEncodeKey('a'.toInt, KeyMod.None, appKeypad = false), false)
    assertEquals(MainLoopHelpers.shouldEncodeKey('a'.toInt, KeyMod.Shift, appKeypad = false), false)
    assertEquals(MainLoopHelpers.shouldEncodeKey(SdlKey.Space, KeyMod.None, appKeypad = false), false)
    assertEquals(MainLoopHelpers.shouldEncodeKey(SdlKey.A, KeyMod.Lgui, appKeypad = false), false)
    assertEquals(MainLoopHelpers.shouldEncodeKey(SdlKey.Lshift, KeyMod.Shift, appKeypad = false), false)
    // Ctrl/Alt modified keys go to KeyEncoder, unless Super/Gui is also held (compositor chords).
    assertEquals(MainLoopHelpers.shouldEncodeKey(SdlKey.C, KeyMod.Lctrl, appKeypad = false), true)
    assertEquals(MainLoopHelpers.shouldEncodeKey(SdlKey.X, KeyMod.Lalt, appKeypad = false), true)
    assertEquals(MainLoopHelpers.shouldEncodeKey(SdlKey.C, KeyMod.Lgui | KeyMod.Lctrl, appKeypad = false), false)
    assertEquals(MainLoopHelpers.shouldEncodeKey(SdlKey.Left, KeyMod.Lgui | KeyMod.Lalt, appKeypad = false), false)
    // Special keys always encode.
    assertEquals(MainLoopHelpers.shouldEncodeKey(SdlKey.Up, KeyMod.None, appKeypad = false), true)
    assertEquals(MainLoopHelpers.shouldEncodeKey(SdlKey.F5, KeyMod.None, appKeypad = false), true)
    assertEquals(MainLoopHelpers.shouldEncodeKey(SdlKey.Return, KeyMod.None, appKeypad = false), true)
    assertEquals(MainLoopHelpers.shouldEncodeKey(SdlKey.Backspace, KeyMod.None, appKeypad = false), true)
    assertEquals(MainLoopHelpers.shouldEncodeKey(SdlKey.Tab, KeyMod.Shift, appKeypad = false), true)
    assertEquals(MainLoopHelpers.shouldEncodeKey(SdlKey.Escape, KeyMod.None, appKeypad = false), true)
    assertEquals(MainLoopHelpers.shouldEncodeKey(SdlKey.KpEnter, KeyMod.None, appKeypad = false), true)
    // Keypad digits/operators avoid doubling when text input handles them, encode in app keypad mode.
    assertEquals(MainLoopHelpers.shouldEncodeKey(SdlKey.Kp5, KeyMod.Num, appKeypad = false), false)
    assertEquals(MainLoopHelpers.shouldEncodeKey(SdlKey.Kp5, KeyMod.Num, appKeypad = true), false)
    assertEquals(MainLoopHelpers.shouldEncodeKey(SdlKey.Kp5, KeyMod.None, appKeypad = true), true)
    assertEquals(MainLoopHelpers.shouldEncodeKey(SdlKey.KpPlus, KeyMod.None, appKeypad = false), false)
    assertEquals(MainLoopHelpers.shouldEncodeKey(SdlKey.KpPlus, KeyMod.None, appKeypad = true), true)

  test("expandHome, clampFontSize, and mouse button mapping helpers"):
    assertEquals(MainLoopHelpers.expandHome("~/pic/logo.png", "/home/alice"), "/home/alice/pic/logo.png")
    assertEquals(MainLoopHelpers.expandHome("~", "/home/alice"), "/home/alice")
    assertEquals(MainLoopHelpers.expandHome("/abs/logo.png", "/home/alice"), "/abs/logo.png")
    assertEquals(MainLoopHelpers.clampFontSize(2.0f), 6.0f)
    assertEquals(MainLoopHelpers.clampFontSize(100.0f), 72.0f)
    assertEquals(MainLoopHelpers.clampFontSize(13.0f), 13.0f)
    assertEquals(MainLoopHelpers.sdlMouseButtonToXterm(1), Some(0))
    assertEquals(MainLoopHelpers.sdlMouseButtonToXterm(2), Some(1))
    assertEquals(MainLoopHelpers.sdlMouseButtonToXterm(3), Some(2))
    assertEquals(MainLoopHelpers.sdlMouseButtonToXterm(4), None)
    assertEquals(MainLoopHelpers.sdlButtonMaskToXterm(0), 3)
    assertEquals(MainLoopHelpers.sdlButtonMaskToXterm(1), 0)
    assertEquals(MainLoopHelpers.sdlButtonMaskToXterm(2), 1)
    assertEquals(MainLoopHelpers.sdlButtonMaskToXterm(4), 2)

  test("parseCliArgs supports --dir, --app-id, --title, and -e / -- command execution"):
    val omarchyTui = MainLoopHelpers.parseCliArgs(
      Array("--dir=/tmp/work", "--app-id=org.omarchy.btop", "--title=btop", "-e", "sh", "-c", "exec btop")
    )
    assertEquals(omarchyTui.dir, Some("/tmp/work"))
    assertEquals(omarchyTui.appId, Some("org.omarchy.btop"))
    assertEquals(omarchyTui.title, Some("btop"))
    assertEquals(omarchyTui.command, IndexedSeq("sh", "-c", "exec btop"))

    val spaced = MainLoopHelpers.parseCliArgs(
      Array("--dir", "/var/log", "--class", "TUI.float", "--", "lazygit", "-p", "/repo")
    )
    assertEquals(spaced.dir, Some("/var/log"))
    assertEquals(spaced.appId, Some("TUI.float"))
    assertEquals(spaced.command, IndexedSeq("lazygit", "-p", "/repo"))

    val empty = MainLoopHelpers.parseCliArgs(Array.empty)
    assertEquals(empty, MainLoopHelpers.CliOptions())
