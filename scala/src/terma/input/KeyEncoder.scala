package terma.input

import java.nio.charset.StandardCharsets
import terma.vt.TerminalModes

/** SDL3 modifier bitmask constants mirroring `SDL_KMOD_*` in `/usr/include/SDL3/SDL_keycode.h`.
  *
  * `TermaEvent.mods` (`uint32_t`) in `native/include/terma_native.h` carries these exact bits
  * directly from `SDL_KeyboardEvent.mod` (zero translation required in `window.zig`).
  * Lock/mode bits (`Num`, `Caps`, `Scroll`, `Level5`, `Mode`) are ignored by shortcut matching
  * and xterm modifier parameter computation.
  */
object KeyMod:
  final val None: Int = 0x0000
  final val Lshift: Int = 0x0001
  final val Rshift: Int = 0x0002
  final val Level5: Int = 0x0004
  final val Lctrl: Int = 0x0040
  final val Rctrl: Int = 0x0080
  final val Lalt: Int = 0x0100
  final val Ralt: Int = 0x0200
  final val Lgui: Int = 0x0400
  final val Rgui: Int = 0x0800
  final val Num: Int = 0x1000
  final val Caps: Int = 0x2000
  final val Mode: Int = 0x4000
  final val Scroll: Int = 0x8000

  final val Shift: Int = Lshift | Rshift // 0x0003
  final val Ctrl: Int = Lctrl | Rctrl // 0x00C0
  final val Alt: Int = Lalt | Ralt // 0x0300
  final val Gui: Int = Lgui | Rgui // 0x0C00

/** SDL3 virtual keycode constants mirroring `SDLK_*` in `/usr/include/SDL3/SDL_keycode.h`. */
object SdlKey:
  final val Unknown: Int = 0x00000000
  final val Backspace: Int = 0x00000008
  final val Tab: Int = 0x00000009
  final val Return: Int = 0x0000000d
  final val Escape: Int = 0x0000001b
  final val Space: Int = 0x00000020
  final val Apostrophe: Int = 0x00000027
  final val Plus: Int = 0x0000002b
  final val Comma: Int = 0x0000002c
  final val Minus: Int = 0x0000002d
  final val Period: Int = 0x0000002e
  final val Slash: Int = 0x0000002f
  final val Zero: Int = 0x00000030
  final val Nine: Int = 0x00000039
  final val Semicolon: Int = 0x0000003b
  final val Equals: Int = 0x0000003d
  final val At: Int = 0x00000040
  final val LeftBracket: Int = 0x0000005b
  final val Backslash: Int = 0x0000005c
  final val RightBracket: Int = 0x0000005d
  final val Caret: Int = 0x0000005e
  final val Underscore: Int = 0x0000005f
  final val Grave: Int = 0x00000060
  final val A: Int = 0x00000061
  final val C: Int = 0x00000063
  final val D: Int = 0x00000064
  final val R: Int = 0x00000072
  final val V: Int = 0x00000076
  final val X: Int = 0x00000078
  final val Z: Int = 0x0000007a
  final val Delete: Int = 0x0000007f

  final val CapsLock: Int = 0x40000039
  final val F1: Int = 0x4000003a
  final val F2: Int = 0x4000003b
  final val F3: Int = 0x4000003c
  final val F4: Int = 0x4000003d
  final val F5: Int = 0x4000003e
  final val F6: Int = 0x4000003f
  final val F7: Int = 0x40000040
  final val F8: Int = 0x40000041
  final val F9: Int = 0x40000042
  final val F10: Int = 0x40000043
  final val F11: Int = 0x40000044
  final val F12: Int = 0x40000045
  final val ScrollLock: Int = 0x40000047
  final val Insert: Int = 0x40000049
  final val Home: Int = 0x4000004a
  final val PageUp: Int = 0x4000004b
  final val End: Int = 0x4000004d
  final val PageDown: Int = 0x4000004e
  final val Right: Int = 0x4000004f
  final val Left: Int = 0x40000050
  final val Down: Int = 0x40000051
  final val Up: Int = 0x40000052
  final val NumLockClear: Int = 0x40000053
  final val KpDivide: Int = 0x40000054
  final val KpMultiply: Int = 0x40000055
  final val KpMinus: Int = 0x40000056
  final val KpPlus: Int = 0x40000057
  final val KpEnter: Int = 0x40000058
  final val Kp1: Int = 0x40000059
  final val Kp2: Int = 0x4000005a
  final val Kp3: Int = 0x4000005b
  final val Kp4: Int = 0x4000005c
  final val Kp5: Int = 0x4000005d
  final val Kp6: Int = 0x4000005e
  final val Kp7: Int = 0x4000005f
  final val Kp8: Int = 0x40000060
  final val Kp9: Int = 0x40000061
  final val Kp0: Int = 0x40000062
  final val KpPeriod: Int = 0x40000063
  final val KpEquals: Int = 0x40000067

  final val Lctrl: Int = 0x400000e0
  final val Lshift: Int = 0x400000e1
  final val Lalt: Int = 0x400000e2
  final val Lgui: Int = 0x400000e3
  final val Rctrl: Int = 0x400000e4
  final val Rshift: Int = 0x400000e5
  final val Ralt: Int = 0x400000e6
  final val Rgui: Int = 0x400000e7

