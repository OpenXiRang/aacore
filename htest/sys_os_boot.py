#!/usr/bin/env python3
"""Supervisor OS-boot, EL0/EL1 SVC/ERET, 4-entry TLB, fault trap, timer IRQ, and mutation kill test for AaIsaPipeline."""
import os, subprocess, sys, tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
RTL = ROOT / "rtl" / "AaIsaPipeline.sv"

TB = r'''
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <vector>
#include "VAaIsaPipeline.h"
#include "verilated.h"

static constexpr uint64_t BASE = 0x40000000ULL;
static constexpr uint64_t VEC  = 0x40000100ULL;
static constexpr uint64_t VA_RW = 0x40010000ULL;
static constexpr uint64_t PA_RW = 0x40018000ULL;
static constexpr uint64_t VA_RO = 0x40020000ULL;
static constexpr uint64_t PA_RO = 0x40028000ULL;
static constexpr uint64_t VA_UN = 0x40030000ULL;

static void tick(VAaIsaPipeline& d) {
    d.clock = 0; d.eval();
    d.clock = 1; d.eval();
}

int main(int argc, char** argv) {
    Verilated::commandArgs(argc, argv);
    std::vector<uint32_t> code(128, 0xD503201FU); // NOP
    auto put = [&](uint64_t addr, uint32_t insn){ code[(addr - BASE) / 4] = insn; };
    // User program at BASE:
    put(BASE + 0x00, 0xD2A80021U); // movz x1, #0x4001, lsl #16 (VA_RW)
    put(BASE + 0x04, 0xD2801542U); // movz x2, #0xaa
    put(BASE + 0x08, 0xF9000022U); // str x2, [x1, #0]  -> TLB hit RW (PA_RW)
    put(BASE + 0x0C, 0xD4000001U); // svc #0            -> trap cause=1, EL0->EL1
    put(BASE + 0x10, 0xD2A80043U); // movz x3, #0x4002, lsl #16 (VA_RO)
    put(BASE + 0x14, 0xF9000062U); // str x2, [x3, #0]  -> RO page fault cause=3
    put(BASE + 0x18, 0xD2A80064U); // movz x4, #0x4003, lsl #16 (VA_UN)
    put(BASE + 0x1C, 0xF9000082U); // str x2, [x4, #0]  -> unmapped fault cause=2
    put(BASE + 0x20, 0xD503201FU); // nop (timer IRQ hits here)
    put(BASE + 0x24, 0xD4400000U); // hlt #0
    // Trap handler at VEC: ERET
    put(VEC + 0x00, 0xD69F03E0U);  // eret

    VAaIsaPipeline dut;
    dut.clock=0; dut.reset=1; dut.io_resetVec=BASE; dut.io_runEn=0;
    dut.io_imemRdata=0; dut.io_dmemRdata=0;
    dut.io_timerIrq=0; dut.io_trapVecIn=VEC; dut.io_mmuEn=1;
    dut.io_tlbWrValid=0; dut.io_tlbWrIdx=0; dut.io_tlbWrVpn=0; dut.io_tlbWrPpn=0; dut.io_tlbWrRo=0;
    for (int i = 0; i < 4; i++) tick(dut);
    dut.reset = 0; dut.io_runEn = 0;

    // Load 2 TLB entries: idx0=VA_RW->PA_RW (rw), idx1=VA_RO->PA_RO (ro)
    auto wr_tlb = [&](int idx, uint64_t va, uint64_t pa, int ro){
        dut.io_tlbWrValid=1; dut.io_tlbWrIdx=idx; dut.io_tlbWrVpn=va>>12; dut.io_tlbWrPpn=pa>>12; dut.io_tlbWrRo=ro;
        tick(dut);
        dut.io_tlbWrValid=0;
    };
    wr_tlb(0, VA_RW, PA_RW, 0);
    wr_tlb(1, VA_RO, PA_RO, 1);
    dut.io_runEn = 1;

    bool saw_rw_pa=false, saw_svc=false, saw_ro_pf=false, saw_un_pf=false, saw_irq=false, ro_blocked=true, un_blocked=true;
    int irq_injected = 0;
    for (int c = 0; c < 60; c++) {
        dut.clock = 0; dut.eval();
        uint64_t pc = dut.io_imemAddr;
        dut.io_imemRdata = (pc >= BASE && (pc - BASE)/4 < code.size()) ? code[(pc - BASE)/4] : 0xD503201FU;
        dut.io_timerIrq = (pc == BASE + 0x20 && !irq_injected) ? 1 : 0;
        dut.eval();
        if (dut.io_dmemValid && dut.io_dmemWrite && dut.io_dmemAddr == PA_RW && dut.io_dmemWdata == 0xAA) saw_rw_pa = true;
        if (pc == BASE + 0x14 && !saw_ro_pf && dut.io_dmemWrite) ro_blocked = false;
        if (pc == BASE + 0x1C && !saw_un_pf && dut.io_dmemWrite) un_blocked = false;
        if (dut.io_trapValid) {
            if (dut.io_trapCause == 1) { saw_svc = true; if (dut.io_privLevel != 0) return 11; }
            if (dut.io_trapCause == 3) { saw_ro_pf = true; dut.io_tlbWrValid=1; dut.io_tlbWrIdx=1; dut.io_tlbWrVpn=VA_RO>>12; dut.io_tlbWrPpn=PA_RO>>12; dut.io_tlbWrRo=0; }
            if (dut.io_trapCause == 2) { saw_un_pf = true; dut.io_tlbWrValid=1; dut.io_tlbWrIdx=2; dut.io_tlbWrVpn=VA_UN>>12; dut.io_tlbWrPpn=PA_RO>>12; dut.io_tlbWrRo=0; }
            if (dut.io_trapCause == 7) { saw_irq = true; irq_injected = 1; }
        } else {
            dut.io_tlbWrValid = 0;
        }
        dut.clock = 1; dut.eval();
        dut.io_tlbWrValid = 0;
        if (dut.io_halted) break;
    }
    if (!saw_rw_pa) { std::puts("FAIL_TLB_RW"); return 1; }
    if (!saw_svc) { std::puts("FAIL_SVC"); return 2; }
    if (!saw_ro_pf || !ro_blocked) { std::puts("FAIL_RO_PF"); return 3; }
    if (!saw_un_pf || !un_blocked) { std::puts("FAIL_UN_PF"); return 4; }
    if (!saw_irq) { std::puts("FAIL_IRQ"); return 5; }
    std::puts("AACORE_SYS_OS_BOOT_PASS");
    return 0;
}
'''

