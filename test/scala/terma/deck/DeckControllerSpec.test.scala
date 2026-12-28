package terma.deck

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import scala.scalanative.libc.stdlib
import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*
import terma.config.*
import terma.ffi.TermaAbi

class DeckControllerSpec extends munit.FunSuite:

  private val defaultSysInfo = StaticSysInfo(
    osName = "Arch Linux",
    hostName = "workstation",
    kernel = "6.12.1-arch1-1",
    wmName = "Hyprland",
    shellName = "zsh"
  )

  private val sampleStats = TelemetrySnapshot(
    cpuPercent = 37.46f,
    memUsedBytes = (8.5 * 1024.0 * 1024.0 * 1024.0).toLong,
    memTotalBytes = 32L * 1024L * 1024L * 1024L,
    tempCelsius = 61.8f,
    uptimeSeconds = 3661L
  )

  private def withCellBuffer(rows: Int, cols: Int)(f: Ptr[Byte] => Unit): Unit =
    val bytes = rows.toLong * cols.toLong * 16L
    val ptr = stdlib.malloc(bytes.toCSize)
    assert(ptr != null, "malloc failed")
    try
      // Fill with sentinel non-zero bytes to ensure renderCells initializes every cell cleanly
      var i = 0
      val ints = ptr.asInstanceOf[Ptr[Int]]
      val totalInts = rows * cols * 4
      while i < totalInts do
        ints(i) = 0x12345678
        i += 1
      f(ptr)
    finally stdlib.free(ptr)

  private def readRowText(ptr: Ptr[Byte], row: Int, cols: Int): String =
    val ints = ptr.asInstanceOf[Ptr[Int]]
    val sb = new java.lang.StringBuilder(cols)
    var c = 0
    while c < cols do
      val cp = ints((row * cols + c) * 4)
      if cp == 0 then sb.append(' ')
      else sb.appendCodePoint(cp)
      c += 1
    sb.toString

  private def cellAt(ptr: Ptr[Byte], row: Int, col: Int, cols: Int): (Int, Int, Int, Int) =
    val ints = ptr.asInstanceOf[Ptr[Int]]
    val base = (row * cols + col) * 4
    (ints(base), ints(base + 1), ints(base + 2), ints(base + 3))

  test("1. Layout B geometry and ?1049h / ?1049l alt-screen transitions"):
    val ctrl = new DeckController(Config.Default)

    val normal = ctrl.computeLayout(winW = 1280, winH = 720, cellW = 10, cellH = 20)
    assertEquals(normal.visible, true)
    assertEquals(normal.deckRows, 5)
    assertEquals(normal.deckHeightPx, 5 * 20 + DeckController.DividerPx)
    assertEquals(normal.shellRows, (720 - normal.deckHeightPx) / 20)
    assertEquals(normal.showLogo, true)
    assert(normal.logoCols > 0)
    assertEquals(normal.statColumns, 2)

    // Enter ?1049h alternate screen -> deck hides, shell gets 100% of window rows
    assertEquals(ctrl.onAltScreenChanged(true), true)
    assertEquals(ctrl.onAltScreenChanged(true), false) // idempotent
    val alt = ctrl.computeLayout(winW = 1280, winH = 720, cellW = 10, cellH = 20)
    assertEquals(alt.visible, false)
    assertEquals(alt.deckHeightPx, 0)
    assertEquals(alt.deckRows, 0)
    assertEquals(alt.shellRows, 720 / 20)

    // Exit ?1049l alternate screen -> deck restores cleanly
    assertEquals(ctrl.onAltScreenChanged(false), true)
    val restored = ctrl.computeLayout(winW = 1280, winH = 720, cellW = 10, cellH = 20)
    assertEquals(restored, normal)

  test("2. manual override precedence across ?1049h/?1049l and autoHideTui = false"):
    val ctrl = new DeckController(Config.Default)

    // User presses Ctrl+Shift+D to manually hide deck
    assertEquals(ctrl.toggleManual(), true)
    assertEquals(ctrl.computeLayout(1280, 720, 10, 20).visible, false)

    // Entering and exiting alt-screen must keep deck hidden
    assertEquals(ctrl.onAltScreenChanged(true), false)
    assertEquals(ctrl.computeLayout(1280, 720, 10, 20).visible, false)
    assertEquals(ctrl.onAltScreenChanged(false), false)
    assertEquals(ctrl.computeLayout(1280, 720, 10, 20).visible, false)

    // Pressing Ctrl+Shift+D again restores deck
    assertEquals(ctrl.toggleManual(), true)
    assertEquals(ctrl.computeLayout(1280, 720, 10, 20).visible, true)

    // With autoHideTui = false, ?1049h leaves deck visible
    val noAutoHide = Config.Default.copy(deck = Config.Default.deck.copy(autoHideTui = false))
    ctrl.applyConfig(noAutoHide, 0)
    assertEquals(ctrl.onAltScreenChanged(true), false)
    assertEquals(ctrl.computeLayout(1280, 720, 10, 20).visible, true)

    // Disabling deck via config hides it regardless of manualHidden
    val disabledCfg = noAutoHide.copy(deck = noAutoHide.deck.copy(enabled = false))
    assertEquals(ctrl.applyConfig(disabledCfg, 0), true)
    assertEquals(ctrl.computeLayout(1280, 720, 10, 20).visible, false)

  test("3. narrow Hyprland tiled window collapse (2->1 col, drop logo, tiny height suppression)"):
    val ctrl = new DeckController(Config.Default)

    // cols = 45 -> collapses to 1 stat column, keeps logo
    val narrow = ctrl.computeLayout(winW = 450, winH = 720, cellW = 10, cellH = 20)
    assertEquals(narrow.visible, true)
    assertEquals(narrow.statColumns, 1)
    assertEquals(narrow.showLogo, true)
    assert(narrow.logoCols > 0)

    // cols = 28 -> drops logo completely
    val veryNarrow = ctrl.computeLayout(winW = 280, winH = 720, cellW = 10, cellH = 20)
    assertEquals(veryNarrow.visible, true)
    assertEquals(veryNarrow.statColumns, 1)
    assertEquals(veryNarrow.showLogo, false)
    assertEquals(veryNarrow.logoCols, 0)

    // winH = 40, cellH = 20 -> auto-suppresses deck so shellRows >= 1 is guaranteed
    val tinyH = ctrl.computeLayout(winW = 1280, winH = 40, cellW = 10, cellH = 20)
    assertEquals(tinyH.visible, false)
    assertEquals(tinyH.deckHeightPx, 0)
    assertEquals(tinyH.deckRows, 0)
    assert(tinyH.shellRows >= 1, s"Expected shellRows >= 1, got ${tinyH.shellRows}")
    assertEquals(tinyH.shellRows, 2)

    // Even sub-cell window height guarantees shellRows >= 1
    val subCellH = ctrl.computeLayout(winW = 100, winH = 10, cellW = 10, cellH = 20)
    assertEquals(subCellH.visible, false)
    assertEquals(subCellH.shellRows, 1)

    // LogoMode.None suppresses logo even on wide window
    val noLogoCfg = Config.Default.copy(deck = Config.Default.deck.copy(logoMode = LogoMode.None))
    ctrl.applyConfig(noLogoCfg, 0)
    val wideNoLogo = ctrl.computeLayout(winW = 1280, winH = 720, cellW = 10, cellH = 20)
    assertEquals(wideNoLogo.showLogo, false)
    assertEquals(wideNoLogo.logoCols, 0)
    assertEquals(wideNoLogo.statColumns, 2)

  test("4. NaN temperature -> N/A, Image logoTexId == 0 fallback, Image logoTexId != 0 blank slot, custom ASCII"):
    val theme = Config.Default.resolvedTheme

    // Case A: Image mode with logoTexId == 0 falls back to BuiltinArt.Logo and NaN temp -> N/A
    val imgCfg = Config.Default.copy(deck = Config.Default.deck.copy(logoMode = LogoMode.Image))
    val ctrlFallback = new DeckController(imgCfg, initialLogoTexId = 0)
    val cols = 100
    val layoutA = ctrlFallback.computeLayout(cols * 10, 720, 10, 20)
    assertEquals(layoutA.showLogo, true)
    assertEquals(ctrlFallback.logoSlotBounds(layoutA, 10, 20), LogoSlotBounds(0, 0, 0, 0))

    val nanStats = sampleStats.copy(tempCelsius = Float.NaN, cpuPercent = Float.NaN)
    withCellBuffer(layoutA.deckRows, cols) { ptr =>
      ctrlFallback.renderCells(ptr, layoutA, cols, nanStats, defaultSysInfo, theme)
      val allRows = (0 until layoutA.deckRows).map(r => readRowText(ptr, r, cols)).mkString("\n")
      assert(!allRows.contains("NaN"), s"Rendered deck must not contain NaN:\n$allRows")
      assert(allRows.contains("Temp: N/A"), s"Expected Temp: N/A in:\n$allRows")
      assert(allRows.contains("CPU: N/A"), s"Expected CPU: N/A in:\n$allRows")
      // BuiltinArt.Logo must be rendered in left logo slot
      val row0Left = readRowText(ptr, 0, layoutA.logoCols).trim
      assertEquals(row0Left, BuiltinArt.Logo.head.trim)
    }

    // Case B: Image mode with logoTexId != 0 leaves left logoCols blank and computes valid slot bounds
    val ctrlImg = new DeckController(imgCfg, initialLogoTexId = 7)
    val layoutB = ctrlImg.computeLayout(cols * 10, 720, 10, 20)
    val bounds = ctrlImg.logoSlotBounds(layoutB, 10, 20)
    assert(bounds.w > 0 && bounds.h > 0, s"Expected positive image slot bounds, got $bounds")
    assert(bounds.x + bounds.w <= layoutB.logoCols * 10)
    assert(bounds.y + bounds.h <= layoutB.deckHeightPx)

    withCellBuffer(layoutB.deckRows, cols) { ptr =>
      ctrlImg.renderCells(ptr, layoutB, cols, sampleStats, defaultSysInfo, theme)
      var r = 0
      while r < layoutB.deckRows do
        var c = 0
        while c < layoutB.logoCols do
          val (cp, _, bg, flags) = cellAt(ptr, r, c, cols)
          assertEquals(cp, 0, s"Expected blank codepoint at ($r,$c)")
          assertEquals(bg, 0, s"Expected transparent bg at ($r,$c)")
          assertEquals(flags, 0, s"Expected 0 flags at ($r,$c)")
          c += 1
        r += 1
      val allRows = (0 until layoutB.deckRows).map(row => readRowText(ptr, row, cols)).mkString("\n")
      assert(allRows.contains("OS: Arch Linux"))
      assert(allRows.contains("CPU: 37.5%"))
    }

    // Case C: Custom ASCII logo_path loads file and falls back to BuiltinArt.Logo on missing path
    val dir = Files.createTempDirectory("terma-logo-test")
    val logoFile = dir.resolve("logo.txt")
    try
      Files.write(
        logoFile,
        "  /\\  \n /  \\ \n/____\\\n|    |\n|____|".getBytes(StandardCharsets.UTF_8)
      )
      val customAsciiCfg = Config.Default.copy(
        deck = Config.Default.deck.copy(logoMode = LogoMode.Ascii, logoPath = logoFile.toString)
      )
      val ctrlCustom = new DeckController(customAsciiCfg)
      val lCustom = ctrlCustom.computeLayout(cols * 10, 720, 10, 20)
      withCellBuffer(lCustom.deckRows, cols) { ptr =>
        ctrlCustom.renderCells(ptr, lCustom, cols, sampleStats, defaultSysInfo, theme)
        val row0 = readRowText(ptr, 0, lCustom.logoCols)
        assert(row0.contains("/\\"), s"Expected custom ASCII line in '$row0'")
      }

      val missingAsciiCfg = Config.Default.copy(
        deck = Config.Default.deck.copy(logoMode = LogoMode.Ascii, logoPath = "/tmp/does-not-exist-logo-999.txt")
      )
      ctrlCustom.applyConfig(missingAsciiCfg, 0)
      val lMissing = ctrlCustom.computeLayout(cols * 10, 720, 10, 20)
      withCellBuffer(lMissing.deckRows, cols) { ptr =>
        ctrlCustom.renderCells(ptr, lMissing, cols, sampleStats, defaultSysInfo, theme)
        val row0 = readRowText(ptr, 0, lMissing.logoCols).trim
        assertEquals(row0, BuiltinArt.Logo.head.trim)
      }
    finally
      Files.deleteIfExists(logoFile)
      Files.deleteIfExists(dir)

  test("5. uptime formatting, RAM GiB formatting, and bottom-row theme palette swatches"):
    assertEquals(DeckController.formatUptime(0L), "0s")
    assertEquals(DeckController.formatUptime(45L), "45s")
    assertEquals(DeckController.formatUptime(125L), "2m")
    assertEquals(DeckController.formatUptime(3661L), "1h 1m")
    assertEquals(DeckController.formatUptime(90061L), "1d 1h 1m")

    assertEquals(
      DeckController.formatRam(
        (8.5 * 1024.0 * 1024.0 * 1024.0).toLong,
        32L * 1024L * 1024L * 1024L
      ),
      "8.5/32.0 GiB"
    )
    assertEquals(DeckController.formatRam(0L, 0L), "N/A")

    val theme = Theme.CatppuccinMocha
    val ctrl = new DeckController(Config.Default)
    val cols = 100
    val layout = ctrl.computeLayout(cols * 10, 720, 10, 20)
    withCellBuffer(layout.deckRows, cols) { ptr =>
      ctrl.renderCells(ptr, layout, cols, sampleStats, defaultSysInfo, theme)
      val swatchRow = layout.deckRows - 1
      val startCol = layout.logoCols
      // First 16 ANSI colors rendered as 2-cell blocks starting at startCol
      var i = 0
      while i < 16 do
        val expectedRgba = theme.fullPalette256(i)
        val (cp0, fg0, bg0, _) = cellAt(ptr, swatchRow, startCol + i * 2, cols)
        val (cp1, fg1, bg1, _) = cellAt(ptr, swatchRow, startCol + i * 2 + 1, cols)
        assertEquals(cp0, 0x2588)
        assertEquals(cp1, 0x2588)
        assertEquals(fg0, expectedRgba)
        assertEquals(fg1, expectedRgba)
        assertEquals(bg0, expectedRgba)
        assertEquals(bg1, expectedRgba)
        i += 1
    }

  test("6. custom ASCII logo expands ~/ and rejects files over 64 KB"):
    val dir = Files.createTempDirectory("terma-home-logo-test")
    val tildeLogo = dir.resolve("tilde-logo.txt")
    val oversizedLogo = dir.resolve("oversized-logo.txt")
    try
      val art = "  ++  \n +--+ \n |OK| \n +--+ \n  ++  "
      Files.write(tildeLogo, art.getBytes(StandardCharsets.UTF_8))

      val loaded = BuiltinArt.loadAsciiLogo("~/tilde-logo.txt", homeDir = dir.toString)
      assertEquals(loaded.head.trim, "++")
      assertEquals(loaded(2).trim, "|OK|")

      val cfg = Config.Default.copy(
        deck = Config.Default.deck.copy(logoMode = LogoMode.Ascii, logoPath = "~/tilde-logo.txt")
      )
      val ctrl = new DeckController(cfg, homeDir = dir.toString)
      val cols = 80
      val layout = ctrl.computeLayout(cols * 10, 720, 10, 20)
      withCellBuffer(layout.deckRows, cols) { ptr =>
        ctrl.renderCells(ptr, layout, cols, sampleStats, defaultSysInfo, Config.Default.resolvedTheme)
        val row2 = readRowText(ptr, 2, cols).take(layout.logoCols)
        assert(row2.contains("|OK|"), s"Expected expanded ~/ logo line in '$row2'")
      }

      val big = new Array[Byte](BuiltinArt.MaxLogoBytes.toInt + 1)
      java.util.Arrays.fill(big, 'X'.toByte)
      Files.write(oversizedLogo, big)
      val rejected = BuiltinArt.loadAsciiLogo(oversizedLogo.toString, homeDir = dir.toString)
      assertEquals(rejected, BuiltinArt.Logo)
    finally
      Files.deleteIfExists(tildeLogo)
      Files.deleteIfExists(oversizedLogo)
      Files.deleteIfExists(dir)

  test("7. computeLayout and logoSlotBounds account for non-zero window padding"):
    val imgCfg = Config.Default.copy(deck = Config.Default.deck.copy(logoMode = LogoMode.Image))
    val ctrl = new DeckController(imgCfg, initialLogoTexId = 9)
    val layout = ctrl.computeLayout(winW = 1280, winH = 720, cellW = 10, cellH = 20, padX = 12, padY = 8)
    assertEquals(layout.visible, true)
    assertEquals(layout.deckRows, 5)
    assertEquals(layout.deckHeightPx, 5 * 20 + 2 * 8 + DeckController.DividerPx)
    assertEquals(layout.shellRows, (720 - layout.deckHeightPx - 2 * 8) / 20)
    assertEquals(layout.showLogo, true)

    val bounds = ctrl.logoSlotBounds(layout, 10, 20, padX = 12, padY = 8)
    assertEquals(bounds.x, 12)
    assertEquals(bounds.y, 8)
    assertEquals(bounds.w, (layout.logoCols - DeckController.LogoGapCols) * 10)
    assertEquals(bounds.h, layout.deckRows * 20)

    // With padding leaving zero room for shell rows, deck auto-collapses so shellRows >= 1.
    val tightH = 5 * 20 + 2 * 8 + DeckController.DividerPx + 2 * 8 + 10
    val collapsed = ctrl.computeLayout(winW = 1280, winH = tightH, cellW = 10, cellH = 20, padX = 12, padY = 8)
    assertEquals(collapsed.visible, false)
    assertEquals(collapsed.deckHeightPx, 0)
    assert(collapsed.shellRows >= 1)

    // Negative padding clamps cleanly to 0.
    val clampedBounds = ctrl.logoSlotBounds(layout, 10, 20, padX = -5, padY = -3)
    assertEquals(clampedBounds.x, 0)
    assertEquals(clampedBounds.y, 0)
