package terma.vt

import scala.scalanative.unsigned.UByte
import terma.ffi.TermaAbi
import terma.grid.ScreenBuffer

/** Mouse tracking protocol levels negotiated via DEC private modes (`?9`, `?1000`, `?1002`, `?1003`). */
enum MouseMode:
  case None
  case X10
  case Normal
  case ButtonEvent
  case AnyEvent

/** Cursor glyph shape controlled by `DECSCUSR` (`CSI Ps SP q`). */
enum CursorStyle:
  case Block
  case Bar
  case Underline

  def toAbiByte: UByte = this match
    case Block     => TermaAbi.CursorBlock
    case Bar       => TermaAbi.CursorBar
    case Underline => TermaAbi.CursorUnderline

/** Immutable snapshot of active terminal modes exposed to input encoding and rendering. */
final case class TerminalModes(
    appCursorKeys: Boolean = false,
    appKeypad: Boolean = false,
    autoWrap: Boolean = true,
    originMode: Boolean = false,
    bracketedPaste: Boolean = false,
    focusReporting: Boolean = false,
    mouseMode: MouseMode = MouseMode.None,
    mouseSgr: Boolean = false,
    cursorVisible: Boolean = true,
    cursorStyle: CursorStyle = CursorStyle.Block
)

/** Host callbacks invoked by [[VtEngine]] for out-of-band terminal events and replies. */
trait TerminalCallbacks:
  def onAltScreenChanged(active: Boolean): Unit = ()
  def onTitleChanged(title: String): Unit = ()
  def onClipboardWrite(text: String): Unit = ()
  def onBell(): Unit = ()
  def onPtyReply(bytes: Array[Byte]): Unit = ()

object TerminalCallbacks:
  val Noop: TerminalCallbacks = new TerminalCallbacks {}

/** Core terminal emulator contract connecting raw PTY byte streams to [[ScreenBuffer]]. */
trait VtEngine:
  def feed(bytes: Array[Byte], len: Int): Unit
  def resize(cols: Int, rows: Int): Unit
  def screen: ScreenBuffer
  def modes: TerminalModes
  def isAltScreen: Boolean
  def isSyncOutputActive(nowMs: Long): Boolean
