package terma.ffi

import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*

type Bytes32 = CArray[CChar, Nat.Digit2[Nat._3, Nat._2]]
type Bytes128 = CArray[CChar, Nat.Digit3[Nat._1, Nat._2, Nat._8]]

/** Flat 16-byte cell struct mirroring `TermaCell` in `terma_native.h`. */
type TermaCell = CStruct4[
  CUnsignedInt, // codepoint
  CUnsignedInt, // fg_rgba
  CUnsignedInt, // bg_rgba
  CUnsignedInt  // flags
]

/** Cursor descriptor mirroring `TermaCursor` in `terma_native.h`. */
type TermaCursor = CStruct5[
  CInt,          // row
  CInt,          // col
  CUnsignedInt,  // rgba
  CUnsignedChar, // style (0=block, 1=bar, 2=underline)
  CUnsignedChar  // visible
]

/** Deck frame descriptor mirroring `TermaDeckFrame` in `terma_native.h`. */
type TermaDeckFrame = CStruct12[
  CUnsignedChar,  // visible
  CInt,           // height_px
  CUnsignedInt,   // bg_rgba
  CUnsignedInt,   // border_rgba
  Ptr[TermaCell], // cells
  CInt,           // rows
  CInt,           // cols
  CUnsignedInt,   // logo_tex_id
  CInt,           // logo_x
  CInt,           // logo_y
  CInt,           // logo_w
  CInt            // logo_h
]

/** Telemetry sample mirroring `TermaTelemetry` in `terma_native.h`. */
type TermaTelemetry = CStruct5[
  CFloat,            // cpu_percent
  CUnsignedLongLong, // mem_used_bytes
  CUnsignedLongLong, // mem_total_bytes
  CFloat,            // temp_celsius
  CUnsignedLongLong  // uptime_seconds
]

/** Static system info mirroring `TermaStaticSysInfo` in `terma_native.h`. */
type TermaStaticSysInfo = CStruct5[
  Bytes128, // os_name
  Bytes128, // host_name
  Bytes128, // kernel
  Bytes128, // wm_name
  Bytes128  // shell_name
]

/** Input/window/PTY event mirroring `TermaEvent` in `terma_native.h`. */
type TermaEvent = CStruct7[
  CUnsignedChar, // kind
  CInt,          // a
  CInt,          // b
  CInt,          // c
  CUnsignedInt,  // mods
  Bytes32,       // text
  CUnsignedChar  // text_len
]

/** Window and glyph cell metrics mirroring `TermaMetrics` in `terma_native.h`. */
type TermaMetrics = CStruct5[
  CInt,  // cell_w
  CInt,  // cell_h
  CInt,  // win_w
  CInt,  // win_h
  CFloat // dpi_scale
]

object TermaAbi:
  val AbiVersion: Int = 1

  val FlagBold: UInt = 1.toUInt << 0
  val FlagItalic: UInt = 1.toUInt << 1
  val FlagUnderline: UInt = 1.toUInt << 2
  val FlagStrike: UInt = 1.toUInt << 3
  val FlagInverse: UInt = 1.toUInt << 4
  val FlagWideLead: UInt = 1.toUInt << 5
  val FlagWideTail: UInt = 1.toUInt << 6
  val FlagSelected: UInt = 1.toUInt << 7
  val FlagDim: UInt = 1.toUInt << 8

  val CursorBlock: UByte = 0.toUByte
  val CursorBar: UByte = 1.toUByte
  val CursorUnderline: UByte = 2.toUByte

  val EventNone: UByte = 0.toUByte
  val EventQuit: UByte = 1.toUByte
  val EventKey: UByte = 2.toUByte
  val EventText: UByte = 3.toUByte
  val EventMouseDown: UByte = 4.toUByte
  val EventMouseUp: UByte = 5.toUByte
  val EventMouseMove: UByte = 6.toUByte
  val EventMouseWheel: UByte = 7.toUByte
  val EventResize: UByte = 8.toUByte
  val EventFocus: UByte = 9.toUByte
  val EventPtyReadable: UByte = 10.toUByte

@extern
object NativeApi:
  def terma_abi_version(): CInt = extern
  def terma_cell_sizeof(): CInt = extern

  def terma_set_app_id(app_id: CString): Unit = extern
  def terma_init(
      font_family: CString,
      font_size: CFloat,
      ligatures: CUnsignedChar,
      win_w: CInt,
      win_h: CInt
  ): CInt = extern
  def terma_shutdown(): Unit = extern

  def terma_pty_spawn(
      shell: CString,
      cols: CUnsignedShort,
      rows: CUnsignedShort
  ): CInt = extern
  def terma_pty_spawn_argv(
      argv: Ptr[CString],
      argc: CInt,
      cols: CUnsignedShort,
      rows: CUnsignedShort
  ): CInt = extern
  def terma_pty_read(buf: Ptr[CUnsignedChar], cap: CSize): CSSize = extern
  def terma_pty_write(buf: Ptr[CUnsignedChar], len: CSize): CSSize = extern
  def terma_pty_resize(
      cols: CUnsignedShort,
      rows: CUnsignedShort,
      px_w: CUnsignedShort,
      px_h: CUnsignedShort
  ): CInt = extern
  def terma_pty_is_alive(): CUnsignedChar = extern
  def terma_pty_close(): Unit = extern

  def terma_wait_events(
      timeout_ms: CInt,
      out_events: Ptr[TermaEvent],
      cap: CInt
  ): CInt = extern
  def terma_render_frame(
      shell_cells: Ptr[TermaCell],
      rows: CInt,
      cols: CInt,
      shell_bg_rgba: CUnsignedInt,
      cursor: Ptr[TermaCursor],
      deck_frame: Ptr[TermaDeckFrame]
  ): Unit = extern
  def terma_load_logo_image(path: CString): CUnsignedInt = extern
  def terma_unload_logo_image(tex_id: CUnsignedInt): Unit = extern
  def terma_reload_font(
      font_family: CString,
      font_size: CFloat,
      ligatures: CUnsignedChar
  ): CInt = extern
  def terma_set_padding(pad_x: CInt, pad_y: CInt): Unit = extern

  def terma_poll_telemetry(out_stats: Ptr[TermaTelemetry]): CInt = extern
  def terma_get_static_sysinfo(out_info: Ptr[TermaStaticSysInfo]): CInt = extern
  def terma_get_active_shell(buf: CString, cap: CSize): CInt = extern
  def terma_clipboard_get(buf: CString, cap: CSize): CInt = extern
  def terma_clipboard_set(text: CString): CInt = extern
  def terma_set_window_title(title: CString): Unit = extern
  def terma_get_metrics(out_metrics: Ptr[TermaMetrics]): CInt = extern
