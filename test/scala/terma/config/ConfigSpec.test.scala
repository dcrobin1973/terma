package terma.config

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import terma.grid.TermColor

class ConfigSpec extends munit.FunSuite:

  private def withTempConfig(content: String)(f: String => Unit): Unit =
    val dir = Files.createTempDirectory("terma-config-test")
    val file = dir.resolve("config.toml")
    try
      Files.write(file, content.getBytes(StandardCharsets.UTF_8))
      f(file.toString)
    finally
      Files.deleteIfExists(file)
      Files.deleteIfExists(dir)

  test("1. missing file returns zero-config defaults cleanly"):
    val missingPath = "/tmp/terma-nonexistent-dir-999999/config.toml"
    val cfg = Config.loadOrDefault(missingPath)

    assertEquals(cfg.theme.preset, "tokyo-night")
    assertEquals(cfg.resolvedTheme.name, "tokyo-night")
    assertEquals(cfg.font.family, "JetBrainsMono Nerd Font")
    assertEquals(cfg.font.size, 12.0f)
    assertEquals(cfg.font.ligatures, true)
    assertEquals(cfg.window.opacity, 0.72f)
    assertEquals(cfg.window.paddingX, 12)
    assertEquals(cfg.window.paddingY, 8)
    assertEquals(cfg.terminal.shell, "")
    assertEquals(cfg.terminal.scrollback, 10000)
    assertEquals(cfg.deck.enabled, true)
    assertEquals(cfg.deck.autoHideTui, true)
    assertEquals(cfg.deck.refreshMs, 1000)
    assertEquals(cfg.deck.opacity, 0.86f)
    assertEquals(cfg.deck.logoMode, LogoMode.Ascii)
    assertEquals(cfg.deck.logoPath, "")
    assertEquals(
      cfg.deck.fields,
      Vector("os", "wm", "shell", "host", "cpu", "mem", "temp", "uptime")
    )
    assertEquals(cfg.keybinds.reloadConfig, "Ctrl+Shift+R")
    assertEquals(cfg.keybinds.toggleDeck, "Ctrl+Shift+D")
    assertEquals(cfg.keybinds.copy, "Ctrl+Shift+C")
    assertEquals(cfg.keybinds.paste, "Ctrl+Shift+V")
    assertEquals(cfg.keybinds.fontIncrease, "Ctrl+Equal")
    assertEquals(cfg.keybinds.fontDecrease, "Ctrl+Minus")

  test("2. built-in themes expose 256-entry 0xRRGGBBAA palettes and RGBA helpers"):
    val tn = Theme.byName("tokyo-night")
    val cm = Theme.byName("Catppuccin-Mocha")
    val gb = Theme.byName("GRUVBOX-DARK")

    assertEquals(tn.name, "tokyo-night")
    assertEquals(cm.name, "catppuccin-mocha")
    assertEquals(gb.name, "gruvbox-dark")
    assertEquals(Theme.byName("unknown-theme").name, "tokyo-night")

    assertEquals(tn.ansi16.length, 16)
    assertEquals(tn.fullPalette256.length, 256)
    // Tokyo Night ANSI red (index 1) is 0xF7768E -> 0xF7768EFF in fullPalette256
    assertEquals(tn.fullPalette256(1), 0xf7768eff)
    assertEquals(
      TermColor.resolveRgba(TermColor.ansi(1), tn.fullPalette256, tn.fgRgba),
      0xf7768eff
    )
    // xterm-256 grayscale ramp entry 255 -> 8 + 23*10 = 238 (0xEE)
    assertEquals(tn.fullPalette256(255), 0xeeeeeeff)

    assertEquals(Theme.withAlpha(0x1a1b26, 1.0f), 0x1a1b26ff)
    assertEquals(Theme.withAlpha(0x1a1b26, 0.0f), 0x1a1b2600)
    assertEquals(tn.fgRgba & 0xff, 0xff)
    assertEquals(tn.cursorRgba & 0xff, 0xff)
    assertEquals(tn.accentRgba & 0xff, 0xff)
    assertEquals(tn.borderRgba & 0xff, 0xff)

  test("3. full TOML file parses strings, floats, ints, bools, string arrays, inline comments, and hex colors"):
    val toml =
      """# Terma user config
        |[font]
        |family = "FiraCode Nerd Font" # inline comment
        |size = 13.5
        |ligatures = false
        |
        |[window]
        |opacity = 0.85 # semi-transparent
        |padding_x = 16
        |padding_y = 10
        |
        |[theme]
        |preset = "catppuccin-mocha"
        |bg = "#11111b" # hash inside string must not start comment
        |fg = "#cdd6f4"
        |cursor = "#f5e0dc"
        |accent = "#cba6f7"
        |border = "#313244"
        |ansi_1 = "#ff5555"
        |
        |[terminal]
        |shell = "/bin/zsh"
        |scrollback = 25000
        |
        |[deck]
        |enabled = true
        |auto_hide_tui = false
        |refresh_ms = 500
        |opacity = 0.92
        |logo_mode = "image"
        |logo_path = "/home/user/.config/terma/logo.png"
        |fields = ["os", "cpu", "mem"] # inline comment after array
        |
        |[keybinds]
        |reload_config = "Ctrl+Alt+R"
        |toggle_deck = "Ctrl+Alt+D"
        |copy = "Ctrl+Shift+C"
        |paste = "Ctrl+Shift+V"
        |font_increase = "Ctrl+Plus"
        |font_decrease = "Ctrl+Minus"
        |""".stripMargin

    withTempConfig(toml) { path =>
      val cfg = Config.loadOrDefault(path)
      assertEquals(cfg.font.family, "FiraCode Nerd Font")
      assertEquals(cfg.font.size, 13.5f)
      assertEquals(cfg.font.ligatures, false)
      assertEquals(cfg.window.opacity, 0.85f)
      assertEquals(cfg.window.paddingX, 16)
      assertEquals(cfg.window.paddingY, 10)
      assertEquals(cfg.theme.preset, "catppuccin-mocha")
      assertEquals(cfg.theme.bgRgb, Some(0x11111b))
      assertEquals(cfg.theme.fgRgb, Some(0xcdd6f4))
      assertEquals(cfg.theme.cursorRgb, Some(0xf5e0dc))
      assertEquals(cfg.theme.accentRgb, Some(0xcba6f7))
      assertEquals(cfg.theme.borderRgb, Some(0x313244))
      assertEquals(cfg.theme.ansiOverrides.get(1), Some(0xff5555))

      val resolved = cfg.resolvedTheme
      assertEquals(resolved.bgRgb, 0x11111b)
      assertEquals(resolved.accentRgb, 0xcba6f7)
      assertEquals(resolved.fullPalette256(1), 0xff5555ff)

      assertEquals(cfg.terminal.shell, "/bin/zsh")
      assertEquals(cfg.terminal.scrollback, 25000)
      assertEquals(cfg.deck.enabled, true)
      assertEquals(cfg.deck.autoHideTui, false)
      assertEquals(cfg.deck.refreshMs, 500)
      assertEquals(cfg.deck.opacity, 0.92f)
      assertEquals(cfg.deck.logoMode, LogoMode.Image)
      assertEquals(cfg.deck.logoPath, "/home/user/.config/terma/logo.png")
      assertEquals(cfg.deck.fields, Vector("os", "cpu", "mem"))
      assertEquals(cfg.keybinds.reloadConfig, "Ctrl+Alt+R")
      assertEquals(cfg.keybinds.toggleDeck, "Ctrl+Alt+D")
      assertEquals(cfg.keybinds.fontIncrease, "Ctrl+Plus")
    }

  test("4. reload rejects malformed TOML, wrong types, and out-of-range values leaving current untouched"):
    val baseline = Config.Default

    val invalidConfigs = List(
      ("malformed TOML", "[font\nfamily = \"Mono\""),
      ("unterminated string", "[font]\nfamily = \"Mono"),
      ("wrong type opacity", "[window]\nopacity = \"high\""),
      ("wrong type fields", "[deck]\nfields = \"os,cpu\""),
      ("opacity too high", "[window]\nopacity = 1.5"),
      ("opacity too low", "[window]\nopacity = 0.01"),
      ("deck opacity out of range", "[deck]\nopacity = 0.0"),
      ("font size too small", "[font]\nsize = 4.0"),
      ("font size too large", "[font]\nsize = 96.0"),
      ("refresh_ms too low", "[deck]\nrefresh_ms = 100"),
      ("invalid logo_mode", "[deck]\nlogo_mode = \"sixel\""),
      ("invalid hex color", "[theme]\nbg = \"#zzzzzz\""),
      ("unknown theme preset", "[theme]\npreset = \"nonexistent\"")
    )

    invalidConfigs.foreach { case (label, toml) =>
      withTempConfig(toml) { path =>
        val res = Config.reload(path, baseline)
        assert(res.isLeft, s"Expected Left for $label, got $res")
        assert(res.swap.exists(_.nonEmpty), s"Expected non-empty error for $label")
      }
    }

    // Invalid file on loadOrDefault falls back cleanly to defaults
    withTempConfig("[window]\nopacity = 9.9\n") { path =>
      val cfg = Config.loadOrDefault(path)
      assertEquals(cfg, Config.Default)
    }

  test("5. valid live reload preserves startup-only shell/scrollback and reports accurate change flags"):
    val current = Config.Default.copy(
      terminal = TerminalConfig(shell = "/bin/bash", scrollback = 5000)
    )

    // Case A: font & logo changed, startup-only terminal fields altered in file
    val tomlA =
      """[font]
        |family = "Iosevka"
        |size = 14.0
        |
        |[terminal]
        |shell = "/bin/fish"
        |scrollback = 99999
        |
        |[deck]
        |logo_mode = "image"
        |logo_path = "/tmp/logo.png"
        |""".stripMargin

    withTempConfig(tomlA) { path =>
      val res = Config.reload(path, current)
      assert(res.isRight, s"Unexpected reload failure: $res")
      val rr = res.toOption.get
      assertEquals(rr.fontChanged, true)
      assertEquals(rr.logoChanged, true)
      assertEquals(rr.deckLayoutChanged, true)
      // Startup-only fields must remain pinned to `current`
      assertEquals(rr.config.terminal.shell, "/bin/bash")
      assertEquals(rr.config.terminal.scrollback, 5000)
      assertEquals(rr.config.font.family, "Iosevka")
      assertEquals(rr.config.font.size, 14.0f)
      assertEquals(rr.config.deck.logoMode, LogoMode.Image)
      assertEquals(rr.config.deck.logoPath, "/tmp/logo.png")
    }

    // Case B: only theme/opacity changed -> fontChanged=false, logoChanged=false, deckLayoutChanged=false
    val tomlB =
      """[theme]
        |preset = "gruvbox-dark"
        |
        |[window]
        |opacity = 0.65
        |""".stripMargin

    withTempConfig(tomlB) { path =>
      val res = Config.reload(path, current)
      assert(res.isRight, s"Unexpected reload failure: $res")
      val rr = res.toOption.get
      assertEquals(rr.fontChanged, false)
      assertEquals(rr.logoChanged, false)
      assertEquals(rr.deckLayoutChanged, false)
      assertEquals(rr.config.theme.preset, "gruvbox-dark")
      assertEquals(rr.config.window.opacity, 0.65f)
      assertEquals(rr.config.terminal.shell, "/bin/bash")
      assertEquals(rr.config.terminal.scrollback, 5000)
    }

  test("6. multiline arrays, literal strings, ansi 16-array overrides, keybind validation, and clampBounds"):
    val toml =
      """[theme]
        |preset = "tokyo-night"
        |ansi = [
        |  "#000000", "#111111", "#222222", "#333333",
        |  "#444444", "#555555", "#666666", "#777777",
        |  "#888888", "#999999", "#aaaaaa", "#bbbbbb",
        |  "#cccccc", "#dddddd", "#eeeeee", "#ffffff", # trailing comma + comment
        |]
        |
        |[deck]
        |logo_mode = 'ascii'
        |logo_path = '/tmp/my#art.txt'
        |fields = [
        |  "os",
        |  "uptime", # comment inside array
        |]
        |""".stripMargin

    val parsed = Config.fromToml(toml)
    assert(parsed.isRight, s"Expected Right, got $parsed")
    val cfg = parsed.toOption.get
    assertEquals(cfg.deck.logoPath, "/tmp/my#art.txt")
    assertEquals(cfg.deck.fields, Vector("os", "uptime"))
    assertEquals(cfg.resolvedTheme.fullPalette256(0), 0x000000ff)
    assertEquals(cfg.resolvedTheme.fullPalette256(15), 0xffffffff)

    // Invalid keybind and missing comma in array are rejected on reload
    withTempConfig("[keybinds]\ntoggle_deck = \"BadKey+Unknown\"\n") { path =>
      assert(Config.reload(path, Config.Default).isLeft)
    }
    withTempConfig("[deck]\nfields = [\"os\" \"cpu\"]\n") { path =>
      assert(Config.reload(path, Config.Default).isLeft)
    }

    // deck.enabled toggle triggers deckLayoutChanged without fontChanged or logoChanged
    withTempConfig("[deck]\nenabled = false\n") { path =>
      val rr = Config.reload(path, Config.Default).toOption.get
      assertEquals(rr.fontChanged, false)
      assertEquals(rr.logoChanged, false)
      assertEquals(rr.deckLayoutChanged, true)
      assertEquals(rr.config.deck.enabled, false)
    }

    // clampBounds enforces safe ranges on programmatically constructed configs
    val clamped = Config.clampBounds(
      Config.Default.copy(
        font = FontConfig(size = 200.0f),
        window = WindowConfig(opacity = -1.0f, paddingX = -5, paddingY = -1),
        terminal = TerminalConfig(scrollback = -100),
        deck = DeckConfig(refreshMs = 10, opacity = 2.5f)
      )
    )
    assertEquals(clamped.font.size, 72.0f)
    assertEquals(clamped.window.opacity, 0.05f)
    assertEquals(clamped.window.paddingX, 0)
    assertEquals(clamped.window.paddingY, 0)
    assertEquals(clamped.terminal.scrollback, 0)
    assertEquals(clamped.deck.refreshMs, 250)
    assertEquals(clamped.deck.opacity, 1.0f)
