package aacore.bpu

import chisel3._
import chisel3.util._
import aacore.cfg.AaConfig

/// Branch predictor with 2-bit BHT, BTB, and 8-entry return address stack.
class AaBpu(cfg: AaConfig) extends Module {
  val io = IO(new Bundle {
    val fetchPc   = Input(UInt(cfg.xlen.W))
    val predTaken = Output(Bool())
    val predTgt   = Output(UInt(cfg.xlen.W))
    val updValid  = Input(Bool())
    val updPc     = Input(UInt(cfg.xlen.W))
    val updTaken  = Input(Bool())
    val updTgt    = Input(UInt(cfg.xlen.W))
    val rasPush   = Input(Bool())
    val rasPop    = Input(Bool())
    val rasAddr   = Input(UInt(cfg.xlen.W))
  })

  val bht = RegInit(VecInit(Seq.fill(16)(1.U(2.W))))
  val btbTag = RegInit(VecInit(Seq.fill(16)(0.U(16.W))))
  val btbTgt = RegInit(VecInit(Seq.fill(16)(0.U(cfg.xlen.W))))
  val ghr = RegInit(0.U(4.W))
  val ras = RegInit(VecInit(Seq.fill(8)(0.U(cfg.xlen.W))))
  val sp = RegInit(0.U(3.W))

  val fi = io.fetchPc(5, 2) ^ ghr
  val hit = btbTag(fi) === io.fetchPc(21, 6)
  io.predTaken := hit && bht(fi)(1)
  io.predTgt := Mux(hit, btbTgt(fi), io.fetchPc + 4.U)

  val ui = io.updPc(5, 2) ^ ghr
  when(io.updValid) {
    ghr := Cat(ghr(2, 0), io.updTaken)
    btbTag(ui) := io.updPc(21, 6)
    btbTgt(ui) := io.updTgt
    when(io.updTaken && bht(ui) =/= 3.U) { bht(ui) := bht(ui) + 1.U }
    when(!io.updTaken && bht(ui) =/= 0.U) { bht(ui) := bht(ui) - 1.U }
  }
  when(io.rasPush) { ras(sp) := io.rasAddr; sp := sp + 1.U }
  .elsewhen(io.rasPop) { sp := sp - 1.U }
}
