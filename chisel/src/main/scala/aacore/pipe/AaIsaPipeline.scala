package aacore.pipe

import chisel3._
import _root_.circt.stage.ChiselStage
import java.nio.file.{Files, Paths}

/// AArch64 (A64) pipeline with EL0/EL1 privilege, SVC/ERET, 4-entry page TLB, fault trap, and timer IRQ.
class AaIsaPipeline extends Module {
  val io = IO(new Bundle {
    val resetVec    = Input(UInt(64.W))
    val runEn       = Input(Bool())
    val imemAddr    = Output(UInt(64.W))
    val imemRdata   = Input(UInt(32.W))
    val dmemValid   = Output(Bool())
    val dmemWrite   = Output(Bool())
    val dmemAddr    = Output(UInt(64.W))
    val dmemWdata   = Output(UInt(64.W))
    val dmemRdata   = Input(UInt(64.W))
    val halted      = Output(Bool())
    val commitValid = Output(Bool())
    val commitPc    = Output(UInt(64.W))
    val commitRd    = Output(UInt(5.W))
    val commitWdata = Output(UInt(64.W))
    val timerIrq    = Input(Bool())
    val trapVecIn   = Input(UInt(64.W))
    val mmuEn       = Input(Bool())
    val tlbWrValid  = Input(Bool())
    val tlbWrIdx    = Input(UInt(2.W))
    val tlbWrVpn    = Input(UInt(52.W))
    val tlbWrPpn    = Input(UInt(52.W))
    val tlbWrRo     = Input(Bool())
    val privLevel   = Output(UInt(2.W))
    val trapValid   = Output(Bool())
    val trapCause   = Output(UInt(8.W))
    val epcOut      = Output(UInt(64.W))
  })
  val pc = RegInit(0x40000000L.U(64.W))
  val booted = RegInit(false.B)
  val halted = RegInit(false.B)
  val x = RegInit(VecInit(Seq.fill(32)(0.U(64.W))))
  val privEl = RegInit(0.U(2.W))     // 0=EL0, 1=EL1
  val elr = RegInit(0.U(64.W))
  val esr = RegInit(0.U(8.W))
  val savedEl = RegInit(0.U(2.W))
  val inHandler = RegInit(false.B)

  val tlbV = RegInit(VecInit(Seq.fill(4)(false.B)))
  val tlbVpn = RegInit(VecInit(Seq.fill(4)(0.U(52.W))))
  val tlbPpn = RegInit(VecInit(Seq.fill(4)(0.U(52.W))))
  val tlbRo = RegInit(VecInit(Seq.fill(4)(false.B)))
  when(io.tlbWrValid) {
    tlbV(io.tlbWrIdx) := true.B
    tlbVpn(io.tlbWrIdx) := io.tlbWrVpn
    tlbPpn(io.tlbWrIdx) := io.tlbWrPpn
    tlbRo(io.tlbWrIdx) := io.tlbWrRo
  }

  val insn = io.imemRdata
  val rd = insn(4, 0)
  val rn = insn(9, 5)
  val rm = insn(20, 16)
  val rv = (r: UInt) => Mux(r === 31.U, 0.U(64.W), x(r))
  val rnV = rv(rn); val rmV = rv(rm); val rtV = rv(rd)

  val active = io.runEn && booted && !halted
  when(!booted && io.runEn) { pc := io.resetVec; booted := true.B }

  val nextPc = WireDefault(pc + 4.U)
  val wbEn = WireDefault(false.B)
  val wbD = WireDefault(0.U(64.W))
  val dVal = WireDefault(false.B)
  val dWr = WireDefault(false.B)
  val dAddr = WireDefault(0.U(64.W))
  val dWdat = WireDefault(0.U(64.W))
  val doHalt = WireDefault(false.B)
  val isSvc = WireDefault(false.B)
  val isEret = WireDefault(false.B)

