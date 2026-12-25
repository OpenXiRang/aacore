<div align="center">
  <h1>aacore</h1>
  <p><strong>AArch64 coherent 64-bit processor tile</strong></p>
  <p>Part of the OpenXiRang hardware ecosystem · Managed by XiRang</p>
</div><hr>
<p>Synthesizable AArch64 (ARMv8.1-A) Chisel 7 coherent 5-stage processor tile (<code>AaCoreTile</code>) with parameterized <code>CohL1Cache</code> (<code>l1dWays</code> / <code>mshrs</code>), VMSAv8-64 3-level hardware PTW (<code>AaPtw</code>), LSE atomics, dual-ALU issue lane, and <code>CoreSocketIO</code>, verified against QEMU 10.2.1.</p>
<ul>
  <li><code>ran test aacore</code></li>
  <li><code>python3 htest/c_kernel_ptw_difftest.py</code></li>
</ul>
