package aacore.cfg

/// Parameterized ARMv7-A / AArch64 core configuration with Dual-Barrier checks.
case class AaConfig(
  xlen: Int = 64,
  issueWidth: Int = 2,
  l1dWays: Int = 4,
  mshrs: Int = 2,
  busTimeoutCycles: Int = 64,
  extFpNeon: Boolean = true,
  extLse: Boolean = true,
  extCrcCrypto: Boolean = true,
  extPac: Boolean = true,
  extBti: Boolean = true,
  extDit: Boolean = true,
  extMmuV8: Boolean = true,
  secdedEcc: Boolean = true,
  customSlots: Int = 3
) {
  require(xlen == 32 || xlen == 64, s"Invalid xlen=$xlen")
  require(issueWidth == 1 || issueWidth == 2, s"Invalid issueWidth=$issueWidth")
  require(l1dWays >= mshrs && (l1dWays & (l1dWays - 1)) == 0, s"l1dWays must be pow2 >= mshrs")
  require(!(extMmuV8 && xlen == 32), "VMSAv8 4-level PTW requires AArch64 (xlen=64)")
  require(customSlots >= 0 && customSlots <= 3, s"customSlots=$customSlots out of range")
}

object AaConfig {
  def armv7a: AaConfig = AaConfig(xlen = 32, issueWidth = 1, extPac = false, extBti = false, extMmuV8 = false)
  def armv85a: AaConfig = AaConfig(xlen = 64, issueWidth = 2)
}
