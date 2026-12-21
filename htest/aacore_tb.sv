`timescale 1ns/1ps
module aacore_tb;
  logic clk, rst_n = 0, imem_we = 0, done_o, err_o;
  logic [5:0] imem_addr = 0;
  logic [31:0] imem_wdata = 0;
  logic [63:0] result_o;
  initial clk = 0;
  always #5 clk <= ~clk;
  aacore_top dut (.*);

  task automatic wr(input int a, input logic [31:0] d);
    @(negedge clk); imem_we = 1; imem_addr = a[5:0]; imem_wdata = d;
    @(posedge clk); #1; imem_we = 0;
  endtask

  initial begin
    wr(0, 32'hD2800101); // MOVZ X1, #0x008 (dmem idx 1)
    wr(1, 32'hD2800542); // MOVZ X2, #42
    wr(2, 32'hD2800103); // MOVZ X3, #8
    wr(3, 32'h8B030044); // ADD X4, X2, X3 -> 50
    wr(4, 32'hF9000024); // STR X4, [X1]
    wr(5, 32'hF9400025); // LDR X5, [X1]
    wr(6, 32'hD4400000); // HLT #0
    @(negedge clk); rst_n = 1;
    for (int i = 0; i < 40; i++) begin @(posedge clk); if (done_o) break; end
    if (!done_o || err_o || result_o !== 64'd50) $finish(1);
    $display("PASS aacore: AArch64 MOVZ/ADD/STR/LDR result=%0d verified", result_o);
    $finish(0);
  end
endmodule