/** Encodes SDL3 key presses, SGR 1006 mouse events, and bracketed pastes to xterm byte sequences.
  *
  * Note for `window.zig` / host loop: plain unmodified printable characters are normally
  * delivered through `TERMA_EVENT_TEXT` (`SDL_EVENT_TEXT_INPUT`). Only dispatch non-text keys
  * (arrows, navigation, F1–F12, Enter/Tab/Backspace/Escape, keypad) or `Ctrl`/`Alt`-modified
  * keys to [[encodeKey]] when text input is active to avoid double-emitting characters.
  */
object KeyEncoder:
  private val Esc: Byte = 0x1b.toByte
  private val PasteStart: String = "\u001b[200~"
  private val PasteEnd: String = "\u001b[201~"

  /** Encodes an SDL3 keycode + `SDL_KMOD_*` bitmask under the active [[TerminalModes]]. */
  def encodeKey(sdlKey: Int, mods: Int, modes: TerminalModes): Array[Byte] =
    val hasShift = (mods & KeyMod.Shift) != 0
    val hasAlt = (mods & KeyMod.Alt) != 0
    val hasCtrl = (mods & KeyMod.Ctrl) != 0
    val modParam = xtermModParam(hasShift, hasAlt, hasCtrl)

    sdlKey match
      case SdlKey.Up    => encodeCursorKey('A', modParam, modes.appCursorKeys)
      case SdlKey.Down  => encodeCursorKey('B', modParam, modes.appCursorKeys)
      case SdlKey.Right => encodeCursorKey('C', modParam, modes.appCursorKeys)
      case SdlKey.Left  => encodeCursorKey('D', modParam, modes.appCursorKeys)
      case SdlKey.Home  => encodeCursorKey('H', modParam, modes.appCursorKeys)
      case SdlKey.End   => encodeCursorKey('F', modParam, modes.appCursorKeys)

      case SdlKey.Insert   => encodeTildeKey(2, modParam)
      case SdlKey.Delete   => encodeTildeKey(3, modParam)
      case SdlKey.PageUp   => encodeTildeKey(5, modParam)
      case SdlKey.PageDown => encodeTildeKey(6, modParam)

      case SdlKey.F1  => encodeSs3OrMod('P', modParam)
      case SdlKey.F2  => encodeSs3OrMod('Q', modParam)
      case SdlKey.F3  => encodeSs3OrMod('R', modParam)
      case SdlKey.F4  => encodeSs3OrMod('S', modParam)
      case SdlKey.F5  => encodeTildeKey(15, modParam)
      case SdlKey.F6  => encodeTildeKey(17, modParam)
      case SdlKey.F7  => encodeTildeKey(18, modParam)
      case SdlKey.F8  => encodeTildeKey(19, modParam)
      case SdlKey.F9  => encodeTildeKey(20, modParam)
      case SdlKey.F10 => encodeTildeKey(21, modParam)
      case SdlKey.F11 => encodeTildeKey(23, modParam)
      case SdlKey.F12 => encodeTildeKey(24, modParam)

      case SdlKey.Return =>
        withOptionalAlt('\r'.toByte, hasAlt)
      case SdlKey.Backspace =>
        val b: Byte = if hasCtrl then 0x08.toByte else 0x7f.toByte
        withOptionalAlt(b, hasAlt)
      case SdlKey.Tab =>
        if hasShift && !hasCtrl && !hasAlt then ascii("\u001b[Z")
        else withOptionalAlt('\t'.toByte, hasAlt)
      case SdlKey.Escape =>
        withOptionalAlt(Esc, hasAlt)

      case SdlKey.KpEnter | SdlKey.KpDivide | SdlKey.KpMultiply | SdlKey.KpMinus |
           SdlKey.KpPlus | SdlKey.KpEquals | SdlKey.KpPeriod |
           SdlKey.Kp0 | SdlKey.Kp1 | SdlKey.Kp2 | SdlKey.Kp3 | SdlKey.Kp4 |
           SdlKey.Kp5 | SdlKey.Kp6 | SdlKey.Kp7 | SdlKey.Kp8 | SdlKey.Kp9 =>
        encodeKeypad(sdlKey, mods, modParam, hasAlt, modes.appKeypad)

      case k if isModifierOnly(k) || k == SdlKey.Unknown =>
        Array.emptyByteArray

      case k if hasCtrl =>
        encodeCtrlChar(k) match
          case Some(b) => withOptionalAlt(b, hasAlt)
          case None    => Array.emptyByteArray

      case k if k >= 0x20 && k <= 0x7e =>
        val ch =
          if hasShift && k >= 'a'.toInt && k <= 'z'.toInt then (k - 32).toByte
          else k.toByte
        withOptionalAlt(ch, hasAlt)

      case _ =>
        Array.emptyByteArray

  /** Encodes an xterm SGR (`?1006`) mouse sequence (`CSI < Cb ; Cx ; Cy M/m`).
    *
    * Coordinates `col1` and `row1` are 1-indexed and clamped to at least `1`.
    */
  def encodeMouseSgr(
      button: Int,
      col1: Int,
      row1: Int,
      pressed: Boolean,
      mods: Int
  ): Array[Byte] =
    var cb = button
    if (mods & KeyMod.Shift) != 0 then cb |= 4
    if (mods & KeyMod.Alt) != 0 then cb |= 8
    if (mods & KeyMod.Ctrl) != 0 then cb |= 16
    val safeCol = if col1 < 1 then 1 else col1
    val safeRow = if row1 < 1 then 1 else row1
    val suffix = if pressed then 'M' else 'm'
    ascii(s"\u001b[<$cb;$safeCol;$safeRow$suffix")

  /** Encodes clipboard paste text as UTF-8, optionally wrapped in bracketed paste markers.
    *
    * When `bracketed` is true, any embedded `ESC [ 201 ~` terminator is iteratively stripped
    * so pasted content cannot prematurely terminate bracketed paste mode.
    */
  def encodePaste(text: String, bracketed: Boolean): Array[Byte] =
    val safeText = if text == null then "" else text
    if !bracketed then
      safeText.getBytes(StandardCharsets.UTF_8)
    else
      val sanitized = stripPasteEnd(safeText)
      (PasteStart + sanitized + PasteEnd).getBytes(StandardCharsets.UTF_8)

  private def stripPasteEnd(text: String): String =
    var cur = text
    while cur.contains(PasteEnd) do
      cur = cur.replace(PasteEnd, "")
    cur

  private inline def xtermModParam(shift: Boolean, alt: Boolean, ctrl: Boolean): Int =
    1 + (if shift then 1 else 0) + (if alt then 2 else 0) + (if ctrl then 4 else 0)

  private def encodeCursorKey(finalChar: Char, modParam: Int, appCursor: Boolean): Array[Byte] =
    if modParam > 1 then ascii(s"\u001b[1;$modParam$finalChar")
    else if appCursor then Array(Esc, 'O'.toByte, finalChar.toByte)
    else Array(Esc, '['.toByte, finalChar.toByte)

  private def encodeSs3OrMod(finalChar: Char, modParam: Int): Array[Byte] =
    if modParam > 1 then ascii(s"\u001b[1;$modParam$finalChar")
    else Array(Esc, 'O'.toByte, finalChar.toByte)

  private def encodeTildeKey(code: Int, modParam: Int): Array[Byte] =
    if modParam > 1 then ascii(s"\u001b[$code;$modParam~")
    else ascii(s"\u001b[$code~")

  private def encodeKeypad(
      sdlKey: Int,
      mods: Int,
      modParam: Int,
      hasAlt: Boolean,
      appKeypad: Boolean
  ): Array[Byte] =
    val useApp = appKeypad && (mods & KeyMod.Num) == 0 && modParam == 1
    if useApp then
      val ss3Char: Char = sdlKey match
        case SdlKey.KpEnter    => 'M'
        case SdlKey.KpDivide   => 'o'
        case SdlKey.KpMultiply => 'j'
        case SdlKey.KpMinus    => 'm'
        case SdlKey.KpPlus     => 'k'
        case SdlKey.KpEquals   => 'X'
        case SdlKey.KpPeriod   => 'n'
        case SdlKey.Kp0        => 'p'
        case SdlKey.Kp1        => 'q'
        case SdlKey.Kp2        => 'r'
        case SdlKey.Kp3        => 's'
        case SdlKey.Kp4        => 't'
        case SdlKey.Kp5        => 'u'
        case SdlKey.Kp6        => 'v'
        case SdlKey.Kp7        => 'w'
        case SdlKey.Kp8        => 'x'
        case SdlKey.Kp9        => 'y'
      Array(Esc, 'O'.toByte, ss3Char.toByte)
    else
      val b: Byte = sdlKey match
        case SdlKey.KpEnter    => '\r'.toByte
        case SdlKey.KpDivide   => '/'.toByte
        case SdlKey.KpMultiply => '*'.toByte
        case SdlKey.KpMinus    => '-'.toByte
        case SdlKey.KpPlus     => '+'.toByte
        case SdlKey.KpEquals   => '='.toByte
        case SdlKey.KpPeriod   => '.'.toByte
        case SdlKey.Kp0        => '0'.toByte
        case k                 => ('1'.toInt + (k - SdlKey.Kp1)).toByte
      withOptionalAlt(b, hasAlt)

  private def encodeCtrlChar(sdlKey: Int): Option[Byte] =
    if sdlKey >= 'a'.toInt && sdlKey <= 'z'.toInt then
      Some((sdlKey & 0x1f).toByte)
    else if sdlKey >= 'A'.toInt && sdlKey <= 'Z'.toInt then
      Some((sdlKey & 0x1f).toByte)
    else
      sdlKey match
        case SdlKey.Space | SdlKey.At | '2'          => Some(0x00.toByte)
        case SdlKey.LeftBracket | '3'                => Some(0x1b.toByte)
        case SdlKey.Backslash | '4'                  => Some(0x1c.toByte)
        case SdlKey.RightBracket | '5'               => Some(0x1d.toByte)
        case SdlKey.Caret | '6'                      => Some(0x1e.toByte)
        case SdlKey.Underscore | SdlKey.Slash | '7'  => Some(0x1f.toByte)
        case '8'                                     => Some(0x7f.toByte)
        case _                                       => None

  private def isModifierOnly(sdlKey: Int): Boolean =
    (sdlKey >= SdlKey.Lctrl && sdlKey <= SdlKey.Rgui) ||
      sdlKey == SdlKey.CapsLock ||
      sdlKey == SdlKey.NumLockClear ||
      sdlKey == SdlKey.ScrollLock

  private inline def withOptionalAlt(b: Byte, hasAlt: Boolean): Array[Byte] =
    if hasAlt then Array(Esc, b) else Array(b)

  private inline def ascii(s: String): Array[Byte] =
    s.getBytes(StandardCharsets.US_ASCII)
