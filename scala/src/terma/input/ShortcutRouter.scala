package terma.input

/** Host-level keyboard shortcut actions intercepted before PTY key encoding. */
enum ShortcutAction:
  case ToggleDeck
  case ReloadConfig
  case Copy
  case Paste
  case FontIncrease
  case FontDecrease
  case ScrollPageUp
  case ScrollPageDown

/** Normalized shortcut binding storing an SDL3 keycode and collapsed `KeyMod` mask. */
final case class ShortcutBinding(sdlKey: Int, modMask: Int)

/** Matches SDL3 key events against configured [[ShortcutAction]] bindings. */
final class ShortcutRouter(val bindings: Map[ShortcutBinding, ShortcutAction]):
  def matchKey(sdlKey: Int, mods: Int): Option[ShortcutAction] =
    val key = ShortcutRouter.normalizeKey(sdlKey)
    val modMask = ShortcutRouter.normalizeMods(mods)
    bindings.get(ShortcutBinding(key, modMask))

object ShortcutRouter:
  val defaultBindings: Map[ShortcutBinding, ShortcutAction] = Map(
    ShortcutBinding(SdlKey.D, KeyMod.Ctrl | KeyMod.Shift) -> ShortcutAction.ToggleDeck,
    ShortcutBinding(SdlKey.R, KeyMod.Ctrl | KeyMod.Shift) -> ShortcutAction.ReloadConfig,
    ShortcutBinding(SdlKey.C, KeyMod.Ctrl | KeyMod.Shift) -> ShortcutAction.Copy,
    ShortcutBinding(SdlKey.V, KeyMod.Ctrl | KeyMod.Shift) -> ShortcutAction.Paste,
    ShortcutBinding(SdlKey.Equals, KeyMod.Ctrl) -> ShortcutAction.FontIncrease,
    ShortcutBinding(SdlKey.Equals, KeyMod.Ctrl | KeyMod.Shift) -> ShortcutAction.FontIncrease,
    ShortcutBinding(SdlKey.Plus, KeyMod.Ctrl) -> ShortcutAction.FontIncrease,
    ShortcutBinding(SdlKey.Minus, KeyMod.Ctrl) -> ShortcutAction.FontDecrease,
    ShortcutBinding(SdlKey.PageUp, KeyMod.Shift) -> ShortcutAction.ScrollPageUp,
    ShortcutBinding(SdlKey.PageDown, KeyMod.Shift) -> ShortcutAction.ScrollPageDown
  )

  val Default: ShortcutRouter = new ShortcutRouter(defaultBindings)

  def matchKey(sdlKey: Int, mods: Int): Option[ShortcutAction] =
    Default.matchKey(sdlKey, mods)

  /** Parses shortcut strings such as `"Ctrl+Shift+D"`, `"Ctrl+Equal"`, or `"Shift+PageUp"`. */
  def parse(spec: String): Option[ShortcutBinding] =
    if spec == null then return None
    val trimmed = spec.trim
    if trimmed.isEmpty then return None

    val parts = trimmed.split("\\+", -1)
    var modMask = 0
    var keyOpt: Option[Int] = None
    var i = 0
    while i < parts.length do
      val token = asciiLower(parts(i).trim)
      if token.isEmpty then return None
      modifierBit(token) match
        case Some(bit) =>
          modMask |= bit
        case None =>
          if keyOpt.isDefined then return None
          parseKeyToken(token) match
            case Some(k) => keyOpt = Some(k)
            case None    => return None
      i += 1

    keyOpt.map(k => ShortcutBinding(normalizeKey(k), normalizeMods(modMask)))

  /** Builds a router from defaults, replacing any action present in `overrides` whose spec parses. */
  def fromConfig(overrides: Map[ShortcutAction, String]): ShortcutRouter =
    var table = defaultBindings
    val parsedOverrides = overrides.flatMap { case (action, spec) =>
      parse(spec).map(binding => action -> binding)
    }
    val overriddenActions = parsedOverrides.keySet
    table = table.filterNot { case (_, action) => overriddenActions.contains(action) }
    parsedOverrides.foreach { case (action, binding) =>
      table = table + (binding -> action)
    }
    // Preserve Ctrl+Shift+= (Ctrl++) and Ctrl+Plus aliases when FontIncrease is bound to Ctrl+Equal.
    parsedOverrides.get(ShortcutAction.FontIncrease).foreach { binding =>
      if binding == ShortcutBinding(SdlKey.Equals, KeyMod.Ctrl) then
        val aliases = List(
          ShortcutBinding(SdlKey.Equals, KeyMod.Ctrl | KeyMod.Shift),
          ShortcutBinding(SdlKey.Plus, KeyMod.Ctrl)
        )
        aliases.foreach { alias =>
          if !table.contains(alias) then
            table = table + (alias -> ShortcutAction.FontIncrease)
        }
    }
    new ShortcutRouter(table)

  /** Collapses left/right modifier pairs and strips lock/level bits (`Num`, `Caps`, `Scroll`, `Level5`, `Mode`). */
  def normalizeMods(mods: Int): Int =
    var m = 0
    if (mods & KeyMod.Ctrl) != 0 then m |= KeyMod.Ctrl
    if (mods & KeyMod.Shift) != 0 then m |= KeyMod.Shift
    if (mods & KeyMod.Alt) != 0 then m |= KeyMod.Alt
    if (mods & KeyMod.Gui) != 0 then m |= KeyMod.Gui
    m

  /** Normalizes ASCII uppercase letters to SDL3's lowercase `SDLK_*` keycode convention. */
  def normalizeKey(sdlKey: Int): Int =
    if sdlKey >= 'A'.toInt && sdlKey <= 'Z'.toInt then sdlKey + 32
    else sdlKey

  private def asciiLower(s: String): String =
    val len = s.length
    var i = 0
    while i < len do
      val ch = s.charAt(i)
      if ch >= 'A' && ch <= 'Z' then
        val sb = new java.lang.StringBuilder(len)
        sb.append(s, 0, i)
        var j = i
        while j < len do
          val c = s.charAt(j)
          sb.append(if c >= 'A' && c <= 'Z' then (c + 32).toChar else c)
          j += 1
        return sb.toString
      i += 1
    s

  private def modifierBit(token: String): Option[Int] = token match
    case "ctrl" | "control"                   => Some(KeyMod.Ctrl)
    case "shift"                              => Some(KeyMod.Shift)
    case "alt" | "opt" | "option"             => Some(KeyMod.Alt)
    case "super" | "meta" | "gui" | "cmd" | "win" => Some(KeyMod.Gui)
    case _                                    => None

  private def parseKeyToken(token: String): Option[Int] =
    if token.length == 1 then
      val ch = token.charAt(0)
      if (ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9') then Some(ch.toInt)
      else
        ch match
          case '='  => Some(SdlKey.Equals)
          case '-'  => Some(SdlKey.Minus)
          case '_'  => Some(SdlKey.Underscore)
          case ','  => Some(SdlKey.Comma)
          case '.'  => Some(SdlKey.Period)
          case '/'  => Some(SdlKey.Slash)
          case '\\' => Some(SdlKey.Backslash)
          case ';'  => Some(SdlKey.Semicolon)
          case '\'' => Some(SdlKey.Apostrophe)
          case '`'  => Some(SdlKey.Grave)
          case '['  => Some(SdlKey.LeftBracket)
          case ']'  => Some(SdlKey.RightBracket)
          case _    => None
    else
      token match
        case "equal" | "equals"                => Some(SdlKey.Equals)
        case "plus"                            => Some(SdlKey.Plus)
        case "minus" | "hyphen"                => Some(SdlKey.Minus)
        case "underscore"                      => Some(SdlKey.Underscore)
        case "pageup" | "page_up" | "pgup" | "prior" => Some(SdlKey.PageUp)
        case "pagedown" | "page_down" | "pgdn" | "next" => Some(SdlKey.PageDown)
        case "home"                            => Some(SdlKey.Home)
        case "end"                             => Some(SdlKey.End)
        case "up"                              => Some(SdlKey.Up)
        case "down"                            => Some(SdlKey.Down)
        case "left"                            => Some(SdlKey.Left)
        case "right"                           => Some(SdlKey.Right)
        case "enter" | "return"                => Some(SdlKey.Return)
        case "escape" | "esc"                  => Some(SdlKey.Escape)
        case "tab"                             => Some(SdlKey.Tab)
        case "space"                           => Some(SdlKey.Space)
        case "backspace"                       => Some(SdlKey.Backspace)
        case "delete" | "del"                  => Some(SdlKey.Delete)
        case "insert" | "ins"                  => Some(SdlKey.Insert)
        case "comma"                           => Some(SdlKey.Comma)
        case "period" | "dot"                  => Some(SdlKey.Period)
        case "slash"                           => Some(SdlKey.Slash)
        case "backslash"                       => Some(SdlKey.Backslash)
        case "semicolon"                       => Some(SdlKey.Semicolon)
        case "apostrophe" | "quote"            => Some(SdlKey.Apostrophe)
        case "grave" | "backtick"              => Some(SdlKey.Grave)
        case "leftbracket"                     => Some(SdlKey.LeftBracket)
        case "rightbracket"                    => Some(SdlKey.RightBracket)
        case "kp_plus" | "numpad_plus"         => Some(SdlKey.KpPlus)
        case "kp_minus" | "numpad_minus"       => Some(SdlKey.KpMinus)
        case "kp_0"                            => Some(SdlKey.Kp0)
        case "kp_1"                            => Some(SdlKey.Kp1)
        case "kp_2"                            => Some(SdlKey.Kp2)
        case "kp_3"                            => Some(SdlKey.Kp3)
        case "kp_4"                            => Some(SdlKey.Kp4)
        case "kp_5"                            => Some(SdlKey.Kp5)
        case "kp_6"                            => Some(SdlKey.Kp6)
        case "kp_7"                            => Some(SdlKey.Kp7)
        case "kp_8"                            => Some(SdlKey.Kp8)
        case "kp_9"                            => Some(SdlKey.Kp9)
        case "f1"                              => Some(SdlKey.F1)
        case "f2"                              => Some(SdlKey.F2)
        case "f3"                              => Some(SdlKey.F3)
        case "f4"                              => Some(SdlKey.F4)
        case "f5"                              => Some(SdlKey.F5)
        case "f6"                              => Some(SdlKey.F6)
        case "f7"                              => Some(SdlKey.F7)
        case "f8"                              => Some(SdlKey.F8)
        case "f9"                              => Some(SdlKey.F9)
        case "f10"                             => Some(SdlKey.F10)
        case "f11"                             => Some(SdlKey.F11)
        case "f12"                             => Some(SdlKey.F12)
        case _                                 => None
