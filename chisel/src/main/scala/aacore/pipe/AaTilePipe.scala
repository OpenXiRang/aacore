package aacore.pipe

import chisel3._
import chisel3.util._
import aacore.cfg.AaConfig
import aacore.bus.MemBusIO

/// 5-stage pipelined AArch64 (ARMv8-A) execution core (IF -> ID -> EX/AGU -> MEM -> WB)
/// with BTB prediction, EX/MEM forwarding, load-use interlock, multi-cycle MulDiv,
/// optional dual-ALU superscalar issue lane (when cfg.issueWidth >= 2), LSE atomics,
/// and EL1 system registers (TTBR0_EL1, SCTLR_EL1, VBAR_EL1, ELR_EL1, ESR_EL1, FAR_EL1, DAIF).
class AaTilePipe(val cfg: AaConfig) extends Module {
  val io = IO(new Bundle {
    val resetVec    = Input(UInt(64.W))
    val runEn       = Input(Bool())
    val extIrq      = Input(Bool())
    // I-fetch (connected via CohL1 + AaPtw)
    val ifValid     = Output(Bool())
    val ifVa        = Output(UInt(64.W))
    val ifReady     = Input(Bool())
    val ifInsn      = Input(UInt(32.W))
    val ifInsn2     = Input(UInt(32.W)) // secondary lane for dual-issue when aligned
    // D-mem (connected via AaPtw + CohL1 / MMIO)
    val memValid    = Output(Bool())
    val memWrite    = Output(Bool())
    val memAmo      = Output(Bool())
    val memAmoOp    = Output(UInt(2.W)) // 0=none, 1=LDADD, 2=SWP
    val memVa       = Output(UInt(64.W))
    val memWdata    = Output(UInt(64.W))
    val memWstrb    = Output(UInt(8.W))
    val memReady    = Input(Bool())
    val memRdata    = Input(UInt(64.W))
    val memFault    = Input(Bool())
    val memFsc      = Input(UInt(6.W))
    // MMU control outputs -> AaPtw & CohL1
    val mmuEn       = Output(Bool())
    val ttbr0       = Output(UInt(64.W))
    val tlbi        = Output(Bool())
    // Telemetry
    val halted      = Output(Bool())
    val pcOut       = Output(UInt(64.W))
    val commitCount = Output(UInt(64.W))
    val dualCount   = Output(UInt(64.W))
    val trapCount   = Output(UInt(32.W))
    val x0Out       = Output(UInt(64.W))
  })

  // Architectural state
  val pc       = RegInit(0x40000000L.U(64.W))
  val booted   = RegInit(false.B)
  val halted   = RegInit(false.B)
  val x        = RegInit(VecInit(Seq.fill(32)(0.U(64.W)))) // x(31) is SP!
  val nzcv     = RegInit(0.U(4.W)) // N, Z, C, V
  val sctlr    = RegInit(0.U(64.W))
  val ttbr0    = RegInit(0.U(64.W))
  val vbar     = RegInit(0.U(64.W))
  val elr      = RegInit(0.U(64.W))
  val esr      = RegInit(0.U(64.W))
  val far      = RegInit(0.U(64.W))
  val daif     = RegInit(0xC0.U(64.W)) // IRQ masked at boot (bit 7 = I)
  val tpidr    = RegInit(0.U(64.W))
  val inTrap   = RegInit(false.B)

  val cmtCnt   = RegInit(0.U(64.W))
  val dualCnt  = RegInit(0.U(64.W))
  val trapCnt  = RegInit(0.U(32.W))

  // 8-entry BTB in IF stage
  val btbV   = RegInit(VecInit(Seq.fill(8)(false.B)))
  val btbTag = RegInit(VecInit(Seq.fill(8)(0.U(16.W))))
  val btbTgt = RegInit(VecInit(Seq.fill(8)(0.U(64.W))))
  val btbCtr = RegInit(VecInit(Seq.fill(8)(1.U(2.W))))

  // Pipeline registers: IF->ID, ID->EX, EX->MEM, MEM->WB
  val idValid  = RegInit(false.B)
  val idPc     = RegInit(0.U(64.W))
  val idInsn   = RegInit(0xD503201FL.U(32.W))
  val idPredTk = RegInit(false.B)
  val idPredTg = RegInit(0.U(64.W))
  val idDualV  = RegInit(false.B)
  val idInsn2  = RegInit(0xD503201FL.U(32.W))

  val exValid   = RegInit(false.B)
  val exPc      = RegInit(0.U(64.W))
  val exInsn    = RegInit(0.U(32.W))
  val exRn      = RegInit(0.U(5.W))
  val exRm      = RegInit(0.U(5.W))
  val exRd      = RegInit(31.U(5.W))
  val exRnUseSp = RegInit(false.B)
  val exRdUseSp = RegInit(false.B)
  val exPredTk  = RegInit(false.B)
  val exPredTg  = RegInit(0.U(64.W))
  val exDualV   = RegInit(false.B)
  val exInsn2   = RegInit(0xD503201FL.U(32.W))

  val memValidR  = RegInit(false.B)
  val memPcR     = RegInit(0.U(64.W))
  val memIsLd    = RegInit(false.B)
  val memIsSt    = RegInit(false.B)
  val memIsAmo   = RegInit(false.B)
  val memAmoOpR  = RegInit(0.U(2.W))
  val memSize    = RegInit(3.U(2.W)) // 0=B,1=H,2=W,3=X
  val memSign    = RegInit(false.B)
  val memAddrR   = RegInit(0.U(64.W))
  val memWdatR   = RegInit(0.U(64.W))
  val memWbEn    = RegInit(false.B)
  val memRdR     = RegInit(31.U(5.W))
  val memRdUseSp = RegInit(false.B)
  val memAluRes  = RegInit(0.U(64.W))
  val memWb2En   = RegInit(false.B)
  val memRd2R    = RegInit(31.U(5.W))
  val memRd2UseSp = RegInit(false.B)
  val memVal2R   = RegInit(0.U(64.W))
  val memDualR   = RegInit(false.B)
  val memHaltR   = RegInit(false.B)

