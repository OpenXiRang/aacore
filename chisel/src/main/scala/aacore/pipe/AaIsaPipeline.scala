package aacore.pipe

import chisel3._
import _root_.circt.stage.ChiselStage
import java.nio.file.{Files, Paths}

/// Real AArch64 (A64) instruction-executing pipeline with commit trace for QEMU differential verification.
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
  })
  val pc = RegInit(0x40000000L.U(64.W))
  val booted = RegInit(false.B)
  val halted = RegInit(false.B)
  val x = RegInit(VecInit(Seq.fill(32)(0.U(64.W))))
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

  when(insn(31, 21) === "b11010100010".U) { doHalt := true.B }                                      // HLT
  .elsewhen(insn(31, 23) === "b110100101".U) {                                                     // MOVZ (64-bit)
    val hw = insn(22, 21); val imm16 = insn(20, 5)
    wbEn := true.B; wbD := imm16.asUInt << (hw << 4)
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

  when(active) {
    when(doHalt) { halted := true.B }
    .otherwise {
      pc := nextPc
      when(wbEn && rd =/= 31.U) { x(rd) := wbD }
    }
  }

  io.imemAddr := pc; io.dmemValid := dVal; io.dmemWrite := dWr; io.dmemAddr := dAddr; io.dmemWdata := dWdat
  io.halted := halted; io.commitValid := active && !doHalt; io.commitPc := pc
  io.commitRd := Mux(wbEn, rd, 31.U); io.commitWdata := Mux(wbEn && rd =/= 31.U, wbD, 0.U)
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
