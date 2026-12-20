module aacore_sva (
  input logic        clk,
  input logic [63:0] sa, sb, da, db,
  input logic        start, is_aut, pac_ok,
  input logic [38:0] err_inj
);
  logic rst = 1'b1;
  always @(posedge clk) rst <= 1'b0;
  logic ba, da_o, bb, db_o, cfi_a, ce_a, ue_a;
  AaCoreChisel copy_a (
    .clock(clk), .reset(rst),
    .io_start(start), .io_op(4'd6), .io_a(sa), .io_b(da),
    .io_ditMode(1'b1), .io_isAut(is_aut), .io_pacOk(pac_ok), .io_isBrInd(1'b0), .io_isBti(1'b0),
    .io_fetchPc(64'h4000_0000), .io_errInject(err_inj), .io_busPending(1'b0), .io_busRsp(1'b0),
    .io_busy(ba), .io_done(da_o), .io_cfiTrap(cfi_a), .io_eccCe(ce_a), .io_eccUe(ue_a)
  );
  AaCoreChisel copy_b (
    .clock(clk), .reset(rst),
    .io_start(start), .io_op(4'd6), .io_a(sb), .io_b(db),
    .io_ditMode(1'b1), .io_isAut(1'b0), .io_pacOk(1'b1), .io_isBrInd(1'b0), .io_isBti(1'b0),
    .io_fetchPc(64'h4000_0000), .io_errInject(39'd0), .io_busPending(1'b0), .io_busRsp(1'b0),
    .io_busy(bb), .io_done(db_o)
  );
  always @(posedge clk) begin
    if (!rst) begin
      p_dit_busy: assert (ba == bb);
      p_dit_done: assert (da_o == db_o);
      if (is_aut && !pac_ok) p_pac_trap: assert (cfi_a == 1'b1);
      p_ecc_mutex: assert (!(ce_a && ue_a));
    end
  end
endmodule
