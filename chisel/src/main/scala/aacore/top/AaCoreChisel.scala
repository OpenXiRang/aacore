package aacore.top

import chisel3._
import _root_.circt.stage.ChiselStage
import java.nio.file.{Files, Paths}
import aacore.cfg.AaConfig
import aacore.bpu.AaBpu
import aacore.exu.AaExuPacDit
import aacore.mmu.AaMmuEl
import aacore.ras.AaRasWatchdog

class AaCoreChisel(val cfg: AaConfig = AaConfig.armv85a) extends Module {
  val io = IO(new Bundle {
    val start      = Input(Bool())
    val op         = Input(UInt(4.W))
    val a          = Input(UInt(cfg.xlen.W))
    val b          = Input(UInt(cfg.xlen.W))
    val ditMode    = Input(Bool())
    val isAut      = Input(Bool())
    val pacOk      = Input(Bool())
    val isBrInd    = Input(Bool())
    val isBti      = Input(Bool())
    val fetchPc    = Input(UInt(cfg.xlen.W))
    val errInject  = Input(UInt(39.W))
    val busPending = Input(Bool())
    val busRsp     = Input(Bool())
    val busy       = Output(Bool())
    val done       = Output(Bool())
    val result     = Output(UInt(cfg.xlen.W))
    val cfiTrap    = Output(Bool())
    val predTaken  = Output(Bool())
    val eccCe      = Output(Bool())
    val eccUe      = Output(Bool())
    val busTimeout = Output(Bool())
    val minstret   = Output(UInt(64.W))
    val customHit  = Output(UInt(3.W))
  })
  val bpu = Module(new AaBpu(cfg))
  val exu = Module(new AaExuPacDit(cfg))
  val mmu = Module(new AaMmuEl(cfg))
  val ras = Module(new AaRasWatchdog(cfg))

  bpu.io.fetchPc := io.fetchPc; bpu.io.updValid := io.isBrInd; bpu.io.updPc := io.fetchPc; bpu.io.updTaken := io.isBti; bpu.io.updTgt := io.a
  bpu.io.rasPush := io.isBrInd; bpu.io.rasPop := io.isAut; bpu.io.rasAddr := io.fetchPc + 4.U
  exu.io.start := io.start; exu.io.op := io.op; exu.io.a := io.a; exu.io.b := io.b
  exu.io.ditMode := io.ditMode; exu.io.isAut := io.isAut; exu.io.pacKey := 0.U; exu.io.pacOk := io.pacOk
  exu.io.isBrInd := io.isBrInd; exu.io.isBti := io.isBti
  mmu.io.retireValid := exu.io.done; mmu.io.tlbWrValid := false.B; mmu.io.tlbWrIdx := 0.U
  mmu.io.tlbWrVa := 0.U; mmu.io.tlbWrPa := 0.U; mmu.io.reqVa := io.fetchPc; mmu.io.reqEl := 1.U
  ras.io.dataIn := io.a(31, 0); ras.io.errInject := io.errInject
  ras.io.busPending := io.busPending; ras.io.busRsp := io.busRsp

  io.busy := exu.io.busy; io.done := exu.io.done; io.result := exu.io.result
  io.cfiTrap := exu.io.cfiTrap; io.predTaken := bpu.io.predTaken
  io.eccCe := ras.io.eccCe; io.eccUe := ras.io.eccUe; io.busTimeout := ras.io.busTimeout
  io.minstret := mmu.io.minstret
  io.customHit := chisel3.util.Cat(io.op === 15.U, io.op === 14.U, io.op === 13.U)
}

object GenAaCore extends App {
  val outDir = if (args.nonEmpty) args(0) else "../rtl"
  Files.createDirectories(Paths.get(outDir))
  val sv = ChiselStage.emitSystemVerilog(
    new AaCoreChisel(AaConfig.armv85a),
    firtoolOpts = Array("-disable-all-randomization", "-strip-debug-info", "--lowering-options=disallowLocalVariables,disallowPackedArrays", "-disable-layers=Verification")
  )
  val clean = "/* verilator lint_off DECLFILENAME */\n/* verilator lint_off UNUSEDSIGNAL */\n" +
    sv.linesIterator.filterNot(_.contains("layers-")).mkString("\n") +
    "\n/* verilator lint_on UNUSEDSIGNAL */\n/* verilator lint_on DECLFILENAME */\n"
  Files.writeString(Paths.get(outDir, "AaCoreChisel.sv"), clean)
}
