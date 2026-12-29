package aacore.hyp

import chisel3._
import aacore.cfg.AaConfig

/// ARMv8-A EL2 2-stage Hyp MMU (VTTBR_EL2 / HCR_EL2 / ESR_EL2).
class AaHypMmu(val cfg: AaConfig) extends Module {
  val io = IO(new Bundle {
    val virtEn     = Input(Bool())
    val vttbrEl2     = Input(UInt(64.W))
    val hcrEl2     = Input(UInt(64.W))
    val s2WrValid  = Input(Bool())
    val s2WrIdx    = Input(UInt(2.W))
    val s2WrGpa    = Input(UInt(32.W))
    val s2WrHpa    = Input(UInt(32.W))
    val s2WrPerm   = Input(Bool())
    val hfence     = Input(Bool())
    val reqValid   = Input(Bool())
    val reqGpa     = Input(UInt(32.W))
    val respHit    = Output(Bool())
    val respHpa    = Output(UInt(32.W))
    val guestFault = Output(Bool())
    val faultStage = Output(UInt(2.W)) // 0=none, 2=stage-2 guest fault
  })

  val vldR  = RegInit(VecInit(Seq.fill(4)(false.B)))
  val gpaR  = RegInit(VecInit(Seq.fill(4)(0.U(20.W))))
  val hpaR  = RegInit(VecInit(Seq.fill(4)(0.U(20.W))))
  val permR = RegInit(VecInit(Seq.fill(4)(false.B)))

  when(io.hfence) {
    for (i <- 0 until 4) { vldR(i) := false.B }
  }.elsewhen(io.s2WrValid) {
    vldR(io.s2WrIdx)  := true.B
    gpaR(io.s2WrIdx)  := io.s2WrGpa(31, 12)
    hpaR(io.s2WrIdx)  := io.s2WrHpa(31, 12)
    permR(io.s2WrIdx) := io.s2WrPerm
  }

  val reqVpn = io.reqGpa(31, 12)
  var hit    = false.B
  var hitPpn = 0.U(20.W)
  var hitOk  = false.B
  for (i <- 0 until 4) {
    val m = vldR(i) && (gpaR(i) === reqVpn)
    hit    = hit || m
    hitPpn = Mux(m, hpaR(i), hitPpn)
    hitOk  = Mux(m, permR(i), hitOk)
  }

  val fault = io.virtEn && io.reqValid && (!hit || !hitOk)
  io.respHit    := Mux(io.virtEn, hit && hitOk, true.B)
  io.respHpa    := Mux(io.virtEn && hit, chisel3.util.Cat(hitPpn, io.reqGpa(11, 0)), io.reqGpa)
  io.guestFault := fault
  io.faultStage := Mux(fault, 2.U, 0.U)
}
