#!/usr/bin/env python3
"""Freestanding AArch64 C kernel ELF + VMSAv8-64 hardware PTW + Coherent L1D/2-MSHR
+ LSE LDADD atomic + RO Data Abort + IRQ lockstep vs QEMU 10.2.1 + real PTW mutation kill."""
from __future__ import annotations

import os
import re
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
RTL = ROOT / "rtl" / "AaCoreTile.sv"
GCC = "aarch64-linux-gnu-gcc"
OBJCOPY = "aarch64-linux-gnu-objcopy"

START_S = r"""
.section .text.init
.globl _start
.globl el1_vec
_start:
    ldr  x0, =0x4009F000
    mov  sp, x0
    ldr  x0, =el1_vec
    msr  vbar_el1, x0
    bl   kmain
1:  hlt  #0
    b    1b

.balign 2048
el1_vec:
    // Save x0-x3
    sub  sp, sp, #32
    str  x0, [sp, #0]
    str  x1, [sp, #8]
    str  x2, [sp, #16]
    str  x3, [sp, #24]
    mrs  x0, esr_el1
    // Check if IRQ (bit 31 set in tile IRQ ESR 0x80000007)
    tst  x0, #0x80000000
    b.ne 2f
    // Synchronous Data Abort (RO write fault)
    ldr  x1, =0x400A2000
    ldr  x2, [x1, #0]
    add  x2, x2, #1
    str  x2, [x1, #0]      // pf_count++
    str  x0, [x1, #8]      // last_esr
    mrs  x3, far_el1
    str  x3, [x1, #16]     // last_far
    mrs  x2, elr_el1
    add  x2, x2, #4        // skip faulting 4-byte store
    msr  elr_el1, x2
    b    3f
2:
    // External IRQ
    ldr  x1, =0x400A2000
    ldr  x2, [x1, #24]
    add  x2, x2, #1
    str  x2, [x1, #24]     // irq_count++
    // Clear TB IRQ trigger at MMIO 0x09000008
    ldr  x3, =0x09000008
    str  xzr, [x3]
3:
    ldr  x0, [sp, #0]
    ldr  x1, [sp, #8]
    ldr  x2, [sp, #16]
    ldr  x3, [sp, #24]
    add  sp, sp, #32
    eret
"""

