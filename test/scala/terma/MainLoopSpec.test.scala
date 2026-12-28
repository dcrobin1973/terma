package terma

import terma.grid.{GridPoint, ScreenBuffer}
import terma.input.{KeyMod, SdlKey}

class MainLoopSpec extends munit.FunSuite:

  test("computeWaitTimeoutMs bounds wait by both ?2026h deadline and telemetry tick"):
    assertEquals(MainLoopHelpers.computeWaitTimeoutMs(0, 1000L), 1000)
    assertEquals(MainLoopHelpers.computeWaitTimeoutMs(0, 0L), 0)
    assertEquals(MainLoopHelpers.computeWaitTimeoutMs(0, -50L), 0)
    assertEquals(MainLoopHelpers.computeWaitTimeoutMs(45, 950L), 45)
    assertEquals(MainLoopHelpers.computeWaitTimeoutMs(80, 20L), 20)
    assertEquals(MainLoopHelpers.computeWaitTimeoutMs(0, Long.MaxValue), Int.MaxValue)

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
    // Ctrl/Alt modified keys go to KeyEncoder.
    assertEquals(MainLoopHelpers.shouldEncodeKey(SdlKey.C, KeyMod.Lctrl, appKeypad = false), true)
    assertEquals(MainLoopHelpers.shouldEncodeKey(SdlKey.X, KeyMod.Lalt, appKeypad = false), true)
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