  val wbValidR   = RegInit(false.B)
  val wbEnR      = RegInit(false.B)
  val wbRdR      = RegInit(31.U(5.W))
  val wbRdUseSp  = RegInit(false.B)
  val wbDataR    = RegInit(0.U(64.W))
  val wb2EnR     = RegInit(false.B)
  val wbRd2R     = RegInit(31.U(5.W))
  val wbRd2UseSp = RegInit(false.B)
  val wbData2R   = RegInit(0.U(64.W))
  val wbDualR    = RegInit(false.B)

  // Multi-cycle MulDiv unit (4 cycles when cfg.extDit constant-time) & 2-beat LDP/STP state
  val mdBusy   = RegInit(false.B)
  val mdCnt    = RegInit(0.U(3.W))
  val mdRes    = RegInit(0.U(64.W))
  val pairStep = RegInit(false.B)

  when(!booted && io.runEn) {
    pc := io.resetVec
    booted := true.B
  }

  val active = io.runEn && booted && !halted
  val tlbiPulse = WireDefault(false.B)
  io.tlbi := tlbiPulse

  // Helper: sign extend
  def sext(v: UInt, w: Int): UInt = Cat(Fill(64 - w, v(w - 1)), v(w - 1, 0))

  // Helper: read register with EX/MEM/WB forwarding (r==31 -> SP if useSp else 0)
  def readReg(r: UInt, useSp: Bool): UInt = {
    val base = Mux(r === 31.U && !useSp, 0.U(64.W), x(r))
    val fromWb = Mux(wbValidR && wbEnR && wbRdR === r && (r =/= 31.U || (useSp && wbRdUseSp)), wbDataR,
                 Mux(wbValidR && wb2EnR && wbRd2R === r && (r =/= 31.U || (useSp && wbRd2UseSp)), wbData2R, base))
    val fromMem = Mux(memValidR && !memIsLd && !memIsAmo && memWbEn && memRdR === r && (r =/= 31.U || (useSp && memRdUseSp)), memAluRes,
                  Mux(memValidR && memWb2En && memRd2R === r && (r =/= 31.U || (useSp && memRd2UseSp)), memVal2R, fromWb))
    fromMem
  }

  // ---- MEM stage handshake & stall ----
  val memNeedBus = memValidR && (memIsLd || memIsSt || memIsAmo)
  val memByteOff = memAddrR(2, 0)
  val memBaseStrb = MuxLookup(memSize, 0xFF.U(8.W))(Seq(0.U -> 0x01.U, 1.U -> 0x03.U, 2.U -> 0x0F.U, 3.U -> 0xFF.U))
  io.memValid := memNeedBus
  io.memWrite := memValidR && (memIsSt || memIsAmo)
  io.memAmo   := memValidR && memIsAmo
  io.memAmoOp := memAmoOpR
  io.memVa    := memAddrR
  io.memWdata := memWdatR << (memByteOff << 3)
  io.memWstrb := (memBaseStrb << memByteOff)(7, 0)

  val memFaultTake = memNeedBus && io.memFault
  val memStall = memNeedBus && !io.memReady && !io.memFault

  val shiftedRd = io.memRdata >> (memByteOff << 3)
  val ldFinal = MuxLookup(memSize, shiftedRd)(Seq(
    0.U -> Mux(memSign, sext(shiftedRd(7, 0), 8), Cat(0.U(56.W), shiftedRd(7, 0))),
    1.U -> Mux(memSign, sext(shiftedRd(15, 0), 16), Cat(0.U(48.W), shiftedRd(15, 0))),
    2.U -> Mux(memSign, sext(shiftedRd(31, 0), 32), Cat(0.U(32.W), shiftedRd(31, 0))),
    3.U -> shiftedRd
  ))

  // ---- EX stage decode & execution ----
  val ins = exInsn
  val rnV = readReg(exRn, exRnUseSp)
  val rmV = readReg(exRm, false.B)
  val rtV = readReg(exRd, false.B)

  // Condition code evaluation for B.cond / CSEL
  def evalCond(c: UInt): Bool = {
    val n = nzcv(3); val z = nzcv(2); val cv = nzcv(1); val v = nzcv(0)
    val base = MuxLookup(c(3, 1), true.B)(Seq(
      0.U -> z,            // EQ/NE
      1.U -> cv,           // CS/CC
      2.U -> n,            // MI/PL
      3.U -> v,            // VS/VC
      4.U -> (cv && !z),   // HI/LS
      5.U -> (n === v),    // GE/LT
      6.U -> (!z && (n === v)), // GT/LE
      7.U -> true.B        // AL
    ))
    Mux(c(0) && c(3, 1) =/= 7.U, !base, base)
  }

  // Decode AArch64 instruction in EX
  val exWbEn    = WireDefault(false.B)
  val exWbRd    = WireDefault(exRd)
  val exWbSp    = WireDefault(exRdUseSp)
  val exWbVal   = WireDefault(0.U(64.W))
  val exWb2En   = WireDefault(false.B)
  val exWb2Rd   = WireDefault(0.U(5.W))
  val exWb2Sp   = WireDefault(false.B)
  val exWb2Val  = WireDefault(0.U(64.W))
  val exSetNzcv = WireDefault(false.B)
  val exNewNzcv = WireDefault(nzcv)
  val exIsLd    = WireDefault(false.B)
  val exIsSt    = WireDefault(false.B)
  val exIsAmo   = WireDefault(false.B)
  val exAmoOp   = WireDefault(0.U(2.W))
  val exMemSz   = WireDefault(3.U(2.W))
  val exMemSgn  = WireDefault(false.B)
  val exMemAdr  = WireDefault(0.U(64.W))
  val exMemWdat = WireDefault(rtV)
  val exBrTaken = WireDefault(false.B)
  val exBrTgt   = WireDefault(exPc + 4.U)
  val exIsBr    = WireDefault(false.B)
  val exDoHalt  = WireDefault(false.B)
  val exIsSvc   = WireDefault(false.B)
  val exIsEret  = WireDefault(false.B)
  val exIsMulDiv = WireDefault(false.B)
  val exMdVal    = WireDefault(0.U(64.W))
  val exSysFlush = WireDefault(false.B)

