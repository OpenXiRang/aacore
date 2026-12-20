package aacore.ras

import chisel3._
import aacore.cfg.AaConfig

/// Hsiao SECDED (39,32) parity protection plus bounded bus-hang watchdog.
class AaRasWatchdog(cfg: AaConfig) extends Module {
  val io = IO(new Bundle {
    val dataIn     = Input(UInt(32.W))
    val errInject  = Input(UInt(39.W))
    val dataOut    = Output(UInt(32.W))
    val eccCe      = Output(Bool())
    val eccUe      = Output(Bool())
    val busPending = Input(Bool())
    val busRsp     = Input(Bool())
    val busTimeout = Output(Bool())
  })
  val hCols = Seq(
    0x07, 0x0B, 0x0D, 0x0E, 0x13, 0x15, 0x16, 0x19,
    0x1A, 0x1C, 0x23, 0x25, 0x26, 0x29, 0x2A, 0x2C,
    0x31, 0x32, 0x34, 0x38, 0x43, 0x45, 0x46, 0x49,
    0x4A, 0x4C, 0x51, 0x52, 0x54, 0x58, 0x61, 0x62
  )
  def parity(d: UInt): UInt = {
    val bits = (0 until 7).map { r =>
      (0 until 32).filter(c => ((hCols(c) >> r) & 1) == 1).map(d(_)).reduce(_ ^ _)
    }
    chisel3.util.Cat(bits.reverse)
  }
  val cw = chisel3.util.Cat(parity(io.dataIn), io.dataIn) ^ io.errInject
  val syn = cw(38, 32) ^ parity(cw(31, 0))
  val nz = syn =/= 0.U
  val oddP = syn.xorR
  val ce = nz && oddP
  val ue = nz && !oddP
  val fix = chisel3.util.Cat((0 until 32).reverse.map(c => ce && syn === hCols(c).U(7.W)))
  io.dataOut := cw(31, 0) ^ fix
  io.eccCe := ce
  io.eccUe := ue

  val wd = RegInit(0.U(16.W))
  val err = RegInit(false.B)
  when(io.busPending && !io.busRsp) {
    when(wd >= cfg.busTimeoutCycles.U) { err := true.B; wd := 0.U }
    .otherwise { wd := wd + 1.U }
  }.otherwise { wd := 0.U; when(io.busRsp) { err := false.B } }
  io.busTimeout := err
}
