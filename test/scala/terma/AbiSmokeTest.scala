//> using dep org.scalameta::munit::1.1.0

package terma

import scala.scalanative.unsafe.sizeof
import terma.ffi.*

class AbiSmokeTest extends munit.FunSuite:
  test("Zig static library links into Scala Native and matches 16-byte TermaCell ABI"):
    assertEquals(NativeApi.terma_abi_version(), 1)
    assertEquals(NativeApi.terma_cell_sizeof(), 16)

  test("Scala Native CStruct sizes match terma_native.h"):
    assertEquals(sizeof[TermaCell].toInt, 16)
    assertEquals(sizeof[TermaCursor].toInt, 16)
    assertEquals(sizeof[TermaDeckFrame].toInt, 56)
    assertEquals(sizeof[TermaTelemetry].toInt, 40)
    assertEquals(sizeof[TermaStaticSysInfo].toInt, 640)
    assertEquals(sizeof[TermaEvent].toInt, 56)
    assertEquals(sizeof[TermaMetrics].toInt, 20)
