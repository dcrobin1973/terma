package terma.vt

/** Actions emitted by [[VtParser]].
  *
  * For [[CsiDispatch]] and [[DcsHook]]:
  *   - `params` is backed by a reusable buffer owned by [[VtParser]]; only
  *     indices `0 until paramCount` are valid, and only for the duration of the
  *     callback. Callers retaining it must copy `params.slice(0, paramCount)`.
  *   - `subparamMask` has bit `i` set (`(subparamMask & (1 << i)) != 0`) when
  *     `params(i)` was preceded by `:` (is a colon subparameter).
  *   - `intermediates` packs collected private-prefix/intermediate bytes in
  *     big-endian order (so a single byte such as `'?'` equals `'?'.toInt`).
  */
enum VtAction:
  case Print(cp: Int)
  case Execute(byte: Int)
  case EscDispatch(intermediates: Int, finalByte: Int)
  case CsiDispatch(
      params: Array[Int],
      paramCount: Int,
      subparamMask: Int,
      intermediates: Int,
      finalByte: Int
  )
  case OscDispatch(cmd: Int, payload: String)
  case DcsHook(
      params: Array[Int],
      paramCount: Int,
      subparamMask: Int,
      intermediates: Int,
      finalByte: Int
  )
  case DcsPut(byte: Int)
  case DcsUnhook
