package aacore.exu

import chisel3._
import chisel3.util._
import aacore.cfg.AaConfig

/// AArch64/A32 ALU, LSE atomic tag, PAC/BTI CFI, and PSTATE.DIT constant-time execution unit.
class AaExuPacDit(cfg: AaConfig) extends Module {
  val io = IO(new Bundle {
    val start    = Input(Bool())
    val op       = Input(UInt(4.W)) // 0=add,1=sub,2=and,3=orr,4=eor,5=mul,6=udiv,7=cas_lse,8=crc32
    val a        = Input(UInt(cfg.xlen.W))
    val b        = Input(UInt(cfg.xlen.W))
    val ditMode  = Input(Bool())
    val isAut    = Input(Bool())
    val pacKey   = Input(UInt(cfg.xlen.W))
    val pacOk    = Input(Bool())
    val isBrInd  = Input(Bool())
    val isBti    = Input(Bool())
    val busy     = Output(Bool())
    val done     = Output(Bool())
    val result   = Output(UInt(cfg.xlen.W))
    val cfiTrap  = Output(Bool())
    val btype    = Output(UInt(2.W))
  })

  val w = cfg.xlen
  val btypeR = RegInit(0.U(2.W))
  val divBusy = RegInit(false.B)
  val divCnt = RegInit(0.U(4.W))
  val divDit = RegInit(false.B)
  val divQuo = RegInit(0.U(w.W))
  val divDen = RegInit(0.U(w.W))
  val doneR = RegInit(false.B)
  val resR = RegInit(0.U(w.W))

  val comb = WireDefault(0.U(w.W))
  switch(io.op) {
    is(0.U) { comb := io.a + io.b }
    is(1.U) { comb := io.a - io.b }
    is(2.U) { comb := io.a & io.b }
    is(3.U) { comb := io.a | io.b }
    is(4.U) { comb := io.a ^ io.b }
    is(5.U) { comb := (io.a * io.b)(w - 1, 0) }
    is(7.U) { comb := (if (cfg.extLse) Mux(io.a === io.b, io.b, io.a) else io.a) }
    is(8.U) { comb := (if (cfg.extCrcCrypto) (io.a ^ (io.b >> 1)) else io.a) }
  }

  doneR := false.B
  when(io.start && io.op === 6.U && !divBusy) {
    divBusy := true.B
    divCnt := 0.U
    divDit := io.ditMode || cfg.extDit.B
    divQuo := io.a
    divDen := io.b
  }.elsewhen(divBusy) {
    val nCnt = divCnt + 1.U
    divCnt := nCnt
    val early = !divDit && (divDen === 0.U || divQuo < divDen)
    when(nCnt === 8.U || early) {
      divBusy := false.B
      doneR := true.B
      resR := Mux(divDen === 0.U, Fill(w, 1.U), divQuo)
    }.otherwise {
      divQuo := divQuo >> 1
    }
  }.elsewhen(io.start && io.op =/= 6.U) {
    doneR := true.B
    resR := comb
  }

  // PAC/BTI hardware CFI trap (BTYPE != 0 requires BTI landing pad; failed AUT traps)
  val pacFault = cfg.extPac.B && io.isAut && !io.pacOk
  val btiFault = cfg.extBti.B && (btypeR =/= 0.U) && !io.isBti
  when(io.isBrInd && cfg.extBti.B) { btypeR := 2.U }
  .elsewhen(io.isBti || btiFault) { btypeR := 0.U }

  io.busy := divBusy
  io.done := doneR
  io.result := resR
  io.cfiTrap := pacFault || btiFault
  io.btype := btypeR
}