  when(insn(31, 21) === "b11010100010".U) { doHalt := true.B }                                      // HLT
  .elsewhen(insn(31, 21) === "b11010100000".U && insn(4, 0) === "b00001".U) { isSvc := true.B }     // SVC #imm
  .elsewhen(insn === "hD69F03E0".U) { isEret := true.B }                                            // ERET
  .elsewhen(insn(31, 23) === "b110100101".U) {                                                     // MOVZ (64-bit)
    val hw = insn(22, 21); val imm16 = insn(20, 5)
    wbEn := true.B; wbD := chisel3.util.MuxLookup(hw, 0.U(64.W))(Seq(
      0.U -> chisel3.util.Cat(0.U(48.W), imm16),
      1.U -> chisel3.util.Cat(0.U(32.W), imm16, 0.U(16.W)),
      2.U -> chisel3.util.Cat(0.U(16.W), imm16, 0.U(32.W)),
      3.U -> chisel3.util.Cat(imm16, 0.U(48.W))
    ))
  }.elsewhen(insn(31, 22) === "b1001000100".U) { wbEn := true.B; wbD := rnV + insn(21, 10) }       // ADD (imm)
  .elsewhen(insn(31, 22) === "b1101000100".U) { wbEn := true.B; wbD := rnV - insn(21, 10) }        // SUB (imm)
  .elsewhen(insn(31, 21) === "b10001011000".U) { wbEn := true.B; wbD := rnV + rmV }                // ADD (reg)
  .elsewhen(insn(31, 21) === "b11001011000".U) { wbEn := true.B; wbD := rnV - rmV }                // SUB (reg)
  .elsewhen(insn(31, 21) === "b10001010000".U) { wbEn := true.B; wbD := rnV & rmV }                // AND
  .elsewhen(insn(31, 21) === "b10101010000".U) { wbEn := true.B; wbD := rnV | rmV }                // ORR
  .elsewhen(insn(31, 21) === "b11001010000".U) { wbEn := true.B; wbD := rnV ^ rmV }                // EOR
  .elsewhen(insn(31, 21) === "b10011011000".U) { wbEn := true.B; wbD := (rnV * rmV)(63, 0) }       // MUL (MADD xzr)
  .elsewhen(insn(31, 22) === "b1111100100".U) {                                                    // STR (uimm)
    dVal := active; dWr := true.B; dAddr := rnV + (insn(21, 10) << 3); dWdat := rtV
  }.elsewhen(insn(31, 22) === "b1111100101".U) {                                                   // LDR (uimm)
    dVal := active; dAddr := rnV + (insn(21, 10) << 3); wbEn := true.B; wbD := io.dmemRdata
  }.elsewhen(insn(31, 26) === "b000101".U) {                                                       // B
    val off = chisel3.util.Cat(FillIf(insn(25), 36), insn(25, 0), 0.U(2.W))
    nextPc := pc + off
  }.elsewhen(insn(31, 24) === "b10110100".U) {                                                     // CBZ
    val off = chisel3.util.Cat(FillIf(insn(23), 43), insn(23, 5), 0.U(2.W))
    when(rtV === 0.U) { nextPc := pc + off }
  }.elsewhen(insn(31, 24) === "b10110101".U) {                                                     // CBNZ
    val off = chisel3.util.Cat(FillIf(insn(23), 43), insn(23, 5), 0.U(2.W))
    when(rtV =/= 0.U) { nextPc := pc + off }
  }

  private def FillIf(b: Bool, n: Int): UInt = Mux(b, chisel3.util.Fill(n, 1.U(1.W)), 0.U(n.W))

  val hits = (0 until 4).map(i => tlbV(i) && tlbVpn(i) === dAddr(63, 12))
  val tlbHit = hits.reduce(_ || _)
  val tlbPpnHit = chisel3.util.Mux1H(hits, tlbPpn)
  val tlbRoHit = chisel3.util.Mux1H(hits, tlbRo)
  val physAddr = Mux(io.mmuEn, chisel3.util.Cat(tlbPpnHit, dAddr(11, 0)), dAddr)
  val pfUnmapped = io.mmuEn && dVal && !tlbHit
  val pfRo = io.mmuEn && dVal && tlbHit && dWr && tlbRoHit
  val takeIrq = active && !doHalt && !isEret && io.timerIrq && !inHandler && (io.trapVecIn =/= 0.U)
  val takeTrap = active && !doHalt && (takeIrq || isSvc || pfUnmapped || pfRo) && (io.trapVecIn =/= 0.U)
  val causeW = Mux(takeIrq, 7.U(8.W), Mux(pfUnmapped, 2.U(8.W), Mux(pfRo, 3.U(8.W), 1.U(8.W))))

  when(active) {
    when(doHalt) { halted := true.B }
    .elsewhen(takeTrap) {
      elr := Mux(isSvc, pc + 4.U, pc)
      esr := causeW
      savedEl := privEl
      privEl := 1.U
      inHandler := true.B
      pc := io.trapVecIn
    }.elsewhen(isEret) {
      privEl := savedEl
      inHandler := false.B
      pc := elr
    }.otherwise {
      pc := nextPc
      when(wbEn && rd =/= 31.U) { x(rd) := wbD }
    }
  }

  io.imemAddr := pc
  io.dmemValid := dVal && !pfUnmapped && !pfRo
  io.dmemWrite := dWr && !pfUnmapped && !pfRo
  io.dmemAddr := physAddr
  io.dmemWdata := dWdat
  io.halted := halted
  io.commitValid := active && !doHalt && !takeTrap
  io.commitPc := pc
  io.commitRd := Mux(wbEn && !takeTrap, rd, 31.U)
  io.commitWdata := Mux(wbEn && rd =/= 31.U && !takeTrap, wbD, 0.U)
  io.privLevel := privEl
  io.trapValid := takeTrap
  io.trapCause := Mux(takeTrap, causeW, esr)
  io.epcOut := elr
}

object GenAaIsaPipeline extends App {
  val outDir = if (args.nonEmpty) args(0) else "../rtl"
  Files.createDirectories(Paths.get(outDir))
  val sv = ChiselStage.emitSystemVerilog(
    new AaIsaPipeline,
    firtoolOpts = Array("-disable-all-randomization", "-strip-debug-info", "--lowering-options=disallowLocalVariables,disallowPackedArrays", "-disable-layers=Verification")
  )
  val clean = sv.linesIterator.filterNot(_.contains("layers-")).mkString("\n") + "\n"
  Files.writeString(Paths.get(outDir, "AaIsaPipeline.sv"), clean)
}