  val sf = ins(31) // 1=64-bit, 0=32-bit
  val is64 = sf
  def maskSf(v: UInt): UInt = Mux(is64, v, Cat(0.U(32.W), v(31, 0)))

  // Shifted register operand helper
  val shType = ins(23, 22)
  val shAmt  = ins(15, 10)
  val rmOp = Mux(is64, rmV, Cat(0.U(32.W), rmV(31, 0)))
  val rmShifted = MuxLookup(shType, rmOp)(Seq(
    0.U -> maskSf(rmOp << shAmt),
    1.U -> maskSf(rmOp >> shAmt),
    2.U -> Mux(is64, (rmV.asSInt >> shAmt).asUInt, Cat(0.U(32.W), (rmV(31, 0).asSInt >> shAmt(4, 0)).asUInt))
  ))

  when(exValid) {
    // 1. System / Hints / Barriers / HLT / SVC / ERET / MRS / MSR / TLBI
    when(ins === 0xD503201FL.U || ins(31, 12) === 0xD5033.U) {
      // NOP / DSB / DMB / ISB
    }.elsewhen(ins(31, 21) === "b11010100010".U) {
      exDoHalt := true.B // HLT
    }.elsewhen(ins(31, 21) === "b11010100000".U && ins(4, 0) === 1.U) {
      exIsSvc := true.B  // SVC #imm
    }.elsewhen(ins === 0xD69F03E0L.U) {
      exIsEret := true.B // ERET
    }.elsewhen(ins(31, 19) === "b1101010100001".U && ins(15, 12) === 8.U) {
      tlbiPulse := !memStall && !mdBusy
      exSysFlush := true.B // TLBI
    }.elsewhen(ins(31, 20) === 0xD53.U) {
      // MRS Xt, sysreg
      val sysId = ins(19, 5)
      exWbEn := true.B
      exWbVal := MuxLookup(sysId, 0.U(64.W))(Seq(
        "h4080".U -> sctlr, // SCTLR_EL1 (3,0,1,0,0)
        "h4100".U -> ttbr0, // TTBR0_EL1 (3,0,2,0,0)
        "h4600".U -> vbar,  // VBAR_EL1  (3,0,12,0,0)
        "h4201".U -> elr,   // ELR_EL1   (3,0,4,0,1)
        "h4290".U -> esr,   // ESR_EL1   (3,0,5,2,0)
        "h4300".U -> far,   // FAR_EL1   (3,0,6,0,0)
        "h5A11".U -> daif,  // DAIF      (3,3,4,2,1)
        "h4684".U -> tpidr  // TPIDR_EL1 (3,0,13,0,4)
      ))
    }.elsewhen(ins(31, 20) === 0xD51.U) {
      // MSR sysreg, Xt
      val sysId = ins(19, 5)
      when(!memStall && !mdBusy) {
        switch(sysId) {
          is("h4080".U) { sctlr := rtV; exSysFlush := true.B } // SCTLR_EL1 (3,0,1,0,0)
          is("h4100".U) { ttbr0 := rtV; exSysFlush := true.B } // TTBR0_EL1 (3,0,2,0,0)
          is("h4600".U) { vbar  := rtV }                       // VBAR_EL1  (3,0,12,0,0)
          is("h4201".U) { elr   := rtV }                       // ELR_EL1   (3,0,4,0,1)
          is("h4290".U) { esr   := rtV }                       // ESR_EL1   (3,0,5,2,0)
          is("h4300".U) { far   := rtV }                       // FAR_EL1   (3,0,6,0,0)
          is("h5A11".U) { daif  := rtV }                       // DAIF      (3,3,4,2,1)
          is("h4684".U) { tpidr := rtV }                       // TPIDR_EL1 (3,0,13,0,4)
        }
      }
    }.elsewhen(ins(31, 12) === 0xD5034.U && ins(4, 0) === 0x1F.U) {
      // MSR DAIFSet / DAIFClr (3,3,4,imm,6/7)
      val crm = ins(11, 8)
      val op2 = ins(7, 5)
      when(!memStall && !mdBusy) {
        when(op2 === 6.U) { daif := daif | (crm << 6) }
        .elsewhen(op2 === 7.U) { daif := daif & ~(crm << 6) }
      }
    // 2. Move wide: MOVN / MOVZ / MOVK
    }.elsewhen(ins(28, 23) === "b100101".U) {
      val opc = ins(30, 29); val hw = ins(22, 21); val imm16 = ins(20, 5)
      val sh = hw << 4
      val shifted = Cat(0.U(48.W), imm16) << sh
      val keepMask = ~(0xFFFF.U(64.W) << sh)
      exWbEn := true.B
      exWbVal := maskSf(Mux(opc === 0.U, ~shifted, Mux(opc === 2.U, shifted, (rtV & keepMask) | shifted)))
    // 3. PC-rel: ADR / ADRP
    }.elsewhen(ins(28, 24) === "b10000".U) {
      val immlo = ins(30, 29); val immhi = ins(23, 5)
      val imm21 = Cat(immhi, immlo)
      exWbEn := true.B
      exWbVal := Mux(ins(31), Cat(exPc(63, 12), 0.U(12.W)) + (sext(imm21, 21) << 12), exPc + sext(imm21, 21))
    // 4. ADD/SUB/ADDS/SUBS (immediate)
    }.elsewhen(ins(28, 24) === "b10001".U) {
      val isSub = ins(30); val setF = ins(29); val sh12 = ins(22)
      val imm = Mux(sh12, Cat(0.U(40.W), ins(21, 10), 0.U(12.W)), Cat(0.U(52.W), ins(21, 10)))
      val aOp = maskSf(rnV)
      val sum65 = Mux(isSub, aOp +& (~imm) + 1.U, aOp +& imm)
      val res = maskSf(sum65(63, 0))
      exWbEn := !setF || (exRd =/= 31.U)
      exWbSp := !setF
      exWbVal := res
      when(setF) {
        exSetNzcv := true.B
        val msb = Mux(is64, res(63), res(31))
        val zf = res === 0.U
        val cf = Mux(is64, sum65(64), (aOp(31, 0) +& Mux(isSub, ~imm(31, 0), imm(31, 0)) + Mux(isSub, 1.U, 0.U))(32))
        val aS = Mux(is64, aOp(63), aOp(31)); val bS = Mux(is64, imm(63), imm(31))
        val vf = Mux(isSub, (aS =/= bS) && (msb =/= aS), (aS === bS) && (msb =/= aS))
        exNewNzcv := Cat(msb, zf, cf, vf)
      }
    // 5. ADD/SUB/ADDS/SUBS (shifted register)
    }.elsewhen(ins(28, 24) === "b01011".U && !ins(21)) {
      val isSub = ins(30); val setF = ins(29)
      val aOp = maskSf(rnV); val bOp = rmShifted
      val sum65 = Mux(isSub, aOp +& (~bOp) + 1.U, aOp +& bOp)
      val res = maskSf(sum65(63, 0))
      exWbEn := !setF || (exRd =/= 31.U)
      exWbVal := res
      when(setF) {
        exSetNzcv := true.B
        val msb = Mux(is64, res(63), res(31))
        val zf = res === 0.U
        val cf = Mux(is64, sum65(64), (aOp(31, 0) +& Mux(isSub, ~bOp(31, 0), bOp(31, 0)) + Mux(isSub, 1.U, 0.U))(32))
        val aS = Mux(is64, aOp(63), aOp(31)); val bS = Mux(is64, bOp(63), bOp(31))
        val vf = Mux(isSub, (aS =/= bS) && (msb =/= aS), (aS === bS) && (msb =/= aS))
        exNewNzcv := Cat(msb, zf, cf, vf)
      }
    // 5b. ADD/SUB/ADDS/SUBS (extended register)
    }.elsewhen(ins(28, 24) === "b01011".U && ins(21) && ins(23, 22) === 0.U) {
      val isSub = ins(30); val setF = ins(29); val opt = ins(15, 13); val imm3 = ins(12, 10)
      val extRm = MuxLookup(opt, rmV)(Seq(
        0.U -> Cat(0.U(56.W), rmV(7, 0)),
        1.U -> Cat(0.U(48.W), rmV(15, 0)),
        2.U -> Cat(0.U(32.W), rmV(31, 0)),
        3.U -> rmV,
        4.U -> sext(rmV(7, 0), 8),
        5.U -> sext(rmV(15, 0), 16),
        6.U -> sext(rmV(31, 0), 32),
        7.U -> rmV
      ))
      val aOp = maskSf(rnV); val bOp = maskSf(extRm << imm3)
      val sum65 = Mux(isSub, aOp +& (~bOp) + 1.U, aOp +& bOp)
      val res = maskSf(sum65(63, 0))
      exWbEn := !setF || (exRd =/= 31.U)
      exWbSp := !setF
      exWbVal := res
      when(setF) {
        exSetNzcv := true.B
        val msb = Mux(is64, res(63), res(31))
        val zf = res === 0.U
        val cf = Mux(is64, sum65(64), (aOp(31, 0) +& Mux(isSub, ~bOp(31, 0), bOp(31, 0)) + Mux(isSub, 1.U, 0.U))(32))
        val aS = Mux(is64, aOp(63), aOp(31)); val bS = Mux(is64, bOp(63), bOp(31))
        val vf = Mux(isSub, (aS =/= bS) && (msb =/= aS), (aS === bS) && (msb =/= aS))
        exNewNzcv := Cat(msb, zf, cf, vf)
      }
    // 6. Logical shifted register (AND/BIC/ORR/ORN/EOR/EON/ANDS/BICS)
    }.elsewhen(ins(28, 24) === "b01010".U) {
      val opc = ins(30, 29); val inv = ins(21)
      val aOp = maskSf(rnV); val bOp = Mux(inv, maskSf(~rmShifted), rmShifted)
      val res = maskSf(MuxLookup(opc, aOp & bOp)(Seq(
        0.U -> (aOp & bOp), 1.U -> (aOp | bOp), 2.U -> (aOp ^ bOp), 3.U -> (aOp & bOp)
      )))
      exWbEn := (opc =/= 3.U) || (exRd =/= 31.U)
      exWbVal := res
      when(opc === 3.U) {
        exSetNzcv := true.B
        exNewNzcv := Cat(Mux(is64, res(63), res(31)), res === 0.U, false.B, false.B)
      }
    // 7. Logical immediate (full ARMv8-A DecodeBitMasks: esize = 64/32/16/8/4/2)
    }.elsewhen(ins(28, 23) === "b100100".U) {
      val opc = ins(30, 29); val nBit = ins(22); val immr = ins(21, 16); val imms = ins(15, 10)
      def rotElem(e: Int, r: UInt, s: UInt): UInt = {
        val ones = (1.U((e + 1).W) << (s + 1.U))(e - 1, 0) - 1.U
        val rMod = r(log2Ceil(e) - 1, 0)
        val rot  = ((ones >> rMod) | (ones << (e.U - rMod)))(e - 1, 0)
        Fill(64 / e, rot)
      }
      val bm64 = {
        val ones = (1.U(65.W) << (imms + 1.U))(63, 0) - 1.U
        (ones >> immr) | (ones << (64.U - immr))
      }
      val bm = maskSf(
        Mux(nBit, bm64,
        Mux(!imms(5), rotElem(32, immr, imms(4, 0)),
        Mux(!imms(4), rotElem(16, immr, imms(3, 0)),
        Mux(!imms(3), rotElem(8,  immr, imms(2, 0)),
        Mux(!imms(2), rotElem(4,  immr, imms(1, 0)),
                      rotElem(2,  immr, imms(0)))))))
      )
      val aOp = maskSf(rnV)
      val res = maskSf(MuxLookup(opc, aOp & bm)(Seq(
        0.U -> (aOp & bm), 1.U -> (aOp | bm), 2.U -> (aOp ^ bm), 3.U -> (aOp & bm)
      )))
      exWbEn := (opc =/= 3.U) || (exRd =/= 31.U)
      exWbSp := (opc =/= 3.U)
      exWbVal := res
      when(opc === 3.U) {
        exSetNzcv := true.B
        exNewNzcv := Cat(Mux(is64, res(63), res(31)), res === 0.U, false.B, false.B)
      }
    // 8. Bitfield UBFM / SBFM (LSL/LSR/ASR/UXTB/UXTH/UXTW/SXTW)
    }.elsewhen(ins(28, 23) === "b100110".U) {
      val opc = ins(30, 29); val immr = ins(21, 16); val imms = ins(15, 10)
      val aOp = maskSf(rnV)
      val width = Mux(is64, 63.U(6.W), 31.U(6.W))
      val res = WireDefault(0.U(64.W))
      when(imms >= immr) {
        val len = imms - immr + 1.U
        val ext = (aOp >> immr) & ((1.U(65.W) << len)(63, 0) - 1.U)
        val signBit = (aOp >> imms)(0)
        val sMask = ~((1.U(65.W) << len)(63, 0) - 1.U)
        res := Mux(opc === 0.U && signBit, ext | sMask, ext)
      }.otherwise {
        val shl = (width + 1.U) - immr
        val msk = (1.U(65.W) << (imms + 1.U))(63, 0) - 1.U
        res := (aOp & msk) << shl
      }
      exWbEn := true.B
      exWbVal := maskSf(res)
    // 8b. Extract (EXTR / ROR immediate)
    }.elsewhen(ins(28, 23) === "b100111".U) {
      val imms = ins(15, 10)
      val cat128 = Mux(is64, Cat(rnV, rmV), Cat(0.U(64.W), rnV(31, 0), rmV(31, 0)))
      exWbEn := true.B
      exWbVal := maskSf((cat128 >> imms)(63, 0))
    // 9. Variable shifts & Divide (LSLV/LSRV/ASRV/UDIV/SDIV)
    }.elsewhen(ins(28, 21) === "b11010110".U) {
      val op2 = ins(15, 10)
      val aOp = maskSf(rnV); val bOp = maskSf(rmV)
      val sh = Mux(is64, bOp(5, 0), Cat(0.U(1.W), bOp(4, 0)))
      when(op2 === 2.U || op2 === 3.U) {
        exIsMulDiv := true.B
        val qU = Mux(bOp === 0.U, 0.U(64.W), aOp / bOp)
        val qS = Mux(bOp === 0.U, 0.U(64.W), (aOp.asSInt / bOp.asSInt).asUInt)
        exMdVal := maskSf(Mux(op2 === 3.U, qS, qU))
        exWbEn := true.B; exWbVal := exMdVal
      }.otherwise {
        exWbEn := true.B
        exWbVal := maskSf(MuxLookup(op2, aOp)(Seq(
          8.U  -> (aOp << sh),
          9.U  -> (aOp >> sh),
          10.U -> Mux(is64, (aOp.asSInt >> sh).asUInt, Cat(0.U(32.W), (aOp(31, 0).asSInt >> sh(4, 0)).asUInt))
        )))
      }
    // 10. MADD / MSUB / MUL (Data-processing 3 source)
    }.elsewhen(ins(28, 21) === "b11011000".U) {
      val ra = ins(14, 10); val raV = readReg(ra, false.B)
      val prod = (rnV * rmV)(63, 0)
      exIsMulDiv := true.B
      exMdVal := maskSf(Mux(ins(15), raV - prod, raV + prod))
      exWbEn := true.B; exWbVal := exMdVal
    // 11. Conditional select (CSEL / CSINC / CSINV / CSNEG)
    }.elsewhen(ins(28, 21) === "b11010100".U) {
      val cond = ins(15, 12); val op2 = ins(11, 10); val op = ins(30)
      val taken = evalCond(cond)
      val alt = Mux(op, Mux(op2 === 1.U, -rmV, ~rmV), Mux(op2 === 1.U, rmV + 1.U, rmV))
      exWbEn := true.B
      exWbVal := maskSf(Mux(taken, rnV, alt))
    // 12. Branches: B, BL, B.cond, CBZ, CBNZ, TBZ, TBNZ, BR, BLR, RET
    }.elsewhen(ins(30, 26) === "b00101".U) {
      exIsBr := true.B; exBrTaken := true.B
      exBrTgt := exPc + (sext(ins(25, 0), 26) << 2)
      when(ins(31)) { exWbEn := true.B; exWbRd := 30.U; exWbSp := false.B; exWbVal := exPc + 4.U }
    }.elsewhen(ins(31, 24) === "b01010100".U && !ins(4)) {
      exIsBr := true.B
      exBrTaken := evalCond(ins(3, 0))
      exBrTgt := exPc + (sext(ins(23, 5), 19) << 2)
    }.elsewhen(ins(30, 25) === "b011010".U) {
      val v = maskSf(rtV)
      exIsBr := true.B
      exBrTaken := Mux(ins(24), v =/= 0.U, v === 0.U)
      exBrTgt := exPc + (sext(ins(23, 5), 19) << 2)
    }.elsewhen(ins(30, 25) === "b011011".U) {
      val bitIdx = Cat(ins(31), ins(23, 19))
      val bitVal = (rtV >> bitIdx)(0)
      exIsBr := true.B
      exBrTaken := Mux(ins(24), bitVal, !bitVal)
      exBrTgt := exPc + (sext(ins(18, 5), 14) << 2)
    }.elsewhen(ins(31, 25) === "b1101011".U && ins(20, 10) === "b11111000000".U) {
      // BR (opc=0), BLR (opc=1), RET (opc=2)
      val opc = ins(22, 21)
      exIsBr := true.B; exBrTaken := true.B; exBrTgt := rnV
      when(opc === 1.U) { exWbEn := true.B; exWbRd := 30.U; exWbSp := false.B; exWbVal := exPc + 4.U }
    // 13a. Load literal (LDR Xt/Wt, label: op=00/01, 011000, imm19, Rt)
    }.elsewhen(ins(29, 24) === "b011000".U) {
      val opc = ins(31, 30)
      exIsLd   := true.B
      exMemSz  := Mux(opc === 0.U, 2.U, 3.U)
      exMemSgn := (opc === 2.U)
      exMemAdr := exPc + (sext(ins(23, 5), 19) << 2)
      exWbEn   := true.B; exWbSp := false.B
    // 13b. Load/Store unsigned immediate (LDR/STR 8/16/32/64)
    }.elsewhen(ins(29, 24) === "b111001".U) {
      val sz = ins(31, 30); val opc = ins(23, 22); val imm12 = ins(21, 10)
      val scale = sz
      exMemSz  := sz
      exMemSgn := opc(1)
      exMemAdr := rnV + (Cat(0.U(52.W), imm12) << scale)
      when(opc === 0.U) {
        exIsSt := true.B; exMemWdat := rtV
      }.otherwise {
        exIsLd := true.B; exWbEn := true.B; exWbSp := false.B
      }
    // 14. Load/Store unscaled / pre-index / post-index (LDUR/STUR/LDR/STR)
    }.elsewhen(ins(29, 24) === "b111000".U && ins(21) === 0.U) {
      val sz = ins(31, 30); val opc = ins(23, 22); val imm9 = sext(ins(20, 12), 9); val idxMode = ins(11, 10)
      val ea = Mux(idxMode === 1.U, rnV, rnV + imm9)
      exMemSz := sz; exMemSgn := opc(1); exMemAdr := ea
      when(opc === 0.U) { exIsSt := true.B; exMemWdat := rtV }.otherwise { exIsLd := true.B; exWbEn := true.B; exWbSp := false.B }
      when(idxMode === 1.U || idxMode === 3.U) {
        // Writeback base register
        when(opc === 0.U) { exWbEn := true.B; exWbRd := exRn; exWbSp := true.B; exWbVal := rnV + imm9 }
        .otherwise { exWb2En := true.B; exWb2Rd := exRn; exWb2Sp := true.B; exWb2Val := rnV + imm9 }
      }
    // 15. Load/Store register offset (LDR/STR Xt, [Xn, Xm, lsl #scale])
    }.elsewhen(ins(29, 24) === "b111000".U && ins(21) === 1.U && ins(11, 10) === 2.U) {
      val sz = ins(31, 30); val opc = ins(23, 22); val sBit = ins(12)
      val off = Mux(sBit, rmV << sz, rmV)
      exMemSz := sz; exMemSgn := opc(1); exMemAdr := rnV + off
      when(opc === 0.U) { exIsSt := true.B; exMemWdat := rtV }.otherwise { exIsLd := true.B; exWbEn := true.B; exWbSp := false.B }
    // 16. STP / LDP (2-beat full pair Rt + Rt2 with signed/pre/post-index writeback; bit 25 == 0 strictly disjoint from ORR!)
    }.elsewhen(ins(29, 25) === "b10100".U) {
      val isL = ins(22); val p64 = ins(31); val pSgn = ins(30)
      val imm7 = Mux(p64, sext(ins(21, 15), 7) << 3, sext(ins(21, 15), 7) << 2)
      val idxMode = ins(24, 23)
      val rt2 = ins(14, 10); val rt2V = readReg(rt2, false.B)
      val baseEa = Mux(idxMode === 1.U, rnV, rnV + imm7)
      val stride = Mux(p64, 8.U, 4.U)
      exMemSz := Mux(p64, 3.U, 2.U)
      exMemSgn := pSgn
      exMemAdr := Mux(pairStep, baseEa + stride, baseEa)
      when(isL) {
        exIsLd := true.B; exWbEn := true.B; exWbSp := false.B
        exWbRd := Mux(pairStep, rt2, exRd)
      }.otherwise {
        exIsSt := true.B
        exMemWdat := Mux(pairStep, rt2V, rtV)
      }
      when(pairStep && (idxMode === 1.U || idxMode === 3.U)) {
        when(!isL) { exWbEn := true.B; exWbRd := exRn; exWbSp := true.B; exWbVal := rnV + imm7 }
        .otherwise { exWb2En := true.B; exWb2Rd := exRn; exWb2Sp := true.B; exWb2Val := rnV + imm7 }
      }
    // 17. ARMv8.1 LSE Atomics (LDADD / SWP 64-bit: size=11, 111000, A, R, 1, Rs, 0, opc, 00, Rn, Rt)
    }.elsewhen(ins(31, 24) === "b11111000".U && ins(21) === 1.U && ins(11, 10) === 0.U) {
      val opc = ins(14, 12)
      exIsAmo := true.B
      exAmoOp := Mux(opc === 0.U, 1.U(2.W), 2.U(2.W)) // 1=LDADD, 2=SWP
      exMemSz := 3.U
      exMemAdr := rnV
      exMemWdat := rmV
      exWbEn := true.B; exWbSp := false.B
    }
  }

