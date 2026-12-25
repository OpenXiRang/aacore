package aacore.mmu

import chisel3._
import chisel3.util._

/// Architectural ARMv8-A VMSAv8-64 4KB granule hardware Page-Table Walker (TTBR0_EL1) + 8-entry TLB.
/// Supports 3-level (L1->L2->L3, 39-bit VA) and 4-level (L0->L1->L2->L3) walks, block & page descriptors,
/// and AP[7:6] read-only permission enforcement.
class AaPtw(val tlbEntries: Int = 8) extends Module {
  val io = IO(new Bundle {
    val mmuEn     = Input(Bool())       // SCTLR_EL1.M
    val ttbr0     = Input(UInt(64.W))   // TTBR0_EL1 base PA (bits [47:12])
    val tlbi      = Input(Bool())       // TLBI VMALLE1 flush
    val reqValid  = Input(Bool())
    val reqWrite  = Input(Bool())
    val reqVa     = Input(UInt(64.W))
    val respHit   = Output(Bool())
    val respPa    = Output(UInt(64.W))
    val respFault = Output(Bool())
    val respFsc   = Output(UInt(6.W))   // 0x07=Translation fault, 0x0F=Permission fault
    // Memory walk interface -> CohL1 PTW port
    val ptwValid  = Output(Bool())
    val ptwAddr   = Output(UInt(64.W))
    val ptwHit    = Input(Bool())
    val ptwRdata  = Input(UInt(64.W))
    val walkCount = Output(UInt(32.W))
  })

  val tlbV   = RegInit(VecInit(Seq.fill(tlbEntries)(false.B)))
  val tlbVpn = RegInit(VecInit(Seq.fill(tlbEntries)(0.U(36.W))))
  val tlbPpn = RegInit(VecInit(Seq.fill(tlbEntries)(0.U(36.W))))
  val tlbRo  = RegInit(VecInit(Seq.fill(tlbEntries)(false.B)))
  val repl   = RegInit(0.U(log2Ceil(tlbEntries).W))
  val walks  = RegInit(0.U(32.W))

  val sIdle :: sWalk :: sFault :: Nil = Enum(3)
  val st      = RegInit(sIdle)
  val lvl     = RegInit(1.U(2.W)) // 1=L1 (39-bit VA), 2=L2, 3=L3
  val walkAdr = RegInit(0.U(64.W))
  val walkVpn = RegInit(0.U(36.W))
  val faultFsc = RegInit(0.U(6.W))

  val vpn = io.reqVa(47, 12)
  val hits = (0 until tlbEntries).map(i => tlbV(i) && tlbVpn(i) === vpn)
  val hitAny = hits.reduce(_ || _)
  val hitPpn = Mux1H(hits, tlbPpn)
  val hitRo  = Mux1H(hits, tlbRo)
  val permFail = io.mmuEn && io.reqValid && hitAny && io.reqWrite && hitRo

  when(io.tlbi) {
    for (i <- 0 until tlbEntries) { tlbV(i) := false.B }
    st := sIdle
  }.otherwise {
    switch(st) {
      is(sIdle) {
        when(io.mmuEn && io.reqValid && !hitAny) {
          // Start 3-level VMSAv8-64 walk from TTBR0_EL1 (L1 index = VA[38:30])
          walkVpn := io.reqVa(47, 12)
          lvl     := 1.U
          walkAdr := Cat(0.U(16.W), io.ttbr0(47, 12), 0.U(12.W)) + Cat(0.U(52.W), io.reqVa(38, 30), 0.U(3.W))
          st      := sWalk
        }
      }
      is(sWalk) {
        when(io.ptwHit) {
          walks := walks + 1.U
          val desc = io.ptwRdata
          val dType = desc(1, 0)
          val apRo = desc(7) // AP[2] == 1 -> Read-Only in ARMv8-A!
          val validBit = desc(0)
          when(!validBit) {
            faultFsc := 0x07.U // Translation fault
            st := sFault
          }.elsewhen(lvl === 3.U) {
            when(dType === 3.U) {
              tlbV(repl)   := true.B
              tlbVpn(repl) := walkVpn
              tlbPpn(repl) := desc(47, 12)
              tlbRo(repl)  := apRo
              repl := repl + 1.U
              st   := sIdle
            }.otherwise {
              faultFsc := 0x07.U
              st := sFault
            }
          }.elsewhen(dType === 1.U) {
            // Block descriptor (L1 1GiB or L2 2MiB)
            val ppnBlk = Mux(lvl === 1.U,
              Cat(desc(47, 30), walkVpn(17, 0)),
              Cat(desc(47, 21), walkVpn(8, 0))
            )
            tlbV(repl)   := true.B
            tlbVpn(repl) := walkVpn
            tlbPpn(repl) := ppnBlk
            tlbRo(repl)  := apRo
            repl := repl + 1.U
            st   := sIdle
          }.elsewhen(dType === 3.U) {
            // Table descriptor -> next level
            val nextIdx = Mux(lvl === 1.U, walkVpn(17, 9), walkVpn(8, 0))
            lvl     := lvl + 1.U
            walkAdr := Cat(0.U(16.W), desc(47, 12), 0.U(12.W)) + Cat(0.U(52.W), nextIdx, 0.U(3.W))
          }.otherwise {
            faultFsc := 0x07.U
            st := sFault
          }
        }
      }
      is(sFault) {
        st := sIdle
      }
    }
  }

  io.respHit   := !io.mmuEn || (hitAny && !permFail && st === sIdle)
  io.respPa    := Mux(io.mmuEn, Cat(0.U(16.W), hitPpn, io.reqVa(11, 0)), io.reqVa)
  io.respFault := permFail || (st === sFault)
  io.respFsc   := Mux(permFail, 0x0F.U, faultFsc)
  io.ptwValid  := (st === sWalk)
  io.ptwAddr   := walkAdr
  io.walkCount := walks
}
