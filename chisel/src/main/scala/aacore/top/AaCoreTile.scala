package aacore.top

import chisel3._
import _root_.circt.stage.ChiselStage
import java.nio.file.{Files, Paths}
import aacore.cfg.AaConfig
import aacore.bus.CoreSocketIO
import aacore.cache.CohL1Cache
import aacore.mmu.AaPtw
import aacore.pipe.AaTilePipe

/// Modular AArch64 coherent tile combining 5-stage AaTilePipe + Set-Associative CohL1Cache + VMSAv8 AaPtw + CoreSocketIO.
class AaCoreTile(val cfg: AaConfig = AaConfig.armv85a) extends Module {
  val io = IO(new Bundle {
    val resetVec    = Input(UInt(64.W))
    val runEn       = Input(Bool())
    val socket      = new CoreSocketIO
    val halted      = Output(Bool())
    val pcOut       = Output(UInt(64.W))
    val commitCount = Output(UInt(64.W))
    val dualCount   = Output(UInt(64.W))
    val trapCount   = Output(UInt(32.W))
    val ptwWalks    = Output(UInt(32.W))
    val x0Out       = Output(UInt(64.W))
  })

  val pipe  = Module(new AaTilePipe(cfg))
  val l1    = Module(new CohL1Cache(cfg))
  val ptw   = Module(new AaPtw(8))

  pipe.io.resetVec := io.resetVec
  pipe.io.runEn    := io.runEn
  pipe.io.extIrq   := io.socket.extIrq

  // Arbitrate AaPtw between D-side (higher priority) and I-side
  val dNeedsPtw = pipe.io.memValid
  ptw.io.mmuEn    := pipe.io.mmuEn
  ptw.io.ttbr0    := pipe.io.ttbr0
  ptw.io.tlbi     := pipe.io.tlbi
  ptw.io.reqValid := dNeedsPtw || pipe.io.ifValid
  ptw.io.reqWrite := dNeedsPtw && pipe.io.memWrite
  ptw.io.reqVa    := Mux(dNeedsPtw, pipe.io.memVa, pipe.io.ifVa)

  // Wire AaPtw walk port directly to CohL1 coherent PTW port
  l1.io.ptwReqValid := ptw.io.ptwValid
  l1.io.ptwReqAddr  := ptw.io.ptwAddr
  ptw.io.ptwHit     := l1.io.ptwHit
  ptw.io.ptwRdata   := l1.io.ptwRdata
  l1.io.iflush      := pipe.io.tlbi

  // Uncached MMIO window: PA < 0x4000_0000 (e.g. 0x0900_0000 PL011/MMIO on QEMU virt)
  val dPa     = ptw.io.respPa
  val dIsMmio = dPa < 0x40000000L.U(64.W)

  // Atomic LSE read-modify-write helper in L1D (when hit in exclusive Tip state!)
  val amoWdata = Mux(pipe.io.memAmoOp === 1.U, l1.io.dRdata + pipe.io.memWdata, pipe.io.memWdata)
  val l1Wdata  = Mux(pipe.io.memAmo, amoWdata, pipe.io.memWdata)

  // Wire D-side to CohL1 (cacheable) or socket.mmio (uncached)
  val dXlatOk = dNeedsPtw && ptw.io.respHit && !ptw.io.respFault
  l1.io.dReqValid := dXlatOk && !dIsMmio
  l1.io.dReqWrite := pipe.io.memWrite
  l1.io.dReqAddr  := dPa
  l1.io.dReqWdata := l1Wdata
  l1.io.dReqWstrb := pipe.io.memWstrb

  // Uncached MMIO handshake
  val mmioIssued = RegInit(false.B)
  val mmioReqGo  = dXlatOk && dIsMmio && !mmioIssued
  when(mmioReqGo && io.socket.mmio.ready) { mmioIssued := true.B }
  when(io.socket.mmio.rspValid) { mmioIssued := false.B }
  io.socket.mmio.valid := mmioReqGo
  io.socket.mmio.write := pipe.io.memWrite
  io.socket.mmio.addr  := dPa
  io.socket.mmio.wdata := pipe.io.memWdata
  io.socket.mmio.wstrb := pipe.io.memWstrb

  pipe.io.memReady := dXlatOk && Mux(dIsMmio, io.socket.mmio.rspValid, l1.io.dHit)
  pipe.io.memRdata := Mux(dIsMmio, io.socket.mmio.rdata, l1.io.dRdata)
  pipe.io.memFault := dNeedsPtw && ptw.io.respFault
  pipe.io.memFsc   := ptw.io.respFsc

  // Wire I-side to CohL1 (when D-side is not using PTW)
  val iXlatOk = !dNeedsPtw && pipe.io.ifValid && ptw.io.respHit && !ptw.io.respFault
  val iPa     = ptw.io.respPa
  l1.io.ifReqValid := iXlatOk
  l1.io.ifReqAddr  := iPa
  pipe.io.ifReady  := iXlatOk && l1.io.ifHit
  pipe.io.ifInsn   := Mux(iPa(2), l1.io.ifRdata(63, 32), l1.io.ifRdata(31, 0))
  pipe.io.ifInsn2  := l1.io.ifRdata(63, 32)

  // Downstream CohBus
  io.socket.coh <> l1.io.coh

  io.halted      := pipe.io.halted
  io.pcOut       := pipe.io.pcOut
  io.commitCount := pipe.io.commitCount
  io.dualCount   := pipe.io.dualCount
  io.trapCount   := pipe.io.trapCount
  io.ptwWalks    := ptw.io.walkCount
  io.x0Out       := pipe.io.x0Out
}

object GenAaCoreTile extends App {
  val outDir = if (args.nonEmpty) args(0) else "../rtl"
  Files.createDirectories(Paths.get(outDir))
  val sv = ChiselStage.emitSystemVerilog(
    new AaCoreTile(AaConfig.armv85a),
    firtoolOpts = Array(
      "-disable-all-randomization",
      "-strip-debug-info",
      "--lowering-options=disallowLocalVariables,disallowPackedArrays",
      "-disable-layers=Verification"
    )
  )
  val clean = "/* verilator lint_off DECLFILENAME */\n/* verilator lint_off UNUSEDSIGNAL */\n" +
    sv.linesIterator.filterNot(_.contains("layers-")).mkString("\n") +
    "\n/* verilator lint_on UNUSEDSIGNAL */\n/* verilator lint_on DECLFILENAME */\n"
  Files.writeString(Paths.get(outDir, "AaCoreTile.sv"), clean)
}
