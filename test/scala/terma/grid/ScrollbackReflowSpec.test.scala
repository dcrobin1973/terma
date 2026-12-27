package terma.grid

import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*
import terma.ffi.{TermaAbi, TermaCell}

class ScrollbackReflowSpec extends munit.FunSuite:

  private def writeString(screen: ScreenBuffer, row: Int, text: String, fg: Int = TermColor.Default, bg: Int = TermColor.Default): Unit =
    var col = 0
    var i = 0
    while i < text.length do
      val cp = text.codePointAt(i)
      screen.writeCell(row, col, cp, fg, bg, 0)
      col += terma.vt.CharWidth.width(cp)
      i += Character.charCount(cp)

  private def rowText(row: GridRow): String =
    val sb = new java.lang.StringBuilder
    var c = 0
    while c < row.cols do
      val cp = row.codepoints(c)
      if cp != 0 && (row.flags(c) & TermaAbi.FlagWideTail.toInt) == 0 then
        sb.appendCodePoint(cp)
      c += 1
    sb.toString

  private def assertWidePairInvariants(rows: Seq[GridRow]): Unit =
    val leadBit = TermaAbi.FlagWideLead.toInt
    val tailBit = TermaAbi.FlagWideTail.toInt
    rows.zipWithIndex.foreach { case (row, rIdx) =>
      var c = 0
      while c < row.cols do
        val f = row.flags(c)
        if (f & leadBit) != 0 then
          assert(c + 1 < row.cols, s"WIDE_LEAD at last col $c of row $rIdx (cols=${row.cols})")
          assert((row.flags(c + 1) & tailBit) != 0, s"WIDE_LEAD at ($rIdx,$c) missing WIDE_TAIL")
          assertEquals(row.codepoints(c + 1), 0, s"WIDE_TAIL at ($rIdx,${c + 1}) should have codepoint 0")
          c += 2
        else
          assert((f & tailBit) == 0, s"Orphan WIDE_TAIL at ($rIdx,$c)")
          c += 1
    }

  test("1. O(1) scrollback ring wraparound retains newest maxLines in exact order"):
    val ring = new ScrollbackRing(maxLines = 5, initialCols = 8)
    assertEquals(ring.size, 0)

    var i = 0
    while i < 12 do
      val r = ring.pushRow()
      val label = f"row$i%02d"
      var c = 0
      while c < label.length do
        r.setCell(c, label.charAt(c).toInt, TermColor.Default, TermColor.Default, 0)
        c += 1
      i += 1

    assertEquals(ring.size, 5)
    val retained = (0 until ring.size).map(idx => rowText(ring.getRow(idx)))
    assertEquals(retained.toList, List("row07", "row08", "row09", "row10", "row11"))

    val popped = new GridRow(8)
    assert(ring.popNewestInto(popped))
    assertEquals(rowText(popped), "row11")
    assertEquals(ring.size, 4)

    // Zero-capacity ring safely discards pushes without crashing
    val zeroRing = new ScrollbackRing(maxLines = 0, initialCols = 4)
    val discarded = zeroRing.pushRow()
    discarded.setCell(0, 'x'.toInt, TermColor.Default, TermColor.Default, 0)
    assertEquals(zeroRing.size, 0)
    assert(!zeroRing.popNewestInto(popped))

  test("2. semantic color packing and live theme re-resolution"):
    val defaultFg = 0xC0CAF5FF
    val themeA = Array.fill(256)(0x111111FF)
    themeA(1) = 0xF7768EFF // Tokyo Night red
    themeA(42) = 0x00FF88FF

    val themeB = Array.fill(256)(0x222222FF)
    themeB(1) = 0xFF0055FF // Theme B red
    themeB(42) = 0x3366CCFF

    assert(TermColor.isDefault(TermColor.Default))
    assert(!TermColor.isDefault(TermColor.ansi(0)))
    assert(!TermColor.isDefault(TermColor.rgb(0, 0, 0)))

    val screen = new ScreenBuffer(initialCols = 4, initialRows = 1, scrollbackLimit = 10)
    screen.writeCell(0, 0, 'R'.toInt, TermColor.ansi(1), TermColor.Default, 0)
    screen.writeCell(0, 1, 'I'.toInt, TermColor.indexed(42), TermColor.ansi(1), 0)
    screen.writeCell(0, 2, 'T'.toInt, TermColor.rgb(0x12, 0x34, 0x56), TermColor.rgb(0, 0, 0), 0)
    screen.writeCell(0, 3, 'D'.toInt, TermColor.Default, TermColor.Default, TermaAbi.FlagInverse.toInt)

    // Fallback xterm-256 cube resolution when palette is shorter than 256
    val shortPalette = Array(0x000000FF)
    assertEquals(TermColor.resolveRgba(TermColor.indexed(196), shortPalette, defaultFg), 0xFF0000FF)
    assertEquals(TermColor.resolveRgba(TermColor.indexed(232), shortPalette, defaultFg), 0x080808FF)

    Zone {
      val buf = alloc[TermaCell](4)
      val ptr = buf.asInstanceOf[Ptr[Byte]]
      val ints = ptr.asInstanceOf[Ptr[Int]]

      // Theme A export
      screen.exportViewport(ptr, themeA, defaultFg, None)
      assertEquals(ints(0), 'R'.toInt)
      assertEquals(ints(1), 0xF7768EFF) // Theme A Ansi(1)
      assertEquals(ints(2), 0x00000000) // Default bg MUST have alpha=0
      assertEquals(ints(3), 0)

      assertEquals(ints(5), 0x00FF88FF) // Theme A Indexed(42)
      assertEquals(ints(6), 0xF7768EFF) // Explicit Ansi(1) bg is opaque

      assertEquals(ints(9), 0x123456FF) // Truecolor RGB -> opaque RGBA
      assertEquals(ints(10), 0x000000FF) // Explicit RGB(0,0,0) bg is opaque black

      assertEquals(ints(13), defaultFg)
      assertEquals(ints(14), 0x00000000)
      assertEquals(ints(15), TermaAbi.FlagInverse.toInt)

      // Live re-resolution against Theme B without rewriting the grid
      screen.exportViewport(ptr, themeB, 0xEAEAEAFF, None)
      assertEquals(ints(1), 0xFF0055FF) // Immediately Theme B red!
      assertEquals(ints(5), 0x3366CCFF) // Immediately Theme B indexed 42!
      assertEquals(ints(6), 0xFF0055FF) // Immediately Theme B bg red!
      assertEquals(ints(9), 0x123456FF) // Truecolor untouched
      assertEquals(ints(13), 0xEAEAEAFF) // New defaultFg applied
      assertEquals(ints(14), 0x00000000) // Default bg still alpha=0
    }

  test("3. horizontal reflow shrink (10->5) and grow (5->10) preserves wraps, hard newlines, cursor, viewport, and selection"):
    val screen = new ScreenBuffer(initialCols = 10, initialRows = 3, scrollbackLimit = 20)
    // Logical line 0 (in scrollback after scrolling): "abcdefghij" (10 chars, hard newline)
    writeString(screen, 0, "abcdefghij")
    screen.setRowWrapped(0, false)
    // Logical line 1: "HARD1" (hard newline, must never merge with line 2)
    writeString(screen, 1, "HARD1")
    screen.setRowWrapped(1, false)
    // Logical line 2: "0123456789" (hard newline)
    writeString(screen, 2, "0123456789")
    screen.setRowWrapped(2, false)

    // Scroll 1 line so "abcdefghij" moves into scrollback (historySize = 1)
    screen.scrollUp(0, 2, 1)
    writeString(screen, 2, "END")
    screen.setRowWrapped(2, false)

    // State before shrink (10x3, historySize=1):
    //   logical 0 (hist 0): "abcdefghij" (wrapped=false)
    //   logical 1 (scr  0): "HARD1"      (wrapped=false)
    //   logical 2 (scr  1): "0123456789" (wrapped=false)
    //   logical 3 (scr  2): "END"        (wrapped=false)
    // Scroll viewport up by 1 so top visible row is logical 0 ("abcdefghij")
    screen.setViewportOffset(1)
    // Cursor sits on '7' in "0123456789" -> screen (1, 7)
    val cursorBefore = CursorPos(1, 7)
    // Selection spans 'c' (logical 0, col 2) through 'h' (logical 0, col 7)
    val selBefore = Some(SelectionSpan(GridPoint(0, 2), GridPoint(0, 7)))

    val shrunk = screen.resize(5, 3, cursorBefore, selBefore)
    assertEquals(screen.cols, 5)
    assertEquals(screen.rows, 3)

    val allShrunk = (0 until screen.totalLines).map(i => (rowText(screen.rowAtLogical(i)), screen.rowAtLogical(i).wrapped))
    assertEquals(
      allShrunk.toList,
      List(
        ("abcde", true),
        ("fghij", false),
        ("HARD1", false),
        ("01234", true),
        ("56789", false),
        ("END", false)
      )
    )

    // Cursor '7' moved to logical 4 ("56789"), col 2 -> historySize is 3, so screen row is 1
    assertEquals(screen.historySize, 3)
    assertEquals(shrunk.cursor, CursorPos(1, 2))
    assertEquals(screen.rowAtLogical(screen.historySize + shrunk.cursor.row).codepoints(shrunk.cursor.col), '7'.toInt)

    // Viewport top anchor was "abcdefghij", now logical 0 ("abcde"), so viewportOffset = 3
    assertEquals(screen.viewportOffset, 3)

    // Selection tracks 'c' (logical 0, col 2) .. 'h' (logical 1, col 2)
    assertEquals(shrunk.selection, Some(SelectionSpan(GridPoint(0, 2), GridPoint(1, 2))))

    // Grow back 5 -> 10
    val grown = screen.resize(10, 3, shrunk.cursor, shrunk.selection)
    assertEquals(screen.cols, 10)
    assertEquals(screen.rows, 3)
    val allGrown = (0 until screen.totalLines).map(i => (rowText(screen.rowAtLogical(i)), screen.rowAtLogical(i).wrapped))
    assertEquals(
      allGrown.toList,
      List(
        ("abcdefghij", false),
        ("HARD1", false),
        ("0123456789", false),
        ("END", false)
      )
    )
    assertEquals(screen.historySize, 1)
    assertEquals(grown.cursor, CursorPos(1, 7))
    assertEquals(screen.viewportOffset, 1)
    assertEquals(grown.selection, Some(SelectionSpan(GridPoint(0, 2), GridPoint(0, 7))))

    // Direct ScrollbackRing.reflowTo mutates trackedPoints in place
    val ring = new ScrollbackRing(maxLines = 10, initialCols = 10)
    val r0 = ring.pushRow()
    val s0 = "abcdefghij"
    for c <- s0.indices do r0.setCell(c, s0.charAt(c).toInt, TermColor.Default, TermColor.Default, 0)
    val tracked = Array(GridPoint(0, 8)) // 'i'
    ring.reflowTo(5, tracked)
    assertEquals(ring.size, 2)
    assertEquals(rowText(ring.getRow(0)), "abcde")
    assert(ring.getRow(0).wrapped)
    assertEquals(rowText(ring.getRow(1)), "fghij")
    assert(!ring.getRow(1).wrapped)
    assertEquals(tracked(0), GridPoint(1, 3)) // 'i'

  test("4. wide 2-column CJK glyph at right margin pads spacer, wraps atomically, and never splits on reflow"):
    val screen = new ScreenBuffer(initialCols = 5, initialRows = 3, scrollbackLimit = 10)
    val cjk = 0x4E2D // 中 (width 2)
    writeString(screen, 0, "ABCD")
    // Write CJK char at col 4 (cols - 1)
    screen.writeCell(0, 4, cjk, TermColor.ansi(2), TermColor.Default, 0)

    // Col 4 must be empty spacer and row 0 must be marked wrapped
    assertEquals(screen.activeRow(0).codepoints(4), 0)
    assertEquals(screen.activeRow(0).flags(4), 0)
    assert(screen.activeRow(0).wrapped)

    // Next row cols 0..1 hold WIDE_LEAD and WIDE_TAIL
    assertEquals(screen.activeRow(1).codepoints(0), cjk)
    assert((screen.activeRow(1).flags(0) & TermaAbi.FlagWideLead.toInt) != 0)
    assertEquals(screen.activeRow(1).codepoints(1), 0)
    assert((screen.activeRow(1).flags(1) & TermaAbi.FlagWideTail.toInt) != 0)

    // Append ASCII after CJK
    screen.writeCell(1, 2, 'Z'.toInt, TermColor.Default, TermColor.Default, 0)

    // Grow 5 -> 8: spacer before CJK must disappear so "ABCD中Z" is contiguous!
    val res8 = screen.resize(8, 3, CursorPos(1, 0), None)
    assertEquals(rowText(screen.activeRow(0)), "ABCD中Z")
    assert(!screen.activeRow(0).wrapped)
    assertEquals(res8.cursor, CursorPos(0, 4))
    assertWidePairInvariants((0 until screen.totalLines).map(screen.rowAtLogical))

    // Shrink across odd/even widths: 8 -> 5 -> 4 -> 3 -> 2 -> 8
    var cur = res8.cursor
    for w <- List(5, 4, 3, 2, 8) do
      cur = screen.resize(w, 3, cur, None).cursor
      val rows = (0 until screen.totalLines).map(screen.rowAtLogical)
      assertWidePairInvariants(rows)
      assertEquals(rows.map(rowText).mkString, "ABCD中Z")

    // Wide glyph at col cols-1 on bottom row scrolls primary screen cleanly
    val bottom = new ScreenBuffer(initialCols = 4, initialRows = 2, scrollbackLimit = 5)
    writeString(bottom, 1, "xyz")
    bottom.writeCell(1, 3, cjk, TermColor.Default, TermColor.Default, 0)
    assertEquals(bottom.historySize, 1)
    assertEquals(rowText(bottom.activeRow(0)), "xyz")
    assert(bottom.activeRow(0).wrapped)
    assertEquals(bottom.activeRow(1).codepoints(0), cjk)
    assert((bottom.activeRow(1).flags(0) & TermaAbi.FlagWideLead.toInt) != 0)
    assert((bottom.activeRow(1).flags(1) & TermaAbi.FlagWideTail.toInt) != 0)

  test("5. tiny resize to 1x1, 2x1, and clamped 0x0 never divides by zero or panics"):
    val screen = new ScreenBuffer(initialCols = 6, initialRows = 3, scrollbackLimit = 10)
    writeString(screen, 0, "A中B")
    writeString(screen, 1, "hello!")
    val sel = Some(SelectionSpan(GridPoint(0, 0), GridPoint(1, 5)))

    val r2x1 = screen.resize(2, 1, CursorPos(1, 5), sel)
    assertEquals(screen.cols, 2)
    assertEquals(screen.rows, 1)
    assert(r2x1.cursor.row >= 0 && r2x1.cursor.row < 1)
    assert(r2x1.cursor.col >= 0 && r2x1.cursor.col < 2)
    assertWidePairInvariants((0 until screen.totalLines).map(screen.rowAtLogical))

    val r1x1 = screen.resize(1, 1, r2x1.cursor, r2x1.selection)
    assertEquals(screen.cols, 1)
    assertEquals(screen.rows, 1)
    assertEquals(r1x1.cursor, CursorPos(0, 0))
    // On width 1, wide flags must be stripped rather than leaving dangling WIDE_LEAD/TAIL
    for i <- 0 until screen.totalLines do
      val row = screen.rowAtLogical(i)
      assertEquals(row.flags(0) & (TermaAbi.FlagWideLead.toInt | TermaAbi.FlagWideTail.toInt), 0)

    val r0x0 = screen.resize(0, 0, r1x1.cursor, r1x1.selection)
    assertEquals(screen.cols, 1)
    assertEquals(screen.rows, 1)
    assertEquals(r0x0.cursor, CursorPos(0, 0))

    val grown = screen.resize(8, 3, r0x0.cursor, r0x0.selection)
    assertEquals(screen.cols, 8)
    assertEquals(screen.rows, 3)
    assert(grown.cursor.row >= 0 && grown.cursor.row < 3)
    assert(grown.cursor.col >= 0 && grown.cursor.col < 8)

  test("6. alternate screen has no scrollback, no reflow, and resets viewportOffset on transition"):
    val screen = new ScreenBuffer(initialCols = 10, initialRows = 3, scrollbackLimit = 10)
    writeString(screen, 0, "primary0")
    writeString(screen, 1, "primary1")
    writeString(screen, 2, "primary2")
    screen.scrollUp(0, 2, 1)
    screen.setViewportOffset(1)
    assertEquals(screen.historySize, 1)

    screen.useAltScreen(true)
    assert(screen.isAltScreen)
    assertEquals(screen.viewportOffset, 0)
    assertEquals(screen.historySize, 0)

    writeString(screen, 0, "ALT_LINE_0")
    screen.scrollUp(0, 2, 1)
    assertEquals(screen.historySize, 0)

    // Resizing horizontally on alt screen does NOT reflow
    writeString(screen, 0, "1234567890")
    screen.setRowWrapped(0, true)
    screen.resize(5, 3, CursorPos(0, 7), None)
    assertEquals(rowText(screen.activeRow(0)), "12345")
    assertEquals(rowText(screen.activeRow(1)), "")

    // Leaving alt screen restores primary content, resets viewportOffset to 0, and refits primary
    screen.useAltScreen(false)
    assert(!screen.isAltScreen)
    assertEquals(screen.viewportOffset, 0)
    assertEquals(screen.cols, 5)
    assertEquals(screen.rows, 3)
    val primaryAll = (0 until screen.totalLines).map(i => rowText(screen.rowAtLogical(i))).mkString("|")
    assert(primaryAll.contains("prima"), s"expected primary content preserved, got: $primaryAll")

  test("7. exportViewport marks FlagSelected inclusively regardless of drag direction"):
    val screen = new ScreenBuffer(initialCols = 4, initialRows = 2, scrollbackLimit = 5)
    writeString(screen, 0, "ABCD")
    writeString(screen, 1, "EFGH")
    val palette = Array.fill(256)(0xFFFFFFFF)
    // Reverse drag: from (1, 1) 'F' backwards to (0, 2) 'C'
    val reverseSel = Some(SelectionSpan(GridPoint(1, 1), GridPoint(0, 2)))
    val selBit = TermaAbi.FlagSelected.toInt

    Zone {
      val buf = alloc[TermaCell](8)
      val ptr = buf.asInstanceOf[Ptr[Byte]]
      val ints = ptr.asInstanceOf[Ptr[Int]]
      screen.exportViewport(ptr, palette, 0xCCCCCCFF, reverseSel)
      val selectedFlags = (0 until 8).map(i => (ints(i * 4 + 3) & selBit) != 0)
      // Expected selected indices: (0,2)=2, (0,3)=3, (1,0)=4, (1,1)=5
      assertEquals(selectedFlags.toList, List(false, false, true, true, true, true, false, false))
    }

  test("8. scrollUp and scrollDown honor region bounds and anchor viewportOffset when scrolled up"):
    val screen = new ScreenBuffer(initialCols = 6, initialRows = 4, scrollbackLimit = 10)
    writeString(screen, 0, "hdr")
    writeString(screen, 1, "line1")
    writeString(screen, 2, "line2")
    writeString(screen, 3, "ftr")

    // Scroll region lines 1..2 leaves header (0) and footer (3) untouched
    screen.scrollUp(1, 2, 1)
    assertEquals(rowText(screen.activeRow(0)), "hdr")
    assertEquals(rowText(screen.activeRow(1)), "line2")
    assertEquals(rowText(screen.activeRow(2)), "")
    assertEquals(rowText(screen.activeRow(3)), "ftr")
    assertEquals(screen.historySize, 0)

    screen.scrollDown(1, 2, 1)
    assertEquals(rowText(screen.activeRow(0)), "hdr")
    assertEquals(rowText(screen.activeRow(1)), "")
    assertEquals(rowText(screen.activeRow(2)), "line2")
    assertEquals(rowText(screen.activeRow(3)), "ftr")

    // Full-screen scroll pushes top row to scrollback and anchors viewportOffset
    screen.scrollUp(0, 3, 1)
    assertEquals(screen.historySize, 1)
    assertEquals(rowText(screen.rowAtLogical(0)), "hdr")
    screen.setViewportOffset(1)
    screen.scrollUp(0, 3, 1)
    assertEquals(screen.historySize, 2)
    assertEquals(screen.viewportOffset, 2) // stayed anchored on "hdr"

    // Pure vertical shrink/grow keeps viewport anchored on "hdr" (logical 0)
    val shrunk = screen.resize(6, 2, CursorPos(3, 0), None)
    assertEquals(screen.historySize, 4)
    assertEquals(screen.viewportOffset, 4)
    assertEquals(rowText(screen.rowAtLogical(screen.historySize - screen.viewportOffset)), "hdr")
    assertEquals(shrunk.cursor, CursorPos(1, 0))

    val grown = screen.resize(6, 4, shrunk.cursor, None)
    assertEquals(screen.historySize, 2)
    assertEquals(screen.viewportOffset, 2)
    assertEquals(rowText(screen.rowAtLogical(screen.historySize - screen.viewportOffset)), "hdr")
    assertEquals(grown.cursor, CursorPos(3, 0))

  test("9. wide-char overwrite cleanup clears orphaned partner on lead, tail, wide overlap, and cp=0"):
    val cjkA = 0x4E2D // 中
    val cjkB = 0x65E5 // 日
    val screen = new ScreenBuffer(initialCols = 6, initialRows = 1, scrollbackLimit = 2)

    // Overwrite WIDE_LEAD with narrow char clears WIDE_TAIL
    screen.writeCell(0, 1, cjkA, TermColor.Default, TermColor.Default, 0)
    screen.writeCell(0, 1, 'x'.toInt, TermColor.Default, TermColor.Default, 0)
    assertEquals(screen.activeRow(0).codepoints(1), 'x'.toInt)
    assertEquals(screen.activeRow(0).flags(1), 0)
    assertEquals(screen.activeRow(0).codepoints(2), 0)
    assertEquals(screen.activeRow(0).flags(2), 0)
    assertWidePairInvariants(Seq(screen.activeRow(0)))

    // Overwrite WIDE_TAIL with narrow char clears WIDE_LEAD
    screen.writeCell(0, 1, cjkA, TermColor.Default, TermColor.Default, 0)
    screen.writeCell(0, 2, 'y'.toInt, TermColor.Default, TermColor.Default, 0)
    assertEquals(screen.activeRow(0).codepoints(1), 0)
    assertEquals(screen.activeRow(0).flags(1), 0)
    assertEquals(screen.activeRow(0).codepoints(2), 'y'.toInt)
    assertEquals(screen.activeRow(0).flags(2), 0)
    assertWidePairInvariants(Seq(screen.activeRow(0)))

    // Overwrite old wide pair partially with a shifted wide char clears old tail at col 3
    screen.writeCell(0, 2, cjkA, TermColor.Default, TermColor.Default, 0)
    screen.writeCell(0, 1, cjkB, TermColor.Default, TermColor.Default, 0)
    assertEquals(screen.activeRow(0).codepoints(1), cjkB)
    assert((screen.activeRow(0).flags(1) & TermaAbi.FlagWideLead.toInt) != 0)
    assert((screen.activeRow(0).flags(2) & TermaAbi.FlagWideTail.toInt) != 0)
    assertEquals(screen.activeRow(0).codepoints(3), 0)
    assertEquals(screen.activeRow(0).flags(3), 0)
    assertWidePairInvariants(Seq(screen.activeRow(0)))

    // Overwrite WIDE_TAIL with cp = 0 clears WIDE_LEAD
    screen.writeCell(0, 2, 0, TermColor.Default, TermColor.Default, 0)
    assertEquals(screen.activeRow(0).codepoints(1), 0)
    assertEquals(screen.activeRow(0).flags(1), 0)
    assertEquals(screen.activeRow(0).codepoints(2), 0)
    assertEquals(screen.activeRow(0).flags(2), 0)

    // Overwrite WIDE_LEAD with cp = 0 clears WIDE_TAIL
    screen.writeCell(0, 1, cjkA, TermColor.Default, TermColor.Default, 0)
    screen.writeCell(0, 1, 0, TermColor.Default, TermColor.Default, 0)
    assertEquals(screen.activeRow(0).codepoints(1), 0)
    assertEquals(screen.activeRow(0).flags(1), 0)
    assertEquals(screen.activeRow(0).codepoints(2), 0)
    assertEquals(screen.activeRow(0).flags(2), 0)
    assertWidePairInvariants(Seq(screen.activeRow(0)))

  test("10. selection eviction past scrollbackLimit handles full and partial eviction on vertical and horizontal resize"):
    // Pure vertical resize: scrollbackLimit = 2, 4 active rows, shrink to 1 pushes 3 -> drops 1
    val vertFull = new ScreenBuffer(initialCols = 6, initialRows = 4, scrollbackLimit = 2)
    for r <- 0 until 4 do writeString(vertFull, r, s"line$r")
    val evictedFull = vertFull.resize(6, 1, CursorPos(3, 0), Some(SelectionSpan(GridPoint(0, 2), GridPoint(0, 5))))
    assertEquals(evictedFull.selection, None)

    val vertFwd = new ScreenBuffer(initialCols = 6, initialRows = 4, scrollbackLimit = 2)
    for r <- 0 until 4 do writeString(vertFwd, r, s"line$r")
    val resVertFwd = vertFwd.resize(6, 1, CursorPos(3, 0), Some(SelectionSpan(GridPoint(0, 4), GridPoint(2, 3))))
    // dropped = 1: start (0,4) evicted -> (0,0); end (2,3) -> (1,3)
    assertEquals(resVertFwd.selection, Some(SelectionSpan(GridPoint(0, 0), GridPoint(1, 3))))

    val vertRev = new ScreenBuffer(initialCols = 6, initialRows = 4, scrollbackLimit = 2)
    for r <- 0 until 4 do writeString(vertRev, r, s"line$r")
    val resVertRev = vertRev.resize(6, 1, CursorPos(3, 0), Some(SelectionSpan(GridPoint(2, 3), GridPoint(0, 4))))
    // Reverse drag: start (2,3) -> (1,3); end (0,4) evicted -> (0,0)
    assertEquals(resVertRev.selection, Some(SelectionSpan(GridPoint(1, 3), GridPoint(0, 0))))

    // Horizontal reflow resize: scrollbackLimit = 2, 2 rows of 10 chars -> 4 rows of 5 chars (screen=1, hist cap=2 -> dropped=1)
    def mkReflowScreen(): ScreenBuffer =
      val s = new ScreenBuffer(initialCols = 10, initialRows = 2, scrollbackLimit = 2)
      writeString(s, 0, "abcdefghij")
      writeString(s, 1, "0123456789")
      s

    val hFull = mkReflowScreen()
    val resHFull = hFull.resize(5, 1, CursorPos(1, 9), Some(SelectionSpan(GridPoint(0, 1), GridPoint(0, 4))))
    assertEquals(resHFull.selection, None)

    val hFwd = mkReflowScreen()
    val resHFwd = hFwd.resize(5, 1, CursorPos(1, 9), Some(SelectionSpan(GridPoint(0, 3), GridPoint(1, 7))))
    // 'd' (0,3) dropped -> (0,0); '7' (1,7) -> reflow row 3 col 2 - dropped 1 = (2,2)
    assertEquals(resHFwd.selection, Some(SelectionSpan(GridPoint(0, 0), GridPoint(2, 2))))
    assertEquals(hFwd.rowAtLogical(2).codepoints(2), '7'.toInt)

    val hRev = mkReflowScreen()
    val resHRev = hRev.resize(5, 1, CursorPos(1, 9), Some(SelectionSpan(GridPoint(1, 7), GridPoint(0, 3))))
    assertEquals(resHRev.selection, Some(SelectionSpan(GridPoint(2, 2), GridPoint(0, 0))))

  test("11. ScrollbackRing.reflowTo overflowing maxLines resets evicted trackedPoints to GridPoint(0, 0)"):
    val ring = new ScrollbackRing(maxLines = 3, initialCols = 10)
    val lines = List("abcdefghij", "0123456789")
    for line <- lines do
      val r = ring.pushRow()
      for c <- line.indices do r.setCell(c, line.charAt(c).toInt, TermColor.Default, TermColor.Default, 0)

    val tracked = Array(GridPoint(0, 3), GridPoint(1, 7)) // 'd' (evicted), '7' (kept)
    ring.reflowTo(5, tracked)
    assertEquals(ring.size, 3)
    assertEquals((0 until ring.size).map(i => rowText(ring.getRow(i))).toList, List("fghij", "01234", "56789"))
    assertEquals(tracked(0), GridPoint(0, 0))
    assertEquals(tracked(1), GridPoint(2, 2))
    assertEquals(ring.getRow(tracked(1).row).codepoints(tracked(1).col), '7'.toInt)

  test("12. Reflow preserves cursor on trailing default spaces across grow and shrink"):
    val row = new GridRow(5)
    val text = "hi   "
    for c <- text.indices do row.setCell(c, text.charAt(c).toInt, TermColor.Default, TermColor.Default, 0)

    // Grow 5 -> 10: trailing default spaces trimmed, cursor at col 4 preserved via trailing offset
    val grown = Reflow.reflow(Array(row), 10, Array(GridPoint(0, 4)))
    assertEquals(grown.rows.length, 1)
    assertEquals(rowText(grown.rows(0)), "hi")
    assertEquals(grown.remappedPoints(0), GridPoint(0, 4))

    // Shrink 5 -> 3: no spurious wrapped blank row; cursor clamps cleanly to col 2 (right after "hi")
    val shrunk3 = Reflow.reflow(Array(row), 3, Array(GridPoint(0, 4)))
    assertEquals(shrunk3.rows.length, 1)
    assertEquals(rowText(shrunk3.rows(0)), "hi")
    assert(!shrunk3.rows(0).wrapped)
    assertEquals(shrunk3.remappedPoints(0), GridPoint(0, 2))

    // Shrink 5 -> 1: "h"(w), "i"; cursor clamps cleanly to (1, 0)
    val shrunk1 = Reflow.reflow(Array(row), 1, Array(GridPoint(0, 4)))
    assertEquals(shrunk1.rows.map(r => (rowText(r), r.wrapped)).toList, List(("h", true), ("i", false)))
    assertEquals(shrunk1.remappedPoints(0), GridPoint(1, 0))