def run_tb(rtl: Path, td: Path) -> subprocess.CompletedProcess:
    env = os.environ.copy()
    env["PATH"] = f"{Path.home() / 'tools/oss-cad-suite/bin'}:{env['PATH']}" if (Path.home() / "tools/oss-cad-suite/bin").is_dir() else env['PATH']
    subprocess.run(["verilator", "--cc", "--exe", "--build", "-j", "4", "-Wno-fatal",
                    "--Mdir", str(td / "obj"), str(rtl), str(td / "tb.cpp"), "-o", "sim"],
                   env=env, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    return subprocess.run([str(td / "obj/sim")], text=True, capture_output=True)

def main() -> int:
    with tempfile.TemporaryDirectory() as td:
        t = Path(td)
        (t / "tb.cpp").write_text(TB)
        r = run_tb(RTL, t / "ok" if False else t)
        print(r.stdout.strip())
        assert r.returncode == 0 and "AACORE_SYS_OS_BOOT_PASS" in r.stdout, r.stdout + r.stderr
        # Real mutation kill: suppress RO write-protect fault (dWr & tlbRoHit -> 0)
        mut_sv = t / "AaIsaPipeline.sv"
        src = RTL.read_text(encoding="utf-8")
        assert "& tlbRoHit" in src or "pfRo" in src
        mut_src = src.replace("io_dmemWrite = dWr && !pfUnmapped && !pfRo", "io_dmemWrite = dWr")
        if mut_src == src:
            # CIRCT lowers names: break dmemWrite gating directly
            import re
            mut_src, n = re.subn(r"assign io_dmemWrite = dWr &[^;]+;", "assign io_dmemWrite = dWr;", src, count=1)
            assert n == 1, "Could not mutate io_dmemWrite"
        mut_sv.write_text(mut_src, encoding="utf-8")
        t2 = t / "mut"; t2.mkdir()
        (t2 / "tb.cpp").write_text(TB)
        rm = run_tb(mut_sv, t2)
        assert rm.returncode != 0 and "FAIL_RO_PF" in rm.stdout, f"Mutation survived: rc={rm.returncode} out={rm.stdout}"
        print("AACORE_SYS_MUTATION_KILLED (FAIL_RO_PF)")
    return 0

if __name__ == "__main__":
    sys.exit(main())