  // Multi-cycle MulDiv stall control
  val mdStart = exValid && exIsMulDiv && !mdBusy && !memStall && !memFaultTake
  val mdStall = exValid && exIsMulDiv && (!mdBusy || mdCnt =/= 3.U)
  when(mdStart) {
    mdBusy := true.B
    mdCnt  := 1.U
    mdRes  := exMdVal
  }.elsewhen(mdBusy) {
    when(mdCnt === 3.U) {
      mdBusy := false.B
      mdCnt  := 0.U
    }.otherwise {
      mdCnt := mdCnt + 1.U
    }
  }

  // Evaluate secondary dual-issue ALU lane in EX (same forwarding timing as primary lane!)
  val exDualRd  = exInsn2(4, 0)
  val dRnV      = readReg(exInsn2(9, 5), false.B)
  val dRmV      = readReg(exInsn2(20, 16), false.B)
  val dImm      = Cat(0.U(52.W), exInsn2(21, 10))
  val dSub      = exInsn2(30)
  val dIsImm    = exInsn2(28, 24) === "b10001".U
  val dB        = Mux(dIsImm, dImm, dRmV)
  val dRaw      = Mux(dSub, dRnV - dB, dRnV + dB)
  val exDualRes = Mux(exInsn2(31), dRaw, Cat(0.U(32.W), dRaw(31, 0)))