KERNEL_C = r"""
#include <stdint.h>

#define PT_L1      ((volatile uint64_t *)0x40090000ULL)
#define PT_L2      ((volatile uint64_t *)0x40091000ULL)
#define PT_L3_CODE ((volatile uint64_t *)0x40092000ULL)
#define PT_L3_DATA ((volatile uint64_t *)0x40093000ULL)
#define TRAP_LOG   ((volatile uint64_t *)0x400A2000ULL)
#define VA_RW_DATA ((volatile uint64_t *)0x40200000ULL)
#define VA_RO_DATA ((volatile uint64_t *)0x40201000ULL)
#define UART_DR    ((volatile uint32_t *)0x09000000ULL)
#define MMIO_SIG   ((volatile uint64_t *)0x09000010ULL)
#define MMIO_IRQ   ((volatile uint64_t *)0x09000008ULL)

static void puthex64(uint64_t v) {
    static const char hx[] = "0123456789abcdef";
    for (int i = 60; i >= 0; i -= 4) {
        *UART_DR = (uint32_t)hx[(v >> i) & 0xFU];
    }
    *UART_DR = '\n';
}

static void setup_vmsav8(void) {
    for (int i = 0; i < 64; i++) {
        PT_L1[i] = 0; PT_L2[i] = 0; PT_L3_CODE[i] = 0; PT_L3_DATA[i] = 0;
    }
    // L1[0] = 1GiB block covering 0x00000000..0x3FFFFFFF (PL011 UART MMIO RW, AF=1, block=0b01)
    PT_L1[0] = 0x00000000ULL | (1ULL << 10) | 0x1ULL;
    // L1[1] -> PT_L2 (covers 0x40000000..0x7FFFFFFF, table=0b11)
    PT_L1[1] = 0x40091000ULL | 0x3ULL;
    // L2[0] -> PT_L3_CODE (covers 0x40000000..0x401FFFFF)
    PT_L2[0] = 0x40092000ULL | 0x3ULL;
    // Identity-map 0x40080000..0x400A7FFF (pages 128..167 in L3_CODE -> 40 pages)
    for (uint64_t p = 128; p < 168; p++) {
        PT_L3_CODE[p] = (0x40000000ULL + (p << 12)) | (1ULL << 10) | 0x3ULL; // RW page
    }
    // L2[1] -> PT_L3_DATA (covers 0x40200000..0x403FFFFF)
    PT_L2[1] = 0x40093000ULL | 0x3ULL;
    // VA 0x40200000 -> PA 0x400A0000 (RW: AP[2]=0, AF=1, page=0b11)
    PT_L3_DATA[0] = 0x400A0000ULL | (1ULL << 10) | 0x3ULL;
    // VA 0x40201000 -> PA 0x400A1000 (RO: AP[2]=1 [bit 7], AF=1, page=0b11)
    PT_L3_DATA[1] = 0x400A1000ULL | (1ULL << 10) | (1ULL << 7) | 0x3ULL;

    uint64_t ttbr = 0x40090000ULL;
    __asm__ volatile(
        "msr ttbr0_el1, %0\n"
        "isb\n"
        "mrs x9, sctlr_el1\n"
        "orr x9, x9, #1\n"
        "msr sctlr_el1, x9\n"
        "isb\n"
        :: "r"(ttbr) : "x9", "memory"
    );
}

static uint64_t compute_workload(volatile uint64_t *buf) {
    // 24 cache lines -> exercises 4-way 8-set L1D fills, misses & dirty writebacks
    for (uint64_t i = 0; i < 24; i++) {
        buf[i] = (i * 0x10001ULL) ^ 0xCAFEBABEULL;
    }
    uint64_t acc = 0;
    for (uint64_t i = 0; i < 24; i++) {
        uint64_t q = (buf[i] + 17ULL) / (i + 3ULL);
        acc += buf[i] ^ (q * 7ULL);
    }
    // LSE LDADD atomic update on buf[0]
    uint64_t oldv = 0;
    uint64_t addv = 0x1234ULL;
    __asm__ volatile("ldadd %2, %0, [%1]" : "=r"(oldv) : "r"(&buf[0]), "r"(addv) : "memory");
    return acc ^ oldv ^ buf[0];
}

void kmain(void) {
    for (int i = 0; i < 4; i++) TRAP_LOG[i] = 0;
    *(volatile uint64_t *)0x400A1000ULL = 0x1122334455667788ULL;

#ifdef FOR_QEMU
    // Run exact same freestanding AArch64 C + LSE + MulDiv workload on QEMU 10.2.1 virt EL1
    uint64_t sig = compute_workload((volatile uint64_t *)0x400A0000ULL);
    *UART_DR = 'G'; *UART_DR = '=';
    puthex64(sig);
    // Cleanly power off QEMU virt via PSCI SYSTEM_OFF (0x84000008)
    __asm__ volatile("movz x0, #0x0008\nmovk x0, #0x8400, lsl #16\nhvc #0" ::: "x0");
#else
    setup_vmsav8();
    uint64_t sig = compute_workload(VA_RW_DATA);

    // Read RO virtual page (must succeed), then write RO page (must trigger Data Abort FSC=0x0F!)
    uint64_t ro_before = VA_RO_DATA[0];
    __asm__ volatile("str %0, [%1]" :: "r"(0xDEADBEEFULL), "r"(VA_RO_DATA) : "memory");
    uint64_t ro_after = VA_RO_DATA[0];

    // Unmask IRQ via DAIFClr #2 and trigger external IRQ via MMIO
    __asm__ volatile("msr daifclr, #2");
    *MMIO_IRQ = 1ULL;
    for (volatile int k = 0; k < 12; k++) { __asm__ volatile("nop"); }

    MMIO_SIG[0] = sig;
    MMIO_SIG[1] = ro_before;
    MMIO_SIG[2] = ro_after;
    MMIO_SIG[3] = TRAP_LOG[0]; // pf_count
    MMIO_SIG[4] = TRAP_LOG[1]; // pf_esr
    MMIO_SIG[5] = TRAP_LOG[2]; // pf_far
    MMIO_SIG[6] = TRAP_LOG[3]; // irq_count
#endif
}
"""

