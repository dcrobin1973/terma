package terma.config

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}
import terma.input.{ShortcutAction, ShortcutRouter}

enum LogoMode:
  case Ascii, Image, None

object LogoMode:
  def parse(raw: String): Either[String, LogoMode] =
    if raw == null then Left("deck.logo_mode cannot be null")
    else
      Theme.asciiLower(raw.trim) match
        case "ascii" => Right(LogoMode.Ascii)
        case "image" => Right(LogoMode.Image)
        case "none"  => Right(LogoMode.None)
        case other   => Left(s"Invalid deck.logo_mode '$other': expected 'ascii', 'image', or 'none'")

final case class FontConfig(
    family: String = "JetBrainsMono Nerd Font",
    size: Float = 12.0f,
    ligatures: Boolean = true
)

final case class WindowConfig(
    opacity: Float = 0.72f,
    paddingX: Int = 12,
    paddingY: Int = 8
)

final case class ThemeConfig(
    preset: String = "tokyo-night",
    bgRgb: Option[Int] = None,
    fgRgb: Option[Int] = None,
    cursorRgb: Option[Int] = None,
    accentRgb: Option[Int] = None,
    borderRgb: Option[Int] = None,
    ansiOverrides: Map[Int, Int] = Map.empty
):
  def resolve: Theme =
    val base = Theme.byName(preset)
    val nextAnsi = base.ansi16.clone()
    ansiOverrides.foreach { case (idx, rgb) =>
      if idx >= 0 && idx < 16 then nextAnsi(idx) = rgb
    }
    Theme(
      name = base.name,
      bgRgb = bgRgb.getOrElse(base.bgRgb),
      fgRgb = fgRgb.getOrElse(base.fgRgb),
      cursorRgb = cursorRgb.getOrElse(base.cursorRgb),
      accentRgb = accentRgb.getOrElse(base.accentRgb),
      borderRgb = borderRgb.getOrElse(base.borderRgb),
      ansi16 = nextAnsi
    )

final case class TerminalConfig(
    shell: String = "",
    scrollback: Int = 10000
):
  def resolvedShell: String =
    val trimmed = shell.trim
    if trimmed.nonEmpty then trimmed
    else sys.env.get("SHELL").map(_.trim).filter(_.nonEmpty).getOrElse("/bin/sh")

object DeckConfig:
  val DefaultFields: Vector[String] =
    Vector("os", "wm", "shell", "host", "cpu", "mem", "temp", "uptime")

final case class DeckConfig(
    enabled: Boolean = true,
    autoHideTui: Boolean = true,
    refreshMs: Int = 1000,
    opacity: Float = 0.86f,
    logoMode: LogoMode = LogoMode.Ascii,
    logoPath: String = "",
    fields: Vector[String] = DeckConfig.DefaultFields
)

final case class KeybindsConfig(
    reloadConfig: String = "Ctrl+Shift+R",
    toggleDeck: String = "Ctrl+Shift+D",
    copy: String = "Ctrl+Shift+C",
    paste: String = "Ctrl+Shift+V",
    fontIncrease: String = "Ctrl+Equal",
    fontDecrease: String = "Ctrl+Minus"
):
  def toShortcutOverrides: Map[ShortcutAction, String] = Map(
    ShortcutAction.ReloadConfig -> reloadConfig,
    ShortcutAction.ToggleDeck -> toggleDeck,
    ShortcutAction.Copy -> copy,
    ShortcutAction.Paste -> paste,
    ShortcutAction.FontIncrease -> fontIncrease,
    ShortcutAction.FontDecrease -> fontDecrease
  )

  def toShortcutRouter: ShortcutRouter =
    ShortcutRouter.fromConfig(toShortcutOverrides)

final case class Config(
    font: FontConfig = FontConfig(),
    window: WindowConfig = WindowConfig(),
    theme: ThemeConfig = ThemeConfig(),
    terminal: TerminalConfig = TerminalConfig(),
    deck: DeckConfig = DeckConfig(),
    keybinds: KeybindsConfig = KeybindsConfig()
):
  def resolvedTheme: Theme = theme.resolve

final case class ReloadResult(
    config: Config,
    fontChanged: Boolean,
    logoChanged: Boolean,
    deckLayoutChanged: Boolean
)