  // 2-beat pair hold (keeps EX on same LDP/STP instruction for beat 2 -> Rt2; strictly bit 25 == 0!)
  val isPairEx = exValid && (ins(29, 25) === "b10100".U)
  val pairHold = isPairEx && !pairStep

  // ---- Trap / IRQ / Redirect logic ----
  val irqEnabled = !daif(7) && !inTrap && (vbar =/= 0.U)
  val takeIrq    = active && io.extIrq && irqEnabled && !memStall && !mdStall && !memFaultTake && !exValid && !memValidR
  val takeSvc    = exValid && exIsSvc && !memStall && !mdStall && !memFaultTake
  val takeEret   = exValid && exIsEret && !memStall && !mdStall && !memFaultTake
  val brMispred  = exValid && (exIsBr || exSysFlush) && !memStall && !mdStall && !memFaultTake &&
                   ((exBrTaken =/= exPredTk) || (exBrTaken && exBrTgt =/= exPredTg) || exSysFlush)
  val flushFront = memFaultTake || takeSvc || takeEret || takeIrq || brMispred

  when(memFaultTake || takeSvc || takeEret || takeIrq) {
    pairStep := false.B
  }.elsewhen(!memStall && !mdStall) {
    when(isPairEx && !pairStep) { pairStep := true.B }
    .elsewhen(pairStep) { pairStep := false.B }
  }

