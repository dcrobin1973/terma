package terma.vt

import java.nio.charset.StandardCharsets
import java.util.Base64
import scala.collection.mutable.ArrayBuffer
import scala.scalanative.unsigned.*
import terma.ffi.TermaAbi
import terma.grid.{GridPoint, SelectionSpan, TermColor}

class TerminalEmulatorSpec extends munit.FunSuite:

  private final class RecordingCallbacks extends TerminalCallbacks:
    val altEvents = ArrayBuffer.empty[Boolean]
    val titles = ArrayBuffer.empty[String]
    val clipboardWrites = ArrayBuffer.empty[String]
    val ptyReplies = ArrayBuffer.empty[String]
    var bells = 0

    override def onAltScreenChanged(active: Boolean): Unit =
      altEvents += active

    override def onTitleChanged(title: String): Unit =
      titles += title

    override def onClipboardWrite(text: String): Unit =
      clipboardWrites += text

    override def onBell(): Unit =
      bells += 1

    override def onPtyReply(bytes: Array[Byte]): Unit =
      ptyReplies += new String(bytes, StandardCharsets.UTF_8)

  private def feedStr(emu: VtEngine, s: String): Unit =
    val bytes = s.getBytes(StandardCharsets.UTF_8)
    emu.feed(bytes, bytes.length)

  private def rowText(emu: VtEngine, row: Int): String =
    val gr = emu.screen.activeRow(row)
    val sb = new java.lang.StringBuilder()
    var c = 0
    while c < emu.screen.cols do
      val cp = gr.codepoints(c)
      if cp == 0 then
        if (gr.flags(c) & TermaAbi.FlagWideTail.toInt) == 0 then sb.append(' ')
      else sb.appendCodePoint(cp)
      c += 1
    sb.toString.replaceAll("\\s+$", "")

  test("1. cursor motion, DECSC/DECRC, deferred pending-wrap, and wide char wrap at cols - 1"):
    val emu = new TerminalEmulator(initialCols = 6, initialRows = 4)

    // Write exactly 6 chars: cursor remains at row 0, col 5 (pending-wrap deferred).
    feedStr(emu, "ABCDEF")
    assertEquals(emu.cursorRow, 0)
    assertEquals(emu.cursorCol, 5)
    assertEquals(rowText(emu, 0), "ABCDEF")
    assertEquals(rowText(emu, 1), "")
    assertEquals(emu.screen.isRowWrapped(0), false)

    // Next printable char triggers the deferred wrap.
    feedStr(emu, "G")
    assertEquals(emu.cursorRow, 1)
    assertEquals(emu.cursorCol, 1)
    assertEquals(emu.screen.isRowWrapped(0), true)
    assertEquals(rowText(emu, 1), "G")

    // DECSC / cursor motion / DECRC restores row, col, and SGR attributes.
    feedStr(emu, "\u001b[32m\u001b7\u001b[4;6H\u001b[31mX\u001b8Y")
    assertEquals(rowText(emu, 3), "     X")
    assertEquals(rowText(emu, 1), "GY")
    assertEquals(emu.screen.activeRow(1).fg(1), TermColor.ansi(2))

    // Wide char at cols - 1 wraps atomically (Review Focus #5).
    val wideEmu = new TerminalEmulator(initialCols = 5, initialRows = 3)
    feedStr(wideEmu, "1234中Z")
    assertEquals(rowText(wideEmu, 0), "1234")
    assertEquals(wideEmu.screen.activeRow(0).codepoints(4), 0)
    assertEquals(wideEmu.screen.activeRow(0).flags(4) & TermaAbi.FlagWideTail.toInt, 0)
    assertEquals(wideEmu.screen.isRowWrapped(0), true)
    assertEquals(wideEmu.screen.activeRow(1).codepoints(0), '中'.toInt)
    assertNotEquals(wideEmu.screen.activeRow(1).flags(0) & TermaAbi.FlagWideLead.toInt, 0)
    assertNotEquals(wideEmu.screen.activeRow(1).flags(1) & TermaAbi.FlagWideTail.toInt, 0)
    assertEquals(wideEmu.screen.activeRow(1).codepoints(2), 'Z'.toInt)
    assertEquals(wideEmu.cursorRow, 1)
    assertEquals(wideEmu.cursorCol, 3)

  test("2. DECSTBM scroll region preserves header and status lines"):
    val emu = new TerminalEmulator(initialCols = 20, initialRows = 6)
    feedStr(emu, "\u001b[1;1HHEADER")
    feedStr(emu, "\u001b[6;1HSTATUS")
    feedStr(emu, "\u001b[2;5r") // 1-indexed lines 2..5 (0-indexed rows 1..4)
    feedStr(emu, "\u001b[2;1Hline1\r\nline2\r\nline3\r\nline4\r\nline5\r\nline6")

    assertEquals(rowText(emu, 0), "HEADER")
    assertEquals(rowText(emu, 1), "line3")
    assertEquals(rowText(emu, 2), "line4")
    assertEquals(rowText(emu, 3), "line5")
    assertEquals(rowText(emu, 4), "line6")
    assertEquals(rowText(emu, 5), "STATUS")

    // Wide char at cols - 1 on bottom row of DECSTBM scrolls only the region.
    val regionEmu = new TerminalEmulator(initialCols = 5, initialRows = 4)
    feedStr(regionEmu, "\u001b[1;1HHDR")
    feedStr(regionEmu, "\u001b[4;1HFTR")
    feedStr(regionEmu, "\u001b[2;3r")
    feedStr(regionEmu, "\u001b[2;1HrowA\r\nrowB中")
    assertEquals(rowText(regionEmu, 0), "HDR")
    assertEquals(rowText(regionEmu, 1), "rowB")
    assertEquals(rowText(regionEmu, 2), "中")
    assertEquals(rowText(regionEmu, 3), "FTR")

  test("3. SGR 16/256/24-bit truecolor (semicolon & colon) and style flags"):
    val emu = new TerminalEmulator(initialCols = 30, initialRows = 3)
    feedStr(
      emu,
      "\u001b[1;3;4;7;9;31;44mA" +
        "\u001b[0;38;5;208;48;5;236mB" +
        "\u001b[0;38;2;10;20;30;48;2;40;50;60mC" +
        "\u001b[0;38:2::120:200:255;48:2::15:25:35;4:3mD" +
        "\u001b[4:0;22;23;27;29;39;49mE" +
        "\u001b[91;102mF"
    )
    val row = emu.screen.activeRow(0)

    val expectedAFlags =
      TermaAbi.FlagBold.toInt |
        TermaAbi.FlagItalic.toInt |
        TermaAbi.FlagUnderline.toInt |
        TermaAbi.FlagInverse.toInt |
        TermaAbi.FlagStrike.toInt
    assertEquals(row.codepoints(0), 'A'.toInt)
    assertEquals(row.fg(0), TermColor.ansi(1))
    assertEquals(row.bg(0), TermColor.ansi(4))
    assertEquals(row.flags(0), expectedAFlags)

    assertEquals(row.codepoints(1), 'B'.toInt)
    assertEquals(row.fg(1), TermColor.indexed(208))
    assertEquals(row.bg(1), TermColor.indexed(236))
    assertEquals(row.flags(1), 0)

    assertEquals(row.codepoints(2), 'C'.toInt)
    assertEquals(row.fg(2), TermColor.rgb(10, 20, 30))
    assertEquals(row.bg(2), TermColor.rgb(40, 50, 60))

    assertEquals(row.codepoints(3), 'D'.toInt)
    assertEquals(row.fg(3), TermColor.rgb(120, 200, 255))
    assertEquals(row.bg(3), TermColor.rgb(15, 25, 35))
    assertEquals(row.flags(3), TermaAbi.FlagUnderline.toInt)

    assertEquals(row.codepoints(4), 'E'.toInt)
    assertEquals(row.fg(4), TermColor.Default)
    assertEquals(row.bg(4), TermColor.Default)
    assertEquals(row.flags(4), 0)

    assertEquals(row.codepoints(5), 'F'.toInt)
    assertEquals(row.fg(5), TermColor.ansi(9))
    assertEquals(row.bg(5), TermColor.ansi(10))

  test("4. alt-screen ?1049h/?1049l preserves primary screen & cursor and resets viewportOffset"):
    val cb = new RecordingCallbacks()
    val emu = new TerminalEmulator(initialCols = 20, initialRows = 4, scrollbackLimit = 100, callbacks = cb)

    feedStr(emu, "line0\r\nline1\r\nline2\r\nline3\r\nline4\r\nprimary-prompt")
    assert(emu.screen.historySize > 0)
    emu.screen.setViewportOffset(2)
    assertEquals(emu.screen.viewportOffset, 2)
    val savedRow = emu.cursorRow
    val savedCol = emu.cursorCol

    feedStr(emu, "\u001b[?1049h")
    assertEquals(emu.isAltScreen, true)
    assertEquals(emu.screen.viewportOffset, 0)
    assertEquals(cb.altEvents.toList, List(true))
    assertEquals(emu.cursorRow, 0)
    assertEquals(emu.cursorCol, 0)

    feedStr(emu, "\u001b[2;3HALT-TUI")
    assertEquals(rowText(emu, 1), "  ALT-TUI")

    feedStr(emu, "\u001b[?1049l")
    assertEquals(emu.isAltScreen, false)
    assertEquals(emu.screen.viewportOffset, 0)
    assertEquals(cb.altEvents.toList, List(true, false))
    assertEquals(emu.cursorRow, savedRow)
    assertEquals(emu.cursorCol, savedCol)
    assertEquals(rowText(emu, savedRow), "primary-prompt")

  test("5. OSC 0/2 title, OSC 52 write (base64), and OSC 52 query ignored"):
    val cb = new RecordingCallbacks()
    val emu = new TerminalEmulator(initialCols = 20, initialRows = 4, callbacks = cb)
    val encoded = Base64.getEncoder.encodeToString("hello 日本語".getBytes(StandardCharsets.UTF_8))

    feedStr(emu, "\u001b]0;first-title\u0007")
    feedStr(emu, "\u001b]2;second-title\u001b\\")
    feedStr(emu, s"\u001b]52;c;$encoded\u0007")
    feedStr(emu, "\u001b]52;c;?\u0007")
    feedStr(emu, "\u001b]52;c;!!!not-base64!!!\u0007")
    feedStr(emu, "\u0007")

    assertEquals(cb.titles.toList, List("first-title", "second-title"))
    assertEquals(cb.clipboardWrites.toList, List("hello 日本語"))
    assertEquals(cb.ptyReplies.toList, Nil)
    assertEquals(cb.bells, 1)

  test("6. stuck ?2026h auto-expires after 100 ms using injectable clock"):
    var now = 1000L
    val emu = new TerminalEmulator(initialCols = 20, initialRows = 4, clockMs = () => now)

    assertEquals(emu.isSyncOutputActive(now), false)
    assertEquals(emu.remainingSyncMs(now), 0)

    feedStr(emu, "\u001b[?2026h")
    assertEquals(emu.isSyncOutputActive(now + 50L), true)
    assertEquals(emu.remainingSyncMs(now + 50L), 50)
    assertEquals(emu.isSyncOutputActive(now + 101L), false)
    assertEquals(emu.remainingSyncMs(now + 101L), 0)

    // Re-entering and explicitly clearing with ?2026l clears immediately.
    now = 2000L
    feedStr(emu, "\u001b[?2026h")
    assertEquals(emu.isSyncOutputActive(2010L), true)
    feedStr(emu, "\u001b[?2026l")
    assertEquals(emu.isSyncOutputActive(2010L), false)
    assertEquals(emu.remainingSyncMs(2010L), 0)

  test("7. variation selector after icon keeps following ASCII at column 1 (no drift)"):
    val emu = new TerminalEmulator(initialCols = 10, initialRows = 2)
    feedStr(emu, "⚙\uFE0Fabc")
    assertEquals(emu.screen.activeRow(0).codepoints(0), 0x2699)
    assertEquals(emu.screen.activeRow(0).codepoints(1), 'a'.toInt)
    assertEquals(emu.screen.activeRow(0).codepoints(2), 'b'.toInt)
    assertEquals(emu.screen.activeRow(0).codepoints(3), 'c'.toInt)
    assertEquals(emu.cursorCol, 4)

  test("8. DSR, DA1, private modes, DECSCUSR, and resizeWithSelection"):
    val cb = new RecordingCallbacks()
    val emu = new TerminalEmulator(initialCols = 10, initialRows = 4, callbacks = cb)

    feedStr(emu, "\u001b[2;5H\u001b[6n\u001b[c")
    assertEquals(cb.ptyReplies.toList, List("\u001b[2;5R", "\u001b[?62;22c"))

    feedStr(emu, "\u001b[?1h\u001b[?2004h\u001b[?1004h\u001b[?1002h\u001b[?1006h\u001b[?25l\u001b[6 q\u001b=")
    assertEquals(emu.modes.appCursorKeys, true)
    assertEquals(emu.modes.appKeypad, true)
    assertEquals(emu.modes.bracketedPaste, true)
    assertEquals(emu.modes.focusReporting, true)
    assertEquals(emu.modes.mouseMode, MouseMode.ButtonEvent)
    assertEquals(emu.modes.mouseSgr, true)
    assertEquals(emu.modes.cursorVisible, false)
    assertEquals(emu.modes.cursorStyle, CursorStyle.Bar)

    feedStr(emu, "\u001b[1;1H0123456789")
    val sel = Some(SelectionSpan(GridPoint(0, 2), GridPoint(0, 7)))
    val remapped = emu.resizeWithSelection(5, 4, sel)
    assertEquals(remapped, Some(SelectionSpan(GridPoint(0, 2), GridPoint(1, 2))))
    assertEquals(rowText(emu, 0), "01234")
    assertEquals(rowText(emu, 1), "56789")

  test("9. huge saturating CSI numeric parameters clamp without 32-bit integer overflow"):
    val emu = new TerminalEmulator(initialCols = 10, initialRows = 6)

    // CUF (CSI C) and CUD (CSI B) from non-zero cursor positions.
    feedStr(emu, "\u001b[2;3H\u001b[9999999999C")
    assertEquals(emu.cursorRow, 1)
    assertEquals(emu.cursorCol, 9)
    feedStr(emu, "\u001b[9999999999B")
    assertEquals(emu.cursorRow, 5)
    assertEquals(emu.cursorCol, 9)

    // ECH (CSI X) from non-zero column erases through end of line without crashing.
    feedStr(emu, "\u001b[1;1H0123456789\u001b[1;4H\u001b[9999999999X")
    assertEquals(rowText(emu, 0), "012")
    assertEquals(emu.cursorRow, 0)
    assertEquals(emu.cursorCol, 3)

    // Origin-mode CUP (CSI H) and VPA (CSI d) with scrollTop >= 2 clamp to scrollBottom.
    feedStr(emu, "\u001b[3;5r\u001b[?6h\u001b[9999999999H")
    assertEquals(emu.cursorRow, 4)
    assertEquals(emu.cursorCol, 0)
    feedStr(emu, "\u001b[1;1H\u001b[9999999999d")
    assertEquals(emu.cursorRow, 4)
    assertEquals(emu.cursorCol, 0)

    // Ensure subsequent printable output writes cleanly at the clamped cell.
    feedStr(emu, "Z")
    assertEquals(emu.screen.activeRow(4).codepoints(0), 'Z'.toInt)

  test("10. resizing while on alternate screen remaps savedPrimary cursor on ?1049l and cursor on ?1047l"):
    val emu = new TerminalEmulator(initialCols = 10, initialRows = 4, scrollbackLimit = 100)
    // Write 16 chars across wrapped rows: row 0 = "0123456789" (wrapped), row 1 = "ABCDEF", cursor = (1, 6).
    feedStr(emu, "0123456789ABCDEF")
    assertEquals(emu.cursorRow, 1)
    assertEquals(emu.cursorCol, 6)
    assertEquals(emu.screen.isRowWrapped(0), true)

    // Enter ?1049h, move alt cursor elsewhere, resize horizontally 10 -> 5 cols (6 rows), then exit ?1049l.
    feedStr(emu, "\u001b[?1049h\u001b[1;1HALT")
    assertEquals(emu.isAltScreen, true)
    emu.resize(5, 6)
    feedStr(emu, "\u001b[?1049l")
    assertEquals(emu.isAltScreen, false)
    assertEquals(rowText(emu, 0), "01234")
    assertEquals(rowText(emu, 1), "56789")
    assertEquals(rowText(emu, 2), "ABCDE")
    assertEquals(rowText(emu, 3), "F")
    assertEquals(emu.cursorRow, 3)
    assertEquals(emu.cursorCol, 1)

    // Also verify ?1047h/l remaps the active cursor when exiting after horizontal resize.
    // On alt screen (5 cols wide), curCol=6 clamps to 4 before ?1047l, mapping primary (1, 4) -> (2, 4).
    val emu1047 = new TerminalEmulator(initialCols = 10, initialRows = 4, scrollbackLimit = 100)
    feedStr(emu1047, "0123456789ABCDEF")
    feedStr(emu1047, "\u001b[?1047h")
    emu1047.resize(5, 6)
    feedStr(emu1047, "\u001b[?1047l")
    assertEquals(emu1047.isAltScreen, false)
    assertEquals(emu1047.cursorRow, 2)
    assertEquals(emu1047.cursorCol, 4)
