package terma.vt

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}
import scala.collection.mutable.ArrayBuffer
import scala.scalanative.unsigned.*
import terma.ffi.TermaAbi
import terma.grid.TermColor

class GoldenTuiSpec extends munit.FunSuite:

  private final class RecordingCallbacks extends TerminalCallbacks:
    val altEvents = ArrayBuffer.empty[Boolean]
    val titles = ArrayBuffer.empty[String]
    val ptyReplies = ArrayBuffer.empty[String]

    override def onAltScreenChanged(active: Boolean): Unit =
      altEvents += active

    override def onTitleChanged(title: String): Unit =
      titles += title

    override def onPtyReply(bytes: Array[Byte]): Unit =
      ptyReplies += new String(bytes, StandardCharsets.UTF_8)

  private def loadFixture(name: String): Array[Byte] =
    Files.readAllBytes(Paths.get("test/fixtures/tui", name))

  private def indexOfSeq(haystack: Array[Byte], needle: Array[Byte]): Int =
    var i = 0
    val max = haystack.length - needle.length
    while i <= max do
      var j = 0
      while j < needle.length && haystack(i + j) == needle(j) do j += 1
      if j == needle.length then return i
      i += 1
    -1

  private def splitAtExitAlt(bytes: Array[Byte]): (Array[Byte], Array[Byte]) =
    val marker = "\u001b[?1049l".getBytes(StandardCharsets.UTF_8)
    val idx = indexOfSeq(bytes, marker)
    assert(idx >= 0, "fixture missing ?1049l trailer")
    (bytes.slice(0, idx), bytes.slice(idx, bytes.length))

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

  private def feedStr(emu: VtEngine, s: String): Unit =
    val b = s.getBytes(StandardCharsets.UTF_8)
    emu.feed(b, b.length)

  test("nvim_altscreen.bin replays alt-screen, DSR, ?2026h/l, truecolor, inverse status, and exits cleanly"):
    val now = 5000L
    val cb = new RecordingCallbacks()
    val emu = new TerminalEmulator(initialCols = 40, initialRows = 10, callbacks = cb, clockMs = () => now)
    feedStr(emu, "user@host:~/terma$ nvim main.scala")
    val savedRow = emu.cursorRow
    val savedCol = emu.cursorCol

    val (live, exit) = splitAtExitAlt(loadFixture("nvim_altscreen.bin"))
    emu.feed(live, live.length)

    assertEquals(emu.isAltScreen, true)
    assertEquals(emu.isSyncOutputActive(now), false)
    assertEquals(cb.titles.toList, List("nvim - main.scala"))
    assertEquals(cb.ptyReplies.toList, List("\u001b[1;1R"))
    assertEquals(rowText(emu, 0), " 1 object Main:")
    assertEquals(rowText(emu, 1), " 2   def run() = ()")
    assertEquals(rowText(emu, 2), "~")
    assertEquals(rowText(emu, 8), " NORMAL  main.scala              utf-8")
    assertEquals(rowText(emu, 9), ":w")
    assertEquals(emu.screen.activeRow(0).fg(1), TermColor.rgb(108, 112, 134))
    assertEquals(emu.screen.activeRow(0).fg(3), TermColor.rgb(203, 166, 247))
    assertNotEquals(emu.screen.activeRow(8).flags(1) & TermaAbi.FlagInverse.toInt, 0)
    assertEquals(emu.modes.cursorStyle, CursorStyle.Block)
    assertEquals(emu.cursorRow, 0)
    assertEquals(emu.cursorCol, 3)

    emu.feed(exit, exit.length)
    assertEquals(emu.isAltScreen, false)
    assertEquals(cb.altEvents.toList, List(true, false))
    assertEquals(emu.cursorRow, savedRow)
    assertEquals(emu.cursorCol, savedCol)
    assertEquals(rowText(emu, 0), "user@host:~/terma$ nvim main.scala")

  test("btop_decstbm.bin scrolls interior rows inside DECSTBM without touching box-drawing header or footer"):
    val now = 6000L
    val cb = new RecordingCallbacks()
    val emu = new TerminalEmulator(initialCols = 40, initialRows = 10, callbacks = cb, clockMs = () => now)
    feedStr(emu, "shell> btop")

    val (live, exit) = splitAtExitAlt(loadFixture("btop_decstbm.bin"))
    emu.feed(live, live.length)

    assertEquals(emu.isAltScreen, true)
    assertEquals(emu.isSyncOutputActive(now), false)
    assertEquals(rowText(emu, 0), "┌─CPU──────────────────────────────────┐")
    assertEquals(rowText(emu, 1), "proc-03 cpu=13%")
    assertEquals(rowText(emu, 8), "proc-10 cpu=20%")
    assertEquals(rowText(emu, 9), "└─q:quit───────────────────────────────┘")
    assertEquals(emu.screen.activeRow(0).fg(0), TermColor.rgb(166, 227, 161))
    assertEquals(emu.screen.activeRow(9).fg(0), TermColor.indexed(214))

    emu.feed(exit, exit.length)
    assertEquals(emu.isAltScreen, false)
    assertEquals(cb.altEvents.toList, List(true, false))
    assertEquals(rowText(emu, 0), "shell> btop")

  test("lazygit_truecolor.bin renders colon-syntax 24-bit SGR, styles, borders, wide CJK, and exits cleanly"):
    val now = 7000L
    val cb = new RecordingCallbacks()
    val emu = new TerminalEmulator(initialCols = 40, initialRows = 10, callbacks = cb, clockMs = () => now)
    feedStr(emu, "shell> lazygit")

    val (live, exit) = splitAtExitAlt(loadFixture("lazygit_truecolor.bin"))
    emu.feed(live, live.length)

    assertEquals(emu.isAltScreen, true)
    assertEquals(emu.isSyncOutputActive(now), false)
    assertEquals(cb.titles.toList, List("lazygit"))
    assertEquals(rowText(emu, 0), "╭─Files────────────────────────────────╮")
    assertEquals(rowText(emu, 1), "│ M main.scala                         │")
    assertEquals(rowText(emu, 2), "│ ? notes.md                           │")
    assertEquals(rowText(emu, 3), "│ D old.txt                            │")
    assertEquals(rowText(emu, 4), "│ 日本語.txt                           │")
    assertEquals(rowText(emu, 5), "╰──────────────────────────────────────╯")

    assertEquals(emu.screen.activeRow(0).fg(0), TermColor.rgb(137, 180, 250))
    assertEquals(emu.screen.activeRow(0).bg(0), TermColor.rgb(30, 30, 46))
    assertEquals(emu.screen.activeRow(1).fg(2), TermColor.rgb(166, 227, 161))
    assertNotEquals(emu.screen.activeRow(1).flags(2) & TermaAbi.FlagBold.toInt, 0)
    assertEquals(emu.screen.activeRow(2).fg(2), TermColor.rgb(249, 226, 175))
    assertNotEquals(
      emu.screen.activeRow(2).flags(2) & (TermaAbi.FlagItalic.toInt | TermaAbi.FlagUnderline.toInt),
      0
    )
    assertEquals(
      emu.screen.activeRow(2).flags(2),
      TermaAbi.FlagItalic.toInt | TermaAbi.FlagUnderline.toInt
    )
    assertEquals(emu.screen.activeRow(3).fg(2), TermColor.rgb(243, 139, 168))
    assertNotEquals(emu.screen.activeRow(3).flags(2) & TermaAbi.FlagStrike.toInt, 0)
    assertEquals(emu.screen.activeRow(4).codepoints(2), '日'.toInt)
    assertNotEquals(emu.screen.activeRow(4).flags(2) & TermaAbi.FlagWideLead.toInt, 0)
    assertNotEquals(emu.screen.activeRow(4).flags(3) & TermaAbi.FlagWideTail.toInt, 0)

    emu.feed(exit, exit.length)
    assertEquals(emu.isAltScreen, false)
    assertEquals(cb.altEvents.toList, List(true, false))
    assertEquals(rowText(emu, 0), "shell> lazygit")
