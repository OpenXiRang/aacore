module aacore_sva (
  input logic        clk,
  input logic [63:0] sa, sb, da, db,
  input logic        start, is_aut, pac_ok,
  input logic [38:0] err_inj,
  input logic        mmu_en, ptw_tlbi, ptw_req_valid, ptw_req_write, ptw_mem_hit,
  input logic [63:0] ptw_ttbr0, ptw_va, ptw_mem_rdata
);
  logic rst = 1'b1;
  always @(posedge clk) rst <= 1'b0;

  logic prev_tlbi = 1'b0;
  always @(posedge clk) begin
    if (rst) prev_tlbi <= 1'b0;
    else     prev_tlbi <= ptw_tlbi;
  end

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

  logic        ptw_hit, ptw_fault, ptw_valid;
  logic [63:0] ptw_pa;
  AaPtw u_ptw (
    .clock(clk), .reset(rst),
    .io_mmuEn(mmu_en), .io_ttbr0(ptw_ttbr0), .io_tlbi(ptw_tlbi),
    .io_reqValid(ptw_req_valid), .io_reqWrite(ptw_req_write), .io_reqVa(ptw_va),
    .io_respHit(ptw_hit), .io_respPa(ptw_pa), .io_respFault(ptw_fault), .io_respFsc(),
    .io_ptwValid(ptw_valid), .io_ptwAddr(), .io_ptwHit(ptw_mem_hit), .io_ptwRdata(ptw_mem_rdata),
    .io_walkCount()
  );

  always @(posedge clk) begin
    if (!rst) begin
      p_dit_busy: assert (ba == bb);
      p_dit_done: assert (da_o == db_o);
      if (is_aut && !pac_ok) p_pac_trap: assert (cfi_a == 1'b1);
      p_ecc_mutex: assert (!(ce_a && ue_a));

      if (!mmu_en) begin
        p_ptw_bypass_hit: assert (ptw_hit == 1'b1);
        p_ptw_bypass_pa:  assert (ptw_pa == ptw_va);
      end
      if (mmu_en) begin
        p_ptw_hit_fault_mutex: assert (!(ptw_hit && ptw_fault));
        p_ptw_hit_walk_mutex:  assert (!(ptw_hit && ptw_valid));
      end
      if (prev_tlbi) begin
        p_ptw_tlbi_quiesce: assert (!ptw_valid && !ptw_fault);
        if (mmu_en) p_ptw_tlbi_flush: assert (!ptw_hit);
      end
    end
  end
endmodule