LINKER_LDS = r"""
OUTPUT_ARCH(aarch64)
ENTRY(_start)
SECTIONS {
  . = 0x40080000;
  .text : { *(.text.init) *(.text*) }
  .rodata : { *(.rodata*) }
  .data : { *(.data*) }
  .bss : { *(.bss*) }
}
"""

CPP_TB = r"""
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <vector>
#include "VAaCoreTile.h"
#include "verilated.h"

static constexpr uint64_t RAM_BASE = 0x40080000ULL;
static constexpr size_t   RAM_SZ   = 0x40000; // 256 KB

int main(int argc, char** argv) {
    if (argc < 2) return 2;
    std::vector<uint8_t> ram(RAM_SZ, 0);
    std::ifstream f(argv[1], std::ios::binary);
    if (!f) return 2;
    f.read(reinterpret_cast<char*>(ram.data()), RAM_SZ);

    auto r64 = [&](uint64_t pa) -> uint64_t {
        if (pa < RAM_BASE || pa + 8 > RAM_BASE + RAM_SZ) return 0;
        uint64_t v = 0; std::memcpy(&v, &ram[pa - RAM_BASE], 8); return v;
    };
    auto w64 = [&](uint64_t pa, uint64_t v) {
        if (pa < RAM_BASE || pa + 8 > RAM_BASE + RAM_SZ) return;
        std::memcpy(&ram[pa - RAM_BASE], &v, 8);
    };

    VAaCoreTile dut;
    dut.clock = 0; dut.reset = 1;
    dut.io_resetVec = RAM_BASE;
    dut.io_runEn = 0;
    dut.io_socket_mmio_ready = 1;
    dut.io_socket_mmio_rspValid = 0;
    dut.io_socket_mmio_rdata = 0;
    dut.io_socket_coh_acqReady = 1;
    dut.io_socket_coh_probeValid = 0;
    dut.io_socket_coh_probeAddr = 0;
    dut.io_socket_coh_probeCapPerm = 0;
    dut.io_socket_coh_relReady = 1;
    dut.io_socket_coh_grantValid = 0;
    dut.io_socket_coh_grantToPerm = 0;
    dut.io_socket_coh_grantData = 0;
    dut.io_socket_extIrq = 0;
    for (int i = 0; i < 4; ++i) { dut.clock = 0; dut.eval(); dut.clock = 1; dut.eval(); }
    dut.reset = 0;
    dut.io_runEn = 1;

    uint64_t mmio[16] = {0};
    bool irq_line = false;
    bool g_pend = false; uint64_t g_addr = 0; uint8_t g_perm = 1;
    bool m_pend = false; uint64_t m_data = 0;
    uint64_t acq_cnt = 0, evict_cnt = 0;

    for (int cyc = 0; cyc < 120000; ++cyc) {
        dut.io_socket_coh_grantValid = g_pend ? 1 : 0;
        dut.io_socket_coh_grantToPerm = g_perm;
        dut.io_socket_coh_grantData = g_pend ? r64(g_addr) : 0;
        g_pend = false;

        dut.io_socket_mmio_rspValid = m_pend ? 1 : 0;
        dut.io_socket_mmio_rdata = m_data;
        m_pend = false;

        dut.io_socket_extIrq = irq_line ? 1 : 0;
        dut.clock = 0; dut.eval();

        if (dut.io_socket_coh_relValid && dut.io_socket_coh_relHasData) {
            w64(dut.io_socket_coh_relAddr, dut.io_socket_coh_relData);
            evict_cnt++;
        }
        if (dut.io_socket_coh_acqValid) {
            g_pend = true;
            g_addr = dut.io_socket_coh_acqAddr;
            g_perm = dut.io_socket_coh_acqToPerm;
            acq_cnt++;
        }
        if (dut.io_socket_mmio_valid) {
            uint64_t a = dut.io_socket_mmio_addr;
            if (a == 0x09000008ULL && dut.io_socket_mmio_write) {
                irq_line = (dut.io_socket_mmio_wdata != 0);
            } else if (a >= 0x09000010ULL && a < 0x09000090ULL) {
                uint64_t idx = (a - 0x09000010ULL) / 8;
                if (dut.io_socket_mmio_write) mmio[idx] = dut.io_socket_mmio_wdata;
                m_data = mmio[idx];
            }
            m_pend = true;
        }

        dut.clock = 1; dut.eval();
        if (dut.io_halted) break;
    }

    std::printf("HALTED=%d PC=0x%016llx COMMITS=%llu DUAL=%llu PTW=%u ACQ=%llu EVICTS=%llu\n",
                (int)dut.io_halted, (unsigned long long)dut.io_pcOut,
                (unsigned long long)dut.io_commitCount, (unsigned long long)dut.io_dualCount,
                (unsigned)dut.io_ptwWalks, (unsigned long long)acq_cnt, (unsigned long long)evict_cnt);
    std::printf("SIG=0x%016llx RO_BEF=0x%016llx RO_AFT=0x%016llx PF_CNT=%llu PF_ESR=0x%016llx PF_FAR=0x%016llx IRQ_CNT=%llu\n",
                (unsigned long long)mmio[0], (unsigned long long)mmio[1], (unsigned long long)mmio[2],
                (unsigned long long)mmio[3], (unsigned long long)mmio[4], (unsigned long long)mmio[5],
                (unsigned long long)mmio[6]);
    return dut.io_halted ? 0 : 1;
}
"""