  // Load-use interlock between EX (load) and ID (both primary and secondary dual-ALU lanes)
  val idInsnRn = idInsn(9, 5)
  val idInsnRm = idInsn(20, 16)
  val idInsnRd = idInsn(4, 0)
  val idInsnRa = idInsn(14, 10)
  val id2Rn    = idInsn2(9, 5)
  val id2Rm    = idInsn2(20, 16)
  val loadUseHazard = exValid && (exIsLd || exIsAmo) && idValid &&
                      ((exWbRd =/= 31.U) && (
                        exWbRd === idInsnRn || exWbRd === idInsnRm || exWbRd === idInsnRd || exWbRd === idInsnRa ||
                        (idDualV && (exWbRd === id2Rn || exWbRd === id2Rm))
                      ))

  // Secondary dual-ALU eligibility check in IF (strictly hazard-free when cfg.issueWidth >= 2)
  val canDual = if (cfg.issueWidth >= 2) {
    val i1 = io.ifInsn
    val i2 = io.ifInsn2
    val i1IsPureAlu = ((i1(28, 24) === "b10001".U) && !i1(29) && (i1(4, 0) =/= 31.U)) ||
                      ((i1(28, 24) === "b01011".U) && !i1(21) && !i1(29) && (i1(4, 0) =/= 31.U)) ||
                      ((i1(28, 24) === "b01010".U) && (i1(30, 29) =/= 3.U) && (i1(4, 0) =/= 31.U)) ||
                      ((i1(28, 23) === "b100101".U) && (i1(4, 0) =/= 31.U))
    val i2IsAddImm = (i2(28, 24) === "b10001".U) && !i2(29) && !i2(22) && (i2(4, 0) =/= 31.U) && (i2(9, 5) =/= 31.U)
    val i2IsAddReg = (i2(28, 24) === "b01011".U) && !i2(21) && !i2(29) && (i2(15, 10) === 0.U) && (i2(4, 0) =/= 31.U)
    val i1Rd = i1(4, 0)
    val i2Rn = i2(9, 5); val i2Rm = i2(20, 16); val i2Rd = i2(4, 0)
    val noDepI1 = (i2Rn =/= i1Rd) && (i2IsAddImm || i2Rm =/= i1Rd) && (i2Rd =/= i1Rd)
    val noDepId = !idValid || ((i2Rn =/= idInsnRd) && (i2IsAddImm || i2Rm =/= idInsnRd))
    val noDepEx = !exValid || ((i2Rn =/= exRd) && (i2IsAddImm || i2Rm =/= exRd))
    (pc(2) === 0.U) && i1IsPureAlu && (i2IsAddImm || i2IsAddReg) && noDepI1 && noDepId && noDepEx
  } else false.B

