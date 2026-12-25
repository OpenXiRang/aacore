#!/usr/bin/env python3
"""Differential test: Chisel AaIsaPipeline RTL vs qemu-system-aarch64 10.2.1."""
import os, re, socket, subprocess, sys, tempfile, time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
RTL = ROOT / "rtl" / "AaIsaPipeline.sv"

ASM = r'''
.globl _start
_start:
    movz x0, #42
    movz x1, #17
    add  x2, x0, x1
    sub  x3, x2, x1
    and  x4, x0, x1
    orr  x5, x0, x1
    eor  x6, x0, x1
    mul  x7, x0, x1
    movz x8, #0x4001, lsl #16
    str  x7, [x8, #0]
    ldr  x9, [x8, #0]
    movz x10, #0
    cbz  x10, br_ok
    movz x10, #99
br_ok:
    movz x11, #77
    cbnz x11, br2_ok
    movz x11, #88
br2_ok:
    b    done
    movz x12, #66
done:
    hlt  #0
'''
LDS = "OUTPUT_ARCH(aarch64)\nENTRY(_start)\nSECTIONS { . = 0x40000000; .text : { *(.text*) } }\n"
TB = r'''
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <vector>
#include "VAaIsaPipeline.h"
#include "verilated.h"
static constexpr uint64_t BASE = 0x40000000ULL;
static constexpr size_t SZ = 0x20000;
int main(int argc, char** argv) {
    Verilated::commandArgs(argc, argv);
    std::vector<uint8_t> mem(SZ, 0);
    std::ifstream f(argv[1], std::ios::binary);
    f.read(reinterpret_cast<char*>(mem.data()), SZ);
    auto r32 = [&](uint64_t a){ uint32_t v=0; if (a>=BASE && a-BASE+4<=SZ) std::memcpy(&v, mem.data()+(a-BASE), 4); return v; };
    auto r64 = [&](uint64_t a){ uint64_t v=0; if (a>=BASE && a-BASE+8<=SZ) std::memcpy(&v, mem.data()+(a-BASE), 8); return v; };
    auto w64 = [&](uint64_t a, uint64_t d){ if (a>=BASE && a-BASE+8<=SZ) std::memcpy(mem.data()+(a-BASE), &d, 8); };
    VAaIsaPipeline dut;
    dut.clock=0; dut.reset=1; dut.io_resetVec=BASE; dut.io_runEn=0; dut.io_imemRdata=0; dut.io_dmemRdata=0;
    dut.io_timerIrq=0; dut.io_trapVecIn=0; dut.io_mmuEn=0; dut.io_tlbWrValid=0; dut.io_tlbWrIdx=0; dut.io_tlbWrVpn=0; dut.io_tlbWrPpn=0; dut.io_tlbWrRo=0;
    for(int i=0;i<4;i++){ dut.clock=0; dut.eval(); dut.clock=1; dut.eval(); }
    dut.reset=0; dut.io_runEn=1;
    uint64_t regs[32]={0};
    for(int c=0;c<100;c++){
        dut.clock=0; dut.eval();
        dut.io_imemRdata = r32(dut.io_imemAddr); dut.eval();
        if (dut.io_dmemValid) dut.io_dmemRdata = r64(dut.io_dmemAddr);
        dut.eval();
        if (dut.io_commitValid && dut.io_commitRd < 31) regs[dut.io_commitRd] = dut.io_commitWdata;
        if (dut.io_dmemValid && dut.io_dmemWrite) w64(dut.io_dmemAddr, dut.io_dmemWdata);
        dut.clock=1; dut.eval();
        if (dut.io_halted) break;
    }
    for(int i=0;i<=12;i++) std::printf("X%02d=%016llx\n", i, (unsigned long long)regs[i]);
    return 0;
}
'''

def qemu_regs(elf: Path) -> dict[int, int]:
    with tempfile.TemporaryDirectory() as qt:
        sock = f"{qt}/m.sock"
        p = subprocess.Popen(
            ["qemu-system-aarch64", "-M", "virt", "-cpu", "cortex-a72", "-kernel", str(elf),
             "-display", "none", "-serial", "none", "-monitor", f"unix:{sock},server,nowait"],
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
        )
        try:
            for _ in range(40):
                if Path(sock).exists(): break
                time.sleep(0.05)
            s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            s.connect(sock); s.settimeout(1.0); s.recv(4096)
            out = ""; prev = None
            for _ in range(30):
                time.sleep(0.1)
                s.sendall(b"info registers\n"); time.sleep(0.05)
                cur = s.recv(16384).decode(errors="replace")
                if re.search(r"X00=(?!0000000000000000)[0-9a-f]{16}", cur) and cur == prev:
                    out = cur; break
                if re.search(r"X00=(?!0000000000000000)[0-9a-f]{16}", cur):
                    out = cur
                prev = cur
            s.sendall(b"q\n"); s.close()
        finally:
            p.terminate()
            try: p.wait(timeout=2)
            except Exception: p.kill()
    return {int(m.group(1)): int(m.group(2), 16) for m in re.finditer(r"X(\d{2})=([0-9a-f]{16})", out)}

def main() -> int:
    with tempfile.TemporaryDirectory() as td:
        t = Path(td)
        (t/"p.S").write_text(ASM)
        (t/"q.S").write_text(ASM.replace("hlt  #0", "b    ."))
        (t/"l.ld").write_text(LDS)
        (t/"tb.cpp").write_text(TB)
        subprocess.run(["aarch64-linux-gnu-gcc", "-nostdlib", "-T", str(t/"l.ld"), str(t/"p.S"), "-o", str(t/"p.elf")], check=True)
        subprocess.run(["aarch64-linux-gnu-objcopy", "-O", "binary", str(t/"p.elf"), str(t/"p.bin")], check=True)
        subprocess.run(["aarch64-linux-gnu-gcc", "-nostdlib", "-T", str(t/"l.ld"), str(t/"q.S"), "-o", str(t/"q.elf")], check=True)
        env = os.environ.copy()
        env["PATH"] = f"{Path.home() / 'tools/oss-cad-suite/bin'}:{env['PATH']}" if (Path.home() / "tools/oss-cad-suite/bin").is_dir() else env['PATH']
        subprocess.run(["verilator", "--cc", "--exe", "--build", "-j", "4", "-Wno-fatal",
                        "--Mdir", str(t/"obj"), str(RTL), str(t/"tb.cpp"), "-o", "sim"],
                       env=env, check=True, stdout=subprocess.DEVNULL)
        rtl_txt = subprocess.check_output([str(t/"obj/sim"), str(t/"p.bin")], text=True)
        rtl = {int(m.group(1)): int(m.group(2), 16) for m in re.finditer(r"X(\d{2})=([0-9a-f]{16})", rtl_txt)}
        q = qemu_regs(t/"q.elf")
        for r in range(13):
            if rtl.get(r) != q.get(r):
                print(f"MISMATCH X{r:02d}: RTL={rtl.get(r):#x} QEMU={q.get(r):#x}")
                return 1
        print("AACORE_CHISEL_QEMU_DIFFTEST_PASS (13/13 GPRs exact match)")
        return 0

if __name__ == "__main__":
    sys.exit(main())
