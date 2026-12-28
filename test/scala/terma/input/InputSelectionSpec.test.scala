package terma.input

import java.nio.charset.StandardCharsets
import terma.config.Config
import terma.grid.{GridPoint, ScreenBuffer, SelectionSpan, TermColor}
import terma.vt.{CharWidth, TerminalModes}

class InputSelectionSpec extends munit.FunSuite:

  private def ascii(s: String): Array[Byte] =
    s.getBytes(StandardCharsets.US_ASCII)

  private def toHex(bytes: Array[Byte]): String =
    bytes.map(b => f"${b & 0xff}%02x").mkString(" ")

  private def assertBytes(actual: Array[Byte], expected: Array[Byte], clue: String = ""): Unit =
    assertEquals(
      toHex(actual),
      toHex(expected),
      if clue.nonEmpty then clue else s"actual='${new String(actual, StandardCharsets.ISO_8859_1)}'"
    )

  private def writeString(screen: ScreenBuffer, row: Int, text: String, startCol: Int = 0): Unit =
    var col = startCol
    var i = 0
    while i < text.length do
      val cp = text.codePointAt(i)
      screen.writeCell(row, col, cp, TermColor.Default, TermColor.Default, 0)
      col += CharWidth.width(cp)
      i += Character.charCount(cp)

  test("1. arrow keys, Home/End, and navigation keys in normal, DECCKM, and modified modes"):
    val normal = TerminalModes(appCursorKeys = false)
    val app = TerminalModes(appCursorKeys = true)

    assertBytes(KeyEncoder.encodeKey(SdlKey.Up, KeyMod.None, normal), ascii("\u001b[A"))
    assertBytes(KeyEncoder.encodeKey(SdlKey.Down, KeyMod.None, normal), ascii("\u001b[B"))
    assertBytes(KeyEncoder.encodeKey(SdlKey.Right, KeyMod.None, normal), ascii("\u001b[C"))
    assertBytes(KeyEncoder.encodeKey(SdlKey.Left, KeyMod.None, normal), ascii("\u001b[D"))
    assertBytes(KeyEncoder.encodeKey(SdlKey.Home, KeyMod.None, normal), ascii("\u001b[H"))
    assertBytes(KeyEncoder.encodeKey(SdlKey.End, KeyMod.None, normal), ascii("\u001b[F"))

    assertBytes(KeyEncoder.encodeKey(SdlKey.Up, KeyMod.None, app), ascii("\u001bOA"))
    assertBytes(KeyEncoder.encodeKey(SdlKey.Down, KeyMod.None, app), ascii("\u001bOB"))
    assertBytes(KeyEncoder.encodeKey(SdlKey.Right, KeyMod.None, app), ascii("\u001bOC"))
    assertBytes(KeyEncoder.encodeKey(SdlKey.Left, KeyMod.None, app), ascii("\u001bOD"))
    assertBytes(KeyEncoder.encodeKey(SdlKey.Home, KeyMod.None, app), ascii("\u001bOH"))
    assertBytes(KeyEncoder.encodeKey(SdlKey.End, KeyMod.None, app), ascii("\u001bOF"))

    assertBytes(KeyEncoder.encodeKey(SdlKey.Up, KeyMod.Lctrl, normal), ascii("\u001b[1;5A"))
    assertBytes(KeyEncoder.encodeKey(SdlKey.Up, KeyMod.Rctrl, app), ascii("\u001b[1;5A"))
    assertBytes(KeyEncoder.encodeKey(SdlKey.Right, KeyMod.Lshift, normal), ascii("\u001b[1;2C"))
    assertBytes(KeyEncoder.encodeKey(SdlKey.Left, KeyMod.Lalt, normal), ascii("\u001b[1;3D"))
    assertBytes(
      KeyEncoder.encodeKey(SdlKey.Down, KeyMod.Lctrl | KeyMod.Lshift | KeyMod.Lalt, app),
      ascii("\u001b[1;8B")
    )

    // NumLock/CapsLock must not affect xterm modifier parameters
    assertBytes(
      KeyEncoder.encodeKey(SdlKey.Up, KeyMod.Num | KeyMod.Caps, normal),
      ascii("\u001b[A")
    )

    assertBytes(KeyEncoder.encodeKey(SdlKey.Insert, KeyMod.None, normal), ascii("\u001b[2~"))
    assertBytes(KeyEncoder.encodeKey(SdlKey.Delete, KeyMod.None, normal), ascii("\u001b[3~"))
    assertBytes(KeyEncoder.encodeKey(SdlKey.PageUp, KeyMod.None, normal), ascii("\u001b[5~"))
    assertBytes(KeyEncoder.encodeKey(SdlKey.PageDown, KeyMod.None, normal), ascii("\u001b[6~"))
    assertBytes(KeyEncoder.encodeKey(SdlKey.Delete, KeyMod.Lctrl, normal), ascii("\u001b[3;5~"))
    assertBytes(KeyEncoder.encodeKey(SdlKey.PageUp, KeyMod.Lshift, normal), ascii("\u001b[5;2~"))

  test("2. Ctrl+A..Z, Alt+x, Backspace, Enter, Tab, Escape, F1-F12, and keypad"):
    val modes = TerminalModes()

    var i = 0
    while i < 26 do
      val key = SdlKey.A + i
      val expectedByte = (i + 1).toByte
      assertBytes(KeyEncoder.encodeKey(key, KeyMod.Lctrl, modes), Array(expectedByte), s"Ctrl+${('a' + i).toChar}")
      assertBytes(KeyEncoder.encodeKey(key, KeyMod.Rctrl, modes), Array(expectedByte), s"RCtrl+${('a' + i).toChar}")
      i += 1

    assertBytes(KeyEncoder.encodeKey(SdlKey.Space, KeyMod.Lctrl, modes), Array(0x00.toByte))
    assertBytes(KeyEncoder.encodeKey(SdlKey.LeftBracket, KeyMod.Lctrl, modes), Array(0x1b.toByte))
    assertBytes(KeyEncoder.encodeKey(SdlKey.Backslash, KeyMod.Lctrl, modes), Array(0x1c.toByte))
    assertBytes(KeyEncoder.encodeKey(SdlKey.RightBracket, KeyMod.Lctrl, modes), Array(0x1d.toByte))
    assertBytes(KeyEncoder.encodeKey(SdlKey.Caret, KeyMod.Lctrl, modes), Array(0x1e.toByte))
    assertBytes(KeyEncoder.encodeKey(SdlKey.Underscore, KeyMod.Lctrl, modes), Array(0x1f.toByte))
    assertBytes(KeyEncoder.encodeKey(SdlKey.A, KeyMod.Lctrl | KeyMod.Lalt, modes), Array(0x1b.toByte, 0x01.toByte))

    assertBytes(KeyEncoder.encodeKey(SdlKey.X, KeyMod.Lalt, modes), ascii("\u001bx"))
    assertBytes(KeyEncoder.encodeKey(SdlKey.X, KeyMod.Ralt | KeyMod.Lshift, modes), ascii("\u001bX"))
    assertBytes(KeyEncoder.encodeKey(SdlKey.Backspace, KeyMod.None, modes), Array(0x7f.toByte))
    assertBytes(KeyEncoder.encodeKey(SdlKey.Backspace, KeyMod.Lalt, modes), Array(0x1b.toByte, 0x7f.toByte))
    assertBytes(KeyEncoder.encodeKey(SdlKey.Backspace, KeyMod.Lctrl, modes), Array(0x08.toByte))
    assertBytes(KeyEncoder.encodeKey(SdlKey.Return, KeyMod.None, modes), Array('\r'.toByte))
    assertBytes(KeyEncoder.encodeKey(SdlKey.Return, KeyMod.Lalt, modes), ascii("\u001b\r"))
    assertBytes(KeyEncoder.encodeKey(SdlKey.Tab, KeyMod.None, modes), Array('\t'.toByte))
    assertBytes(KeyEncoder.encodeKey(SdlKey.Tab, KeyMod.Lshift, modes), ascii("\u001b[Z"))
    assertBytes(KeyEncoder.encodeKey(SdlKey.Escape, KeyMod.None, modes), Array(0x1b.toByte))

    val expectedFKeys = Seq(
      SdlKey.F1 -> "\u001bOP",
      SdlKey.F2 -> "\u001bOQ",
      SdlKey.F3 -> "\u001bOR",
      SdlKey.F4 -> "\u001bOS",
      SdlKey.F5 -> "\u001b[15~",
      SdlKey.F6 -> "\u001b[17~",
      SdlKey.F7 -> "\u001b[18~",
      SdlKey.F8 -> "\u001b[19~",
      SdlKey.F9 -> "\u001b[20~",
      SdlKey.F10 -> "\u001b[21~",
      SdlKey.F11 -> "\u001b[23~",
      SdlKey.F12 -> "\u001b[24~"
    )
    expectedFKeys.foreach { case (key, seq) =>
      assertBytes(KeyEncoder.encodeKey(key, KeyMod.None, modes), ascii(seq))
    }
    assertBytes(KeyEncoder.encodeKey(SdlKey.F1, KeyMod.Lshift, modes), ascii("\u001b[1;2P"))
    assertBytes(KeyEncoder.encodeKey(SdlKey.F5, KeyMod.Lctrl, modes), ascii("\u001b[15;5~"))
    assertBytes(KeyEncoder.encodeKey(SdlKey.F12, KeyMod.Lalt, modes), ascii("\u001b[24;3~"))

    val kpApp = TerminalModes(appKeypad = true)
    assertBytes(KeyEncoder.encodeKey(SdlKey.KpEnter, KeyMod.None, kpApp), ascii("\u001bOM"))
    assertBytes(KeyEncoder.encodeKey(SdlKey.KpEnter, KeyMod.Num, kpApp), Array('\r'.toByte))
    assertBytes(KeyEncoder.encodeKey(SdlKey.Kp0, KeyMod.None, kpApp), ascii("\u001bOp"))
    assertBytes(KeyEncoder.encodeKey(SdlKey.Kp9, KeyMod.None, kpApp), ascii("\u001bOy"))
    assertBytes(KeyEncoder.encodeKey(SdlKey.Kp5, KeyMod.Num, kpApp), ascii("5"))

    assertBytes(KeyEncoder.encodeKey(SdlKey.Lctrl, KeyMod.Lctrl, modes), Array.emptyByteArray)
    assertBytes(KeyEncoder.encodeKey(SdlKey.Rshift, KeyMod.Rshift, modes), Array.emptyByteArray)
    assertBytes(KeyEncoder.encodeKey(SdlKey.Unknown, KeyMod.None, modes), Array.emptyByteArray)

  test("3. SGR mouse press/release, modifiers, wheel, and bracketed paste"):
    assertBytes(
      KeyEncoder.encodeMouseSgr(button = 0, col1 = 12, row1 = 5, pressed = true, mods = KeyMod.None),
      ascii("\u001b[<0;12;5M")
    )
    assertBytes(
      KeyEncoder.encodeMouseSgr(button = 0, col1 = 12, row1 = 5, pressed = false, mods = KeyMod.None),
      ascii("\u001b[<0;12;5m")
    )
    assertBytes(
      KeyEncoder.encodeMouseSgr(
        button = 2,
        col1 = 0,
        row1 = -3,
        pressed = true,
        mods = KeyMod.Lshift | KeyMod.Lalt | KeyMod.Lctrl
      ),
      ascii("\u001b[<30;1;1M")
    )
    assertBytes(
      KeyEncoder.encodeMouseSgr(button = 64, col1 = 8, row1 = 4, pressed = true, mods = KeyMod.None),
      ascii("\u001b[<64;8;4M")
    )

    assertBytes(
      KeyEncoder.encodePaste("hello", bracketed = true),
      ascii("\u001b[200~hello\u001b[201~")
    )
    assertBytes(
      KeyEncoder.encodePaste("hello", bracketed = false),
      ascii("hello")
    )
    assertBytes(
      KeyEncoder.encodePaste("a\u001b[201~b\u001b[20\u001b[201~1~c", bracketed = true),
      ascii("\u001b[200~abc\u001b[201~")
    )
    assertEquals(
      new String(KeyEncoder.encodePaste("héllo 🌍", bracketed = true), StandardCharsets.UTF_8),
      "\u001b[200~héllo 🌍\u001b[201~"
    )

  test("4. selection extraction handles soft-wrap, hard newlines, scrollback, wide chars, and reversed drags"):
    val screen = new ScreenBuffer(initialCols = 6, initialRows = 5, scrollbackLimit = 10)
    // Soft-wrapped logical line spanning rows 0..1 ("abcdef" + "ghij")
    writeString(screen, 0, "abcdef")
    screen.setRowWrapped(0, true)
    writeString(screen, 1, "ghij")
    // Soft-wrapped line ending in a literal space ("hello " + "world")
    writeString(screen, 2, "hello ")
    screen.setRowWrapped(2, true)
    writeString(screen, 3, "world")
    // Blank line vs hard newline test
    val sel = new Selection()
    assertEquals(sel.currentSpan, None)
    assertEquals(sel.extractText(screen), "")

    sel.startDrag(GridPoint(0, 0))
    sel.updateDrag(GridPoint(1, 3))
    sel.endDrag()
    assertEquals(sel.currentSpan, Some(SelectionSpan(GridPoint(0, 0), GridPoint(1, 3))))
    assertEquals(sel.extractText(screen), "abcdefghij")

    // Reversed drag produces identical result
    sel.startDrag(GridPoint(1, 3))
    sel.endDrag(GridPoint(0, 0))
    assertEquals(sel.extractText(screen), "abcdefghij")

    // Soft-wrap ending with real space preserves the space
    sel.startDrag(GridPoint(2, 0))
    sel.updateDrag(GridPoint(3, 4))
    sel.endDrag()
    assertEquals(sel.extractText(screen), "hello world")

    // Hard newline inserts \n and trims trailing empty cells
    sel.startDrag(GridPoint(1, 0))
    sel.updateDrag(GridPoint(2, 4))
    sel.endDrag()
    assertEquals(sel.extractText(screen), "ghij\nhello")

    // Hard newline followed by empty row then text preserves blank line
    val screen2 = new ScreenBuffer(initialCols = 10, initialRows = 3, scrollbackLimit = 10)
    writeString(screen2, 0, "hist1   ")
    writeString(screen2, 1, "line1")
    writeString(screen2, 2, "")
    screen2.scrollUp(0, 2, 1)
    writeString(screen2, 2, "line3")
    // Logical rows: 0="hist1   " (in scrollback), 1="line1", 2="", 3="line3"
    sel.startDrag(GridPoint(0, 0))
    sel.updateDrag(GridPoint(3, 9))
    sel.endDrag()
    assertEquals(sel.extractText(screen2), "hist1\nline1\n\nline3")

    // Interior gap cells become spaces
    val screenGap = new ScreenBuffer(initialCols = 10, initialRows = 1, scrollbackLimit = 0)
    writeString(screenGap, 0, "foo", startCol = 0)
    writeString(screenGap, 0, "bar", startCol = 5)
    sel.startDrag(GridPoint(0, 0))
    sel.updateDrag(GridPoint(0, 9))
    sel.endDrag()
    assertEquals(sel.extractText(screenGap), "foo  bar")

    // Wide CJK glyph wrapped at right margin leaves a spacer at col cols-1; must not add space or \n
    val screenWide = new ScreenBuffer(initialCols = 5, initialRows = 2, scrollbackLimit = 0)
    writeString(screenWide, 0, "abcd")
    screenWide.writeCell(0, 4, '漢'.toInt, TermColor.Default, TermColor.Default, 0)
    sel.startDrag(GridPoint(0, 0))
    sel.updateDrag(GridPoint(1, 4))
    sel.endDrag()
    assertEquals(sel.extractText(screenWide), "abcd漢")

    // Out-of-bounds clamping and clear
    sel.setSpan(Some(SelectionSpan(GridPoint(-2, 0), GridPoint(99, 99))))
    assertEquals(sel.extractText(screenWide), "abcd漢")
    sel.setSpan(Some(SelectionSpan(GridPoint(5, 0), GridPoint(9, 4))))
    assertEquals(sel.extractText(screenWide), "")
    sel.clear()
    assertEquals(sel.currentSpan, None)

  test("5. shortcut parsing and matching for defaults, modifier normalization, and overrides"):
    assertEquals(ShortcutRouter.parse("Ctrl+Shift+D"), Some(ShortcutBinding(SdlKey.D, KeyMod.Ctrl | KeyMod.Shift)))
    assertEquals(ShortcutRouter.parse("  ctrl + shift + r "), Some(ShortcutBinding(SdlKey.R, KeyMod.Ctrl | KeyMod.Shift)))
    assertEquals(ShortcutRouter.parse("Ctrl+Equal"), Some(ShortcutBinding(SdlKey.Equals, KeyMod.Ctrl)))
    assertEquals(ShortcutRouter.parse("Ctrl+Minus"), Some(ShortcutBinding(SdlKey.Minus, KeyMod.Ctrl)))
    assertEquals(ShortcutRouter.parse("Shift+PageUp"), Some(ShortcutBinding(SdlKey.PageUp, KeyMod.Shift)))
    assertEquals(ShortcutRouter.parse("Ctrl+Shift"), None)
    assertEquals(ShortcutRouter.parse(""), None)
    assertEquals(ShortcutRouter.parse("Ctrl+NotAKey"), None)
    assertEquals(ShortcutRouter.parse("Ctrl+A+B"), None)

    assertEquals(
      ShortcutRouter.matchKey(SdlKey.D, KeyMod.Lctrl | KeyMod.Lshift),
      Some(ShortcutAction.ToggleDeck)
    )
    assertEquals(
      ShortcutRouter.matchKey(SdlKey.D, KeyMod.Rctrl | KeyMod.Rshift | KeyMod.Num | KeyMod.Caps),
      Some(ShortcutAction.ToggleDeck)
    )
    assertEquals(
      ShortcutRouter.matchKey(SdlKey.D, KeyMod.Lctrl | KeyMod.Lshift | KeyMod.Lalt),
      None
    )
    assertEquals(
      ShortcutRouter.matchKey(SdlKey.R, KeyMod.Lctrl | KeyMod.Lshift),
      Some(ShortcutAction.ReloadConfig)
    )
    assertEquals(
      ShortcutRouter.matchKey(SdlKey.Equals, KeyMod.Lctrl),
      Some(ShortcutAction.FontIncrease)
    )
    assertEquals(
      ShortcutRouter.matchKey(SdlKey.Equals, KeyMod.Lctrl | KeyMod.Lshift),
      Some(ShortcutAction.FontIncrease)
    )
    assertEquals(
      ShortcutRouter.matchKey(SdlKey.Plus, KeyMod.Lctrl),
      Some(ShortcutAction.FontIncrease)
    )
    assertEquals(
      ShortcutRouter.matchKey(SdlKey.Minus, KeyMod.Lctrl),
      Some(ShortcutAction.FontDecrease)
    )
    assertEquals(
      ShortcutRouter.matchKey(SdlKey.C, KeyMod.Lctrl | KeyMod.Lshift),
      Some(ShortcutAction.Copy)
    )
    assertEquals(
      ShortcutRouter.matchKey(SdlKey.V, KeyMod.Lctrl | KeyMod.Lshift),
      Some(ShortcutAction.Paste)
    )
    assertEquals(
      ShortcutRouter.matchKey(SdlKey.PageUp, KeyMod.Lshift),
      Some(ShortcutAction.ScrollPageUp)
    )
    assertEquals(
      ShortcutRouter.matchKey(SdlKey.PageDown, KeyMod.Lshift),
      Some(ShortcutAction.ScrollPageDown)
    )

    val custom = ShortcutRouter.fromConfig(Map(ShortcutAction.ToggleDeck -> "Ctrl+Alt+D"))
    assertEquals(custom.matchKey(SdlKey.D, KeyMod.Lctrl | KeyMod.Lshift), None)
    assertEquals(custom.matchKey(SdlKey.D, KeyMod.Lctrl | KeyMod.Lalt), Some(ShortcutAction.ToggleDeck))

    // Config.Default.keybinds keeps Ctrl+Equal, Ctrl+Shift+Equal (Ctrl++), and Ctrl+Plus aliases.
    val defaultCfgRouter = Config.Default.keybinds.toShortcutRouter
    assertEquals(
      defaultCfgRouter.matchKey(SdlKey.Equals, KeyMod.Lctrl),
      Some(ShortcutAction.FontIncrease)
    )
    assertEquals(
      defaultCfgRouter.matchKey(SdlKey.Equals, KeyMod.Lctrl | KeyMod.Lshift),
      Some(ShortcutAction.FontIncrease)
    )
    assertEquals(
      defaultCfgRouter.matchKey(SdlKey.Plus, KeyMod.Lctrl),
      Some(ShortcutAction.FontIncrease)
    )

    // Explicitly rebinding FontIncrease drops the default Ctrl+Equal aliases.
    val reboundZoom = ShortcutRouter.fromConfig(Map(ShortcutAction.FontIncrease -> "Ctrl+Alt+Equal"))
    assertEquals(reboundZoom.matchKey(SdlKey.Equals, KeyMod.Lctrl | KeyMod.Lshift), None)
    assertEquals(reboundZoom.matchKey(SdlKey.Plus, KeyMod.Lctrl), None)
    assertEquals(
      reboundZoom.matchKey(SdlKey.Equals, KeyMod.Lctrl | KeyMod.Lalt),
      Some(ShortcutAction.FontIncrease)
    )

    // Another action explicitly claiming Ctrl+Shift+Equal wins over the FontIncrease alias.
    val claimedAlias = ShortcutRouter.fromConfig(
      Map(
        ShortcutAction.FontIncrease -> "Ctrl+Equal",
        ShortcutAction.ToggleDeck -> "Ctrl+Shift+Equal"
      )
    )
    assertEquals(
      claimedAlias.matchKey(SdlKey.Equals, KeyMod.Lctrl),
      Some(ShortcutAction.FontIncrease)
    )
    assertEquals(
      claimedAlias.matchKey(SdlKey.Equals, KeyMod.Lctrl | KeyMod.Lshift),
      Some(ShortcutAction.ToggleDeck)
    )