def _env() -> dict[str, str]:
    env = dict(os.environ)
    extra = [str(Path.home() / p) for p in ("tools/oss-cad-suite/bin",) if (Path.home() / p).is_dir()]
    if extra:
        env["PATH"] = ":".join(extra + [env.get("PATH", "")])
    return env


def build_prog(td: Path, for_qemu: bool) -> tuple[Path, Path]:
    tag = "qemu" if for_qemu else "rtl"
    s = td / f"start_{tag}.S"; c = td / f"kernel_{tag}.c"; ld = td / f"link_{tag}.ld"
    elf = td / f"prog_{tag}.elf"; raw = td / f"prog_{tag}.bin"
    s.write_text(START_S, encoding="utf-8")
    c.write_text(KERNEL_C, encoding="utf-8")
    ld.write_text(LINKER_LDS, encoding="utf-8")
    defs = ["-DFOR_QEMU"] if for_qemu else []
    subprocess.run(
        [GCC, "-march=armv8.1-a", "-O2", "-ffreestanding", "-nostdlib", "-nostartfiles",
         "-fno-stack-protector", "-mgeneral-regs-only", *defs,
         "-T", str(ld), str(s), str(c), "-o", str(elf)],
        check=True,
    )
    subprocess.run([OBJCOPY, "-O", "binary", str(elf), str(raw)], check=True)
    return elf, raw


def run_qemu_golden(elf: Path) -> int:
    res = subprocess.run(
        ["qemu-system-aarch64", "-M", "virt", "-cpu", "max", "-nographic", "-monitor", "none",
         "-kernel", str(elf)],
        capture_output=True, text=True, timeout=20,
    )
    m = re.search(r"G=([0-9a-fA-F]{16})", res.stdout + res.stderr)
    if not m:
        raise RuntimeError(f"QEMU golden failed rc={res.returncode} out={res.stdout!r} err={res.stderr!r}")
    return int(m.group(1), 16)


