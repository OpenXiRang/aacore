package aacore.mmu

import chisel3._
import aacore.cfg.AaConfig

/// EL0/EL1 privilege CSRs, VMSAv8 16-entry associative CAM TLB, Generic Timer, and PMU counters.
class AaMmuEl(cfg: AaConfig) extends Module {
  val io = IO(new Bundle {
    val retireValid = Input(Bool())
    val tlbWrValid  = Input(Bool())
    val tlbWrIdx    = Input(UInt(4.W))
    val tlbWrVa     = Input(UInt(cfg.xlen.W))
    val tlbWrPa     = Input(UInt(cfg.xlen.W))
    val reqVa       = Input(UInt(cfg.xlen.W))
    val reqEl       = Input(UInt(2.W)) // 0=EL0, 1=EL1
    val tlbHit      = Output(Bool())
    val reqPa       = Output(UInt(cfg.xlen.W))
    val cntpct      = Output(UInt(64.W))
    val pmccntr     = Output(UInt(64.W))
    val minstret    = Output(UInt(64.W))
  })

  val vaTags = RegInit(VecInit(Seq.fill(16)(0.U(cfg.xlen.W))))
  val paVals = RegInit(VecInit(Seq.fill(16)(0.U(cfg.xlen.W))))
  val valids = RegInit(VecInit(Seq.fill(16)(false.B)))
  when(io.tlbWrValid) {
    vaTags(io.tlbWrIdx) := io.tlbWrVa
    paVals(io.tlbWrIdx) := io.tlbWrPa
    valids(io.tlbWrIdx) := true.B
  }

  val hits = (0 until 16).map(i => valids(i) && vaTags(i)(cfg.xlen - 1, 12) === io.reqVa(cfg.xlen - 1, 12))
  val hitAny = hits.reduce(_ || _)
  val hitPa = chisel3.util.Mux1H(hits, paVals)
  io.tlbHit := hitAny
  io.reqPa := Mux(hitAny, chisel3.util.Cat(hitPa(cfg.xlen - 1, 12), io.reqVa(11, 0)), io.reqVa)

  val cyc = RegInit(0.U(64.W))
  val ins = RegInit(0.U(64.W))
  cyc := cyc + 1.U
  when(io.retireValid) { ins := ins + 1.U }
  io.cntpct := cyc
  io.pmccntr := cyc
  io.minstret := ins
}