  // ---- WB stage register file write ----
  when(wbValidR) {
    cmtCnt := cmtCnt + Mux(wbDualR, 2.U, 1.U)
    when(wbDualR) { dualCnt := dualCnt + 1.U }
    when(wbEnR && (wbRdR =/= 31.U || wbRdUseSp)) { x(wbRdR) := wbDataR }
    when(wb2EnR && (wbRd2R =/= 31.U || wbRd2UseSp)) { x(wbRd2R) := wbData2R }
  }

  // ---- MEM -> WB advance ----
  when(memFaultTake) {
    // Data abort from AaPtw (e.g. RO permission fault FSC=0x0F or Translation fault FSC=0x07)
    elr     := memPcR
    esr     := Cat(0x25.U(6.W), 0.U(52.W), io.memFsc) // EC=0x25 Data Abort from EL1
    far     := memAddrR
    inTrap  := true.B
    trapCnt := trapCnt + 1.U
    pc      := vbar
    memValidR := false.B
    exValid   := false.B
    idValid   := false.B
    wbValidR  := false.B
  }.elsewhen(!memStall) {
    when(memValidR && memHaltR) {
      halted := true.B
      wbValidR := false.B
    }.otherwise {
      wbValidR  := memValidR
      wbEnR     := memWbEn
      wbRdR     := memRdR
      wbRdUseSp := memRdUseSp
      wbDataR   := Mux(memIsLd || memIsAmo, ldFinal, memAluRes)
      wb2EnR     := memWb2En
      wbRd2R     := memRd2R
      wbRd2UseSp := memRd2UseSp
      wbData2R   := memVal2R
      wbDualR    := memDualR
    }

    // ---- EX -> MEM advance ----
    when(takeSvc) {
      elr     := exPc + 4.U
      esr     := Cat(0x15.U(6.W), 0.U(58.W)) // EC=0x15 SVC
      inTrap  := true.B
      trapCnt := trapCnt + 1.U
      pc      := vbar
      memValidR := false.B
      exValid   := false.B
      idValid   := false.B
    }.elsewhen(takeEret) {
      inTrap    := false.B
      pc        := elr
      memValidR := false.B
      exValid   := false.B
      idValid   := false.B
    }.elsewhen(takeIrq) {
      elr     := pc
      esr     := 0x80000007L.U(64.W)
      inTrap  := true.B
      trapCnt := trapCnt + 1.U
      pc      := vbar
      memValidR := false.B
      exValid   := false.B
      idValid   := false.B
    }.elsewhen(!mdStall) {
      memValidR  := exValid
      memPcR     := exPc
      memIsLd    := exIsLd
      memIsSt    := exIsSt
      memIsAmo   := exIsAmo
      memAmoOpR  := exAmoOp
      memSize    := exMemSz
      memSign    := exMemSgn
      memAddrR   := exMemAdr
      memWdatR   := exMemWdat
      memWbEn    := exWbEn
      memRdR     := exWbRd
      memRdUseSp := exWbSp
      memAluRes  := Mux(exIsMulDiv, mdRes, exWbVal)
      memWb2En    := Mux(exDualV, true.B, exWb2En)
      memRd2R     := Mux(exDualV, exDualRd, exWb2Rd)
      memRd2UseSp := Mux(exDualV, false.B, exWb2Sp)
      memVal2R    := Mux(exDualV, exDualRes, exWb2Val)
      memDualR    := exDualV
      memHaltR    := exDoHalt

      // Update BTB on branch in EX
      when(exValid && exIsBr) {
        val bi = exPc(4, 2)
        btbV(bi)   := true.B
        btbTag(bi) := exPc(20, 5)
        btbTgt(bi) := exBrTgt
        when(exBrTaken && btbCtr(bi) =/= 3.U) { btbCtr(bi) := btbCtr(bi) + 1.U }
        when(!exBrTaken && btbCtr(bi) =/= 0.U) { btbCtr(bi) := btbCtr(bi) - 1.U }
      }

      when(brMispred) {
        pc      := Mux(exSysFlush, exPc + 4.U, Mux(exBrTaken, exBrTgt, exPc + 4.U))
        exValid := false.B
        idValid := false.B
      }.elsewhen(pairHold) {
        // Hold EX/ID/IF one cycle to emit beat 2 (Rt2) of LDP/STP
      }.elsewhen(loadUseHazard) {
        exValid := false.B
      }.otherwise {
        // ---- ID -> EX advance ----
        exValid   := idValid
        exPc      := idPc
        exInsn    := idInsn
        exRn      := idInsn(9, 5)
        exRm      := idInsn(20, 16)
        exRd      := idInsn(4, 0)
        // SP used as Rn for ADD/SUB imm/ext, Load/Store, and STP/LDP (bit 25 == 0 strictly excludes ORR!)
        val isAddExt = (idInsn(28, 24) === "b01011".U) && idInsn(21) && (idInsn(23, 22) === 0.U)
        val rnSp  = (idInsn(28, 24) === "b10001".U) || isAddExt || (idInsn(29, 27) === "b111".U) || (idInsn(29, 25) === "b10100".U)
        val rdSp  = ((idInsn(28, 24) === "b10001".U) || isAddExt) && !idInsn(29)
        exRnUseSp := rnSp
        exRdUseSp := rdSp
        exPredTk  := idPredTk
        exPredTg  := idPredTg
        exDualV   := idDualV
        exInsn2   := idInsn2

        // ---- IF -> ID advance ----
        val bIdx = pc(4, 2)
        val bHit = btbV(bIdx) && btbTag(bIdx) === pc(20, 5)
        val pTk  = bHit && btbCtr(bIdx)(1)
        val pTg  = Mux(pTk, btbTgt(bIdx), pc + Mux(canDual, 8.U, 4.U))
        when(active && io.ifReady && !exDoHalt) {
          idValid  := true.B
          idPc     := pc
          idInsn   := io.ifInsn
          idPredTk := pTk
          idPredTg := pTg
          idDualV  := canDual && !pTk
          idInsn2  := io.ifInsn2
          pc       := pTg
        }.otherwise {
          idValid := false.B
        }
      }
    }

    when(exValid && exSetNzcv && !mdStall && !takeSvc && !takeEret) {
      nzcv := exNewNzcv
    }
  }

  io.ifValid     := active && !loadUseHazard && !pairHold && !mdBusy
  io.ifVa        := pc
  io.mmuEn       := sctlr(0)
  io.ttbr0       := ttbr0
  io.halted      := halted
  io.pcOut       := pc
  io.commitCount := cmtCnt
  io.dualCount   := dualCnt
  io.trapCount   := trapCnt
  io.x0Out       := x(0)
}