object Config:
  val Default: Config = Config()

  val MinOpacity: Double = 0.05
  val MaxOpacity: Double = 1.0
  val MinFontSize: Double = 6.0
  val MaxFontSize: Double = 72.0
  val MinRefreshMs: Long = 250L

  def defaultPath: String =
    val configHome = sys.env.get("XDG_CONFIG_HOME").map(_.trim).filter(_.nonEmpty)
    val base = configHome.getOrElse {
      val home = sys.env.getOrElse("HOME", ".")
      s"$home/.config"
    }
    s"$base/terma/config.toml"

  def loadOrDefault(path: String): Config =
    if path == null || path.trim.isEmpty then return Default
    val p = Paths.get(path)
    if !Files.exists(p) then return Default
    readFileUtf8(path).flatMap(fromToml) match
      case Right(cfg) => cfg
      case Left(err) =>
        System.err.println(s"[terma] Warning: failed to load config '$path': $err; using defaults")
        Default

  def reload(path: String, current: Config): Either[String, ReloadResult] =
    if path == null || path.trim.isEmpty then
      return Left("Config path is empty")
    val p = Paths.get(path)
    val parsedEither: Either[String, Config] =
      if !Files.exists(p) then Right(Default)
      else if Files.isDirectory(p) then Left(s"Config path '$path' is a directory")
      else readFileUtf8(path).flatMap(fromToml)

    parsedEither.map { parsed =>
      // Startup-only terminal fields stay pinned to `current`.
      val next = parsed.copy(terminal = current.terminal)
      val fontChanged = next.font != current.font
      val logoChanged =
        next.deck.logoMode != current.deck.logoMode ||
          next.deck.logoPath != current.deck.logoPath
      val deckLayoutChanged =
        next.deck.enabled != current.deck.enabled ||
          next.deck.autoHideTui != current.deck.autoHideTui ||
          logoChanged ||
          next.deck.fields != current.deck.fields
      ReloadResult(
        config = next,
        fontChanged = fontChanged,
        logoChanged = logoChanged,
        deckLayoutChanged = deckLayoutChanged
      )
    }

  def fromToml(content: String): Either[String, Config] =
    TomlParser.parse(content).flatMap(fromDocument)

  def clampBounds(cfg: Config): Config =
    val clampedFont = cfg.font.copy(
      size = math.max(MinFontSize.toFloat, math.min(MaxFontSize.toFloat, cfg.font.size))
    )
    val clampedWin = cfg.window.copy(
      opacity = math.max(MinOpacity.toFloat, math.min(MaxOpacity.toFloat, cfg.window.opacity)),
      paddingX = math.max(0, cfg.window.paddingX),
      paddingY = math.max(0, cfg.window.paddingY)
    )
    val clampedTerm = cfg.terminal.copy(
      scrollback = math.max(0, cfg.terminal.scrollback)
    )
    val clampedDeck = cfg.deck.copy(
      refreshMs = math.max(MinRefreshMs.toInt, cfg.deck.refreshMs),
      opacity = math.max(MinOpacity.toFloat, math.min(MaxOpacity.toFloat, cfg.deck.opacity))
    )
    cfg.copy(font = clampedFont, window = clampedWin, terminal = clampedTerm, deck = clampedDeck)

  private def fromDocument(doc: TomlDocument): Either[String, Config] =
    for
      font <- parseFont(doc.table("font"))
      window <- parseWindow(doc.table("window"))
      theme <- parseTheme(doc.table("theme"))
      terminal <- parseTerminal(doc.table("terminal"))
      deck <- parseDeck(doc.table("deck"))
      keybinds <- parseKeybinds(doc.table("keybinds"))
    yield Config(font, window, theme, terminal, deck, keybinds)

  private def parseFont(tbl: Map[String, TomlValue]): Either[String, FontConfig] =
    val d = Default.font
    for
      family <- getNonEmptyString(tbl, "font", "family", d.family)
      size <- getBoundedFloat(tbl, "font", "size", d.size, MinFontSize, MaxFontSize)
      ligatures <- getBool(tbl, "font", "ligatures", d.ligatures)
    yield FontConfig(family = family, size = size, ligatures = ligatures)

  private def parseWindow(tbl: Map[String, TomlValue]): Either[String, WindowConfig] =
    val d = Default.window
    for
      opacity <- getBoundedFloat(tbl, "window", "opacity", d.opacity, MinOpacity, MaxOpacity)
      paddingX <- getBoundedInt(tbl, "window", "padding_x", d.paddingX, 0, 10000)
      paddingY <- getBoundedInt(tbl, "window", "padding_y", d.paddingY, 0, 10000)
    yield WindowConfig(opacity = opacity, paddingX = paddingX, paddingY = paddingY)

  private def parseTheme(tbl: Map[String, TomlValue]): Either[String, ThemeConfig] =
    val d = Default.theme
    for
      presetRaw <- getNonEmptyString(tbl, "theme", "preset", d.preset)
      presetTheme <- Theme.findByName(presetRaw).toRight(s"Unknown theme.preset '$presetRaw'")
      bg <- getOptionalHex(tbl, "theme", "bg", "background")
      fg <- getOptionalHex(tbl, "theme", "fg", "foreground")
      cursor <- getOptionalHex(tbl, "theme", "cursor")
      accent <- getOptionalHex(tbl, "theme", "accent")
      border <- getOptionalHex(tbl, "theme", "border")
      ansi <- parseAnsiOverrides(tbl)
    yield ThemeConfig(
      preset = presetTheme.name,
      bgRgb = bg,
      fgRgb = fg,
      cursorRgb = cursor,
      accentRgb = accent,
      borderRgb = border,
      ansiOverrides = ansi
    )

  private def parseAnsiOverrides(tbl: Map[String, TomlValue]): Either[String, Map[Int, Int]] =
    val builder = Map.newBuilder[Int, Int]
    tbl.get("ansi").orElse(tbl.get("palette")) match
      case Some(TomlValue.Arr(items)) =>
        if items.length != 16 then
          return Left(s"theme.ansi must have exactly 16 entries (got ${items.length})")
        var i = 0
        while i < 16 do
          items(i) match
            case TomlValue.Str(s) =>
              Theme.parseHexColor(s) match
                case Right(rgb) => builder += (i -> rgb)
                case Left(err)  => return Left(s"theme.ansi[$i]: $err")
            case _ =>
              return Left(s"theme.ansi[$i] must be a hex color string")
          i += 1
      case Some(_) =>
        return Left("theme.ansi must be an array of 16 hex color strings")
      case None => ()

    var idx = 0
    while idx < 16 do
      val vOpt = tbl.get(s"ansi_$idx").orElse(tbl.get(s"color$idx"))
      vOpt match
        case Some(TomlValue.Str(s)) =>
          Theme.parseHexColor(s) match
            case Right(rgb) => builder += (idx -> rgb)
            case Left(err)  => return Left(s"theme.ansi_$idx: $err")
        case Some(_) =>
          return Left(s"theme.ansi_$idx must be a hex color string")
        case None => ()
      idx += 1

    Right(builder.result())

  private def parseTerminal(tbl: Map[String, TomlValue]): Either[String, TerminalConfig] =
    val d = Default.terminal
    for
      shell <- getString(tbl, "terminal", "shell", d.shell)
      scrollback <- getBoundedInt(tbl, "terminal", "scrollback", d.scrollback, 0, Int.MaxValue)
    yield TerminalConfig(shell = shell, scrollback = scrollback)

  private def parseDeck(tbl: Map[String, TomlValue]): Either[String, DeckConfig] =
    val d = Default.deck
    for
      enabled <- getBool(tbl, "deck", "enabled", d.enabled)
      autoHide <- getBool(tbl, "deck", "auto_hide_tui", d.autoHideTui)
      refreshMs <- getBoundedInt(tbl, "deck", "refresh_ms", d.refreshMs, MinRefreshMs.toInt, Int.MaxValue)
      opacity <- getBoundedFloat(tbl, "deck", "opacity", d.opacity, MinOpacity, MaxOpacity)
      logoModeStr <- getString(tbl, "deck", "logo_mode", "ascii")
      logoMode <- LogoMode.parse(logoModeStr)
      logoPath <- getString(tbl, "deck", "logo_path", d.logoPath)
      fields <- getStringArray(tbl, "deck", "fields", d.fields)
    yield DeckConfig(
      enabled = enabled,
      autoHideTui = autoHide,
      refreshMs = refreshMs,
      opacity = opacity,
      logoMode = logoMode,
      logoPath = logoPath,
      fields = fields
    )

  private def parseKeybinds(tbl: Map[String, TomlValue]): Either[String, KeybindsConfig] =
    val d = Default.keybinds
    for
      reloadCfg <- getValidKeybind(tbl, "reload_config", d.reloadConfig)
      toggleDeck <- getValidKeybind(tbl, "toggle_deck", d.toggleDeck)
      copy <- getValidKeybind(tbl, "copy", d.copy)
      paste <- getValidKeybind(tbl, "paste", d.paste)
      fontInc <- getValidKeybind(tbl, "font_increase", d.fontIncrease)
      fontDec <- getValidKeybind(tbl, "font_decrease", d.fontDecrease)
    yield KeybindsConfig(
      reloadConfig = reloadCfg,
      toggleDeck = toggleDeck,
      copy = copy,
      paste = paste,
      fontIncrease = fontInc,
      fontDecrease = fontDec
    )

  private def getString(
      tbl: Map[String, TomlValue],
      section: String,
      key: String,
      default: String
  ): Either[String, String] =
    tbl.get(key) match
      case None                   => Right(default)
      case Some(TomlValue.Str(s)) => Right(s)
      case Some(_)                => Left(s"$section.$key must be a string")

  private def getNonEmptyString(
      tbl: Map[String, TomlValue],
      section: String,
      key: String,
      default: String
  ): Either[String, String] =
    getString(tbl, section, key, default).flatMap { s =>
      if s.trim.isEmpty then Left(s"$section.$key must not be empty")
      else Right(s)
    }

  private def getBool(
      tbl: Map[String, TomlValue],
      section: String,
      key: String,
      default: Boolean
  ): Either[String, Boolean] =
    tbl.get(key) match
      case None                    => Right(default)
      case Some(TomlValue.Bool(b)) => Right(b)
      case Some(_)                 => Left(s"$section.$key must be a boolean")

  private def getBoundedFloat(
      tbl: Map[String, TomlValue],
      section: String,
      key: String,
      default: Float,
      min: Double,
      max: Double
  ): Either[String, Float] =
    tbl.get(key) match
      case None => Right(default)
      case Some(TomlValue.FloatVal(v)) =>
        if v.isNaN || v < min || v > max then
          Left(s"$section.$key must be between $min and $max (got $v)")
        else Right(v.toFloat)
      case Some(TomlValue.IntVal(v)) =>
        val d = v.toDouble
        if d < min || d > max then
          Left(s"$section.$key must be between $min and $max (got $v)")
        else Right(d.toFloat)
      case Some(_) =>
        Left(s"$section.$key must be a number")

  private def getBoundedInt(
      tbl: Map[String, TomlValue],
      section: String,
      key: String,
      default: Int,
      min: Int,
      max: Int
  ): Either[String, Int] =
    tbl.get(key) match
      case None => Right(default)
      case Some(TomlValue.IntVal(v)) =>
        if v < min.toLong || v > max.toLong then
          Left(s"$section.$key must be between $min and $max (got $v)")
        else Right(v.toInt)
      case Some(_) =>
        Left(s"$section.$key must be an integer")

  private def getStringArray(
      tbl: Map[String, TomlValue],
      section: String,
      key: String,
      default: Vector[String]
  ): Either[String, Vector[String]] =
    tbl.get(key) match
      case None => Right(default)
      case Some(TomlValue.Arr(items)) =>
        val builder = Vector.newBuilder[String]
        var i = 0
        while i < items.length do
          items(i) match
            case TomlValue.Str(s) => builder += s
            case _                => return Left(s"$section.$key[$i] must be a string")
          i += 1
        Right(builder.result())
      case Some(_) => Left(s"$section.$key must be an array of strings")

  private def getOptionalHex(
      tbl: Map[String, TomlValue],
      section: String,
      keys: String*
  ): Either[String, Option[Int]] =
    val found = keys.iterator.flatMap(k => tbl.get(k).map(v => (k, v))).toSeq.headOption
    found match
      case None => Right(None)
      case Some((k, TomlValue.Str(s))) =>
        Theme.parseHexColor(s).map(Some.apply).left.map(err => s"$section.$k: $err")
      case Some((k, _)) =>
        Left(s"$section.$k must be a '#RRGGBB' hex color string")

  private def getValidKeybind(
      tbl: Map[String, TomlValue],
      key: String,
      default: String
  ): Either[String, String] =
    getString(tbl, "keybinds", key, default).flatMap { spec =>
      if ShortcutRouter.parse(spec).isEmpty then
        Left(s"Invalid keybind for keybinds.$key: '$spec'")
      else Right(spec)
    }

  private def readFileUtf8(path: String): Either[String, String] =
    try
      val bytes = Files.readAllBytes(Paths.get(path))
      Right(new String(bytes, StandardCharsets.UTF_8))
    catch
      case e: Exception =>
        Left(Option(e.getMessage).getOrElse(e.getClass.getSimpleName))
