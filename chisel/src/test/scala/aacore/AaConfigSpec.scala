package aacore

import org.scalatest.funsuite.AnyFunSuite
import _root_.circt.stage.ChiselStage
import aacore.cfg.AaConfig
import aacore.top.AaCoreChisel

class AaConfigSpec extends AnyFunSuite {
  test("ARMv7-A and ARMv8.5-A elaborate cleanly") {
    assert(ChiselStage.emitSystemVerilog(new AaCoreChisel(AaConfig.armv7a)).contains("module AaCoreChisel"))
    assert(ChiselStage.emitSystemVerilog(new AaCoreChisel(AaConfig.armv85a)).contains("module AaCoreChisel"))
  }
  test("dual-barrier rejects illegal combinations") {
    assertThrows[IllegalArgumentException] { AaConfig(xlen = 32, extMmuV8 = true) }
    assertThrows[IllegalArgumentException] { AaConfig(l1dWays = 3, mshrs = 2) }
  }
}
