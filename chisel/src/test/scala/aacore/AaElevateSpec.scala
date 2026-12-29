package aacore

import org.scalatest.flatspec.AnyFlatSpec
import aacore.cfg.AaConfig

class AaElevateSpec extends AnyFlatSpec {
  "AaConfig" should "accept 4-wide OoO, 256-bit vector, 4x4 matrix, and Hypervisor" in {
    val cfg = AaConfig(issueWidth = 4, oooRobEntries = 32, vlen = 256, matrixTile = 4, extHypervisor = true)
    assert(cfg.issueWidth == 4)
    assert(cfg.oooRobEntries == 32)
    assert(cfg.vlen == 256)
    assert(cfg.matrixTile == 4)
    assert(cfg.extHypervisor)
  }

  it should "reject non-power-of-2 ROB size or invalid issueWidth/vlen" in {
    assertThrows[IllegalArgumentException](AaConfig(oooRobEntries = 12))
    assertThrows[IllegalArgumentException](AaConfig(issueWidth = 5))
    assertThrows[IllegalArgumentException](AaConfig(vlen = 192))
    assertThrows[IllegalArgumentException](AaConfig(matrixTile = 3))
  }
}