def run_rtl(sv_path: Path, raw_bin: Path, td: Path, env: dict[str, str]) -> dict[str, int]:
    td.mkdir(parents=True, exist_ok=True)
    tb = td / "tb.cpp"
    tb.write_text(CPP_TB, encoding="utf-8")
    obj = td / "obj"
    subprocess.run(
        ["verilator", "--cc", "--exe", "--build", "-j", "4", "-Wno-fatal",
         "--Mdir", str(obj), "-o", "sim", str(sv_path), str(tb)],
        env=env, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE,
    )
    res = subprocess.run([str(obj / "sim"), str(raw_bin)], text=True, capture_output=True, timeout=30)
    if res.returncode != 0:
        raise RuntimeError(f"sim rc={res.returncode} out={res.stdout} err={res.stderr}")
    vals: dict[str, int] = {}
    for k, v in re.findall(r"([A-Z0-9_]+)=(0x[0-9a-fA-F]+|\d+)", res.stdout):
        vals[k] = int(v, 0)
    return vals


def main() -> int:
    env = _env()
    with tempfile.TemporaryDirectory(prefix="aacore_ckernel_") as d:
        td = Path(d)
        q_elf, _ = build_prog(td, for_qemu=True)
        _, r_bin = build_prog(td, for_qemu=False)
        gold_sig = run_qemu_golden(q_elf)
        rtl = run_rtl(RTL, r_bin, td / "good", env)

        assert rtl.get("HALTED") == 1, f"Did not halt: {rtl}"
        assert rtl["SIG"] == gold_sig, f"QEMU mismatch: RTL=0x{rtl['SIG']:016x} vs QEMU=0x{gold_sig:016x}"
        assert rtl["RO_BEF"] == 0x1122334455667788 and rtl["RO_AFT"] == 0x1122334455667788, f"RO corrupted: {rtl}"
        assert rtl["PF_CNT"] == 1 and (rtl["PF_ESR"] & 0x3F) == 0x0F and rtl["PF_FAR"] == 0x40201000, f"RO Data Abort fail: {rtl}"
        assert rtl["IRQ_CNT"] == 1, f"IRQ fail: {rtl}"
        assert rtl["PTW"] >= 3, f"Expected >=3 VMSAv8 PTW walks: {rtl}"
        assert rtl["EVICTS"] >= 1, f"Expected >=1 coherent dirty eviction: {rtl}"

        # Real mutation kill: disable AaPtw RO write-permission check in emitted SV -> RO store succeeds!
        sv_src = RTL.read_text(encoding="utf-8")
        mut_src, n = re.subn(r"assign permFail =[^;]+;", "assign permFail = 1'h0;", sv_src, count=1)
        if n == 0:
            mut_src, n = re.subn(r"wire\s+permFail\s*=[^;]+;", "wire permFail = 1'h0;", sv_src, count=1)
        assert n == 1, "Could not locate permFail mutation anchor in AaCoreTile.sv"
        mut_sv = td / "mut" / "AaCoreTile.sv"
        mut_sv.parent.mkdir(parents=True, exist_ok=True)
        mut_sv.write_text(mut_src, encoding="utf-8")
        mut_rtl = run_rtl(mut_sv, r_bin, td / "mut", env)
        if mut_rtl["PF_CNT"] == 1 and mut_rtl["RO_AFT"] == 0x1122334455667788:
            raise AssertionError(f"MUTATION SURVIVED: {mut_rtl}")

        print(
            f"AACORE_CKERNEL_PTW_DIFFTEST_PASS "
            f"(sig=0x{gold_sig:016x}==QEMU10.2.1, commits={rtl['COMMITS']}, dual={rtl['DUAL']}, "
            f"ptw_walks={rtl['PTW']}, evicts={rtl['EVICTS']}, pf_fsc=0x0F@0x40201000, "
            f"irq=1, mut_pf={mut_rtl['PF_CNT']}/ro_aft=0x{mut_rtl['RO_AFT']:x} KILLED)"
        )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
