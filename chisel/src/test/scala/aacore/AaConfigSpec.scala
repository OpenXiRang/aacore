package aacore

import org.scalatest.funsuite.AnyFunSuite
import _root_.circt.stage.ChiselStage
import aacore.cfg.{CoreTier, AaConfig}
import aacore.top.{AaCoreChisel, AaCoreTile}

class AaConfigSpec extends AnyFunSuite {
  test("presets and composed tiers elaborate cleanly") {
    assert(ChiselStage.emitSystemVerilog(new AaCoreChisel(AaConfig.armv7a)).contains("module AaCoreChisel"))
    assert(ChiselStage.emitSystemVerilog(new AaCoreChisel(AaConfig.armv85a)).contains("module AaCoreChisel"))
    val tiny = AaConfig.WithTier(CoreTier.Tiny)(AaConfig())
    val huge = (AaConfig.WithTier(CoreTier.Huge) ++ AaConfig.WithTargetMhz(1000))(AaConfig())
    assert(huge.tier == CoreTier.Huge && huge.l1dWays == 8 && huge.mshrs == 4 && huge.pipeCuts)
    assert(ChiselStage.emitSystemVerilog(new AaCoreChisel(huge)).contains("module AaCoreChisel"))
    assert(ChiselStage.emitSystemVerilog(new AaCoreTile(tiny)).contains("module AaCoreTile"))
    assert(ChiselStage.emitSystemVerilog(new AaCoreTile(AaConfig.armv85a)).contains("module AaCoreTile"))
    assert(ChiselStage.emitSystemVerilog(new AaCoreTile(huge)).contains("module AaCoreTile"))
  }
  test("dual-barrier rejects illegal tier and frequency combinations") {
    assertThrows[IllegalArgumentException] { AaConfig(xlen = 32, extMmuV8 = true) }
    assertThrows[IllegalArgumentException] { AaConfig(tier = CoreTier.Tiny, issueWidth = 2) }
    assertThrows[IllegalArgumentException] { AaConfig(targetMhz = 400, pipeCuts = false) }
  }
}
