prelude
import Init.Data.BitVec.Lemmas
import Init.Data.Nat.Lemmas
import Init.Omega
import Spec
import Expected
import StepLemmas

namespace Proof

open Trusted.MirAst Trusted.MirSemantics Anneal.MirWp StepLemmas

/-! ## Shared helpers -/

private theorem checkVal_struct5 {v0 v1 v2 v3 v4 : Val} {t0 t1 t2 t3 t4 : MirTy}
    (h0 : checkValV2 v0 t0 = true) (h1 : checkValV2 v1 t1 = true)
    (h2 : checkValV2 v2 t2 = true) (h3 : checkValV2 v3 t3 = true)
    (h4 : checkValV2 v4 t4 = true) :
    checkValV2List [v0, v1, v2, v3, v4] [t0, t1, t2, t3, t4] = true :=
  checkVal_list_cons h0 (checkVal_list_cons h1 (checkVal_list_cons h2
    (checkVal_list_cons h3 (checkVal_list_cons h4 rfl))))

/-! ## Body 0: `clamp_page_limit` + intra-crate call stepping lemma -/

private theorem clamp_page_limit_ok (q : Query) (hValid : ValidEntryArgsV2 Captured.body_0 q) :
    WellFormedV2 (entryProgForBody Captured.program 0) q ∧
    ¬ DivergesV2 (entryProgForBody Captured.program 0) q ∧
    match q.args with
    | [.scalar lim] =>
      let r := Spec.clampSpec 1 Spec.maxPageLimit lim.bits.toNat
      1 ≤ r ∧ r ≤ Spec.maxPageLimit ∧
      ∃ out : Out,
        BehaviorV2 (entryProgForBody Captured.program 0) q (.returned out) ∧
        out.ret = .scalar ⟨.isize, false, BitVec.ofNat 128 r⟩ ∧
        out.callerMem = q.callerMem
    | _ => False := by
  cases q with | mk args cm =>
  have hInit := initStateV2_entry (p := entryProgForBody Captured.program 0)
    (body := Captured.body_0) (hValid := hValid)
  let ⟨v0, hArgs, hChk0⟩ := checkArgs1 hValid.2.1
  let ⟨bits, hv0, hT⟩ := inv_scalar hChk0
  subst hv0; subst hArgs
  have hCM := hValid.1
  have hC := checkVal_uint hT
  have hBitsLt : bits.toNat < 2 ^ 64 := toNat_lt_of_trunc hT
  let post : TerminalOut → Prop := fun o =>
    o = .returned ⟨usz (BitVec.ofNat 128 (Spec.clampSpec 1 Spec.maxPageLimit bits.toNat)), cm⟩
  have hRuns : RunsV2 (entryProgForBody Captured.program 0) post
      (st 0 0 0 (initLocalsLoop Captured.body_0 [usz bits] 0 Captured.body_0.locals)
        cm (entryMemoryWithCaller cm)) := by
    refine step_live ?_
    refine step_live ?_
    refine step_assign_rfl hC ?_
    refine step_assign_binop (evalBinOp_cmp_uint hT rfl).1 rfl ?_
    refine step_switch_bool (fun hNotLt => ?_) (fun hLt => ?_)
    · have h1 : ¬ bits.toNat < 1 := by
        have := of_decide_eq_false hNotLt
        have hOne : (truncateBits .isize (BitVec.ofNat 128 1)).toNat = 1 := rfl
        rw [hOne] at this; exact this
      refine step_dead ?_
      refine step_live ?_
      refine step_live ?_
      refine step_assign_rfl hC ?_
      refine step_assign_binop (evalBinOp_cmp_uint hT rfl).2.2.1 rfl ?_
      refine step_switch_bool (fun hNotGt => ?_) (fun hGt => ?_)
      · have h2 : ¬ bits.toNat > 200 := by
          have := of_decide_eq_false hNotGt
          have hHi : (truncateBits .isize (BitVec.ofNat 128 200)).toNat = 200 := rfl
          rw [hHi] at this; exact this
        refine step_dead ?_
        refine step_assign_rfl hC ?_
        refine step_goto ?_
        refine step_dead ?_
        refine step_goto ?_
        refine step_dead ?_
        refine step_ret_entry hCM ?_
        have hEq : BitVec.ofNat 128 (Spec.clampSpec 1 Spec.maxPageLimit bits.toNat) = bits := by
          unfold Spec.clampSpec Spec.maxPageLimit
          rw [ite_eq_right h1, ite_eq_right h2]
          apply bitVec_eq_of_toNat_eq
          exact Nat.mod_eq_of_lt (Nat.lt_trans hBitsLt (by decide))
        show TerminalOut.returned ⟨usz bits, cm⟩ = _
        rw [hEq]
      · have h2 : bits.toNat > 200 := by
          have := of_decide_eq_true hGt
          have hHi : (truncateBits .isize (BitVec.ofNat 128 200)).toNat = 200 := rfl
          rw [hHi] at this; exact this
        refine step_dead ?_
        refine step_assign_rfl rfl ?_
        refine step_goto ?_
        refine step_dead ?_
        refine step_goto ?_
        refine step_dead ?_
        refine step_ret_entry hCM ?_
        show TerminalOut.returned ⟨usz (truncateBits .isize (BitVec.ofNat 128 200)), cm⟩ = _
        unfold Spec.clampSpec Spec.maxPageLimit
        rw [ite_eq_right h1, ite_eq_left h2]
        rfl
    · have h1 : bits.toNat < 1 := by
        have := of_decide_eq_true hLt
        have hOne : (truncateBits .isize (BitVec.ofNat 128 1)).toNat = 1 := rfl
        rw [hOne] at this; exact this
      refine step_dead ?_
      refine step_assign_rfl rfl ?_
      refine step_goto ?_
      refine step_dead ?_
      refine step_ret_entry hCM ?_
      show TerminalOut.returned ⟨usz (truncateBits .isize (BitVec.ofNat 128 1)), cm⟩ = _
      unfold Spec.clampSpec Spec.maxPageLimit
      rw [ite_eq_left h1]
      rfl
  let ⟨hWf, hNDiv, _, hBeh, hOut⟩ := wf_ndiv_beh_of_runsV2 hInit hRuns
  cases hOut
  refine ⟨hWf, hNDiv, ?_, ?_, _, hBeh, rfl, rfl⟩
  · unfold Spec.clampSpec Spec.maxPageLimit; split; omega; split <;> omega
  · unfold Spec.clampSpec Spec.maxPageLimit; split; omega; split <;> omega

private theorem step_call_clamp_page_limit {p : Program} {body : Body} {bb : BasicBlock}
    {d b i argLid dstLid tgt : Nat} {uw : UnwindAction} {nBits : BitVec 128}
    {l l1 l2 : List LocalSlot} {old : Option Val}
    {cm : CallerMemory} {m : MemoryState} {post : TerminalOut → Prop}
    (hNT : truncateBits .isize nBits = nBits)
    (hNext : RunsV2 p post (st d tgt 0 l2 cm m))
    (hCallee : Trusted.MirSemantics.getElem? p.bodies 0 = some Captured.body_0 := by rfl)
    (hBody : Trusted.MirSemantics.getElem? p.bodies d = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks b = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements i = none := by rfl)
    (hEnd : Nat.beq i bb.statements.length = true := by rfl)
    (hTerm : bb.terminator = .call 0 [.move ⟨argLid, []⟩] ⟨dstLid, []⟩ (some tgt) uw := by rfl)
    (hDstTy : Trusted.MirSemantics.getElem? body.locals dstLid =
      some (.int .isize false) := by rfl)
    (hEval : evalArgOperandsV2 body.locals l m [.move ⟨argLid, []⟩] =
      .ok ([(.int .isize false, usz nBits)], l1, m) := by rfl)
    (hOld : Trusted.MirSemantics.getElem? l1 dstLid = some (.immediate old) := by rfl)
    (hSet : setElem? l1 dstLid
      (im (usz (BitVec.ofNat 128 (Spec.clampSpec 1 Spec.maxPageLimit nBits.toNat)))) =
      some l2 := by rfl)
    (hUw : (fun
      | .cleanup _ => false
      | .continue_ | .unreachable | .terminate => true) uw = true := by rfl)
    (hMv : moveDefinitelyDisjoint [.move ⟨argLid, []⟩] ⟨dstLid, []⟩ = true := by rfl)
    (hInPlace : callInPlaceArgsV2 l [.move ⟨argLid, []⟩] = false := by rfl)
    (hDstMem : localIsIndirectV2 l dstLid = false := by rfl) :
    RunsV2 p post (st d b i l cm m) := by
  have hNC := checkVal_uint hNT
  have hNLt : nBits.toNat < 2 ^ 64 := toNat_lt_of_trunc hNT
  have hResLt : Spec.clampSpec 1 Spec.maxPageLimit nBits.toNat < 2 ^ 64 := by
    unfold Spec.clampSpec Spec.maxPageLimit; split; omega; split <;> omega
  have hResC := checkVal_uint (trunc_ofNat_u64 (w := .isize) rfl hResLt)
  have hChkArgs : checkArgsMatchV2 [usz nBits]
      ((Captured.body_0.locals.drop 1).take Captured.body_0.argumentCount) = true := by
    change (checkValV2 (usz nBits) (.int .isize false) && true) = true
    rw [hNC]; rfl
  have hCallStep := evalStepV2_call_ok_imm (p := p) (body := body) (calleeBody := Captured.body_0)
    (bb := bb) (frame := frameV2 d b i l) (callers := [])
    (mem := m) (mem1 := m) (cm := cm)
    (by unfold activeFrameBody; exact hBody)
    hBB hStmt hEnd hTerm hDstTy hCallee (by rfl) (by rfl) (by rfl)
    hEval (by rfl) (by rfl) hChkArgs (by rfl) (by rfl) (by rfl)
    hUw hMv hOld hInPlace hDstMem
  refine runsV2_step hCallStep ?_
  have hRetCaller : ∀ (retBits : BitVec 128),
      retBits = BitVec.ofNat 128 (Spec.clampSpec 1 Spec.maxPageLimit nBits.toNat) →
      RunsV2 p post (stackStateV2
        ({ defId := 0, blockIdx := 6, stmtIdx := 1,
           locals := [im (usz retBits), im (usz nBits), .dead, .dead, .dead, .dead],
           retDst? := some ⟨dstLid, []⟩, retTarget? := some tgt } ::
         { frameV2 d b i l with locals := l1 } :: []) cm m) := by
    intro retBits hEq
    subst hEq
    have hWr : writePlaceV2 body.locals l1 m ⟨dstLid, []⟩ (.int .isize false)
        (usz (BitVec.ofNat 128 (Spec.clampSpec 1 Spec.maxPageLimit nBits.toNat))) = .ok (l2, m) := by
      unfold writePlaceV2 resolvePlaceDestV2
      exact writePlaceDestV2_imm hResC hOld hSet
    have hStepRet := evalStepV2_return_call_ok (p := p) (body := Captured.body_0) (callerBody := body)
      (bb := Captured.body_0.basicBlocks[6]'(by decide)) (callerBb := bb)
      (f := { defId := 0, blockIdx := 6, stmtIdx := 1,
              locals := [im (usz (BitVec.ofNat 128 (Spec.clampSpec 1 Spec.maxPageLimit nBits.toNat))),
                         im (usz nBits), .dead, .dead, .dead, .dead],
              retDst? := some ⟨dstLid, []⟩, retTarget? := some tgt })
      (caller := { frameV2 d b i l with locals := l1 }) (rest := [])
      (m := m) (m1 := m) (m2 := m) (cm := cm)
      (by unfold activeFrameBody; exact hCallee)
      (by rfl) (by rfl) (by rfl) (by rfl) (by rfl) (by rfl) (by rfl)
      (by rfl) (by rfl) (by rfl) rfl rfl
      (by unfold activeFrameBody; exact hBody)
      hBB hTerm hDstTy hEnd (by rfl) hWr
    exact runsV2_step hStepRet hNext
  -- Step through body_0 above the caller frame
  refine step_live_c (hBody := hCallee) ?_
  refine step_live_c (hBody := hCallee) ?_
  refine step_assign_rfl_c hNC (hBody := hCallee) ?_
  refine step_assign_binop_c (evalBinOp_cmp_uint hNT rfl).1 rfl (hBody := hCallee) ?_
  refine step_switch_bool_c (hBody := hCallee) (fun hNotLt => ?_) (fun hLt => ?_)
  · have h1 : ¬ nBits.toNat < 1 := by
      have := of_decide_eq_false hNotLt
      have hOne : (truncateBits .isize (BitVec.ofNat 128 1)).toNat = 1 := rfl
      rw [hOne] at this; exact this
    refine step_dead_c (hBody := hCallee) ?_
    refine step_live_c (hBody := hCallee) ?_
    refine step_live_c (hBody := hCallee) ?_
    refine step_assign_rfl_c hNC (hBody := hCallee) ?_
    refine step_assign_binop_c (evalBinOp_cmp_uint hNT rfl).2.2.1 rfl (hBody := hCallee) ?_
    refine step_switch_bool_c (hBody := hCallee) (fun hNotGt => ?_) (fun hGt => ?_)
    · have h2 : ¬ nBits.toNat > 200 := by
        have := of_decide_eq_false hNotGt
        have hHi : (truncateBits .isize (BitVec.ofNat 128 200)).toNat = 200 := rfl
        rw [hHi] at this; exact this
      refine step_dead_c (hBody := hCallee) ?_
      refine step_assign_rfl_c hNC (hBody := hCallee) ?_
      refine step_goto_c (hBody := hCallee) ?_
      refine step_dead_c (hBody := hCallee) ?_
      refine step_goto_c (hBody := hCallee) ?_
      refine step_dead_c (hBody := hCallee) ?_
      refine hRetCaller nBits ?_
      unfold Spec.clampSpec Spec.maxPageLimit
      rw [ite_eq_right h1, ite_eq_right h2]
      apply bitVec_eq_of_toNat_eq
      exact (Nat.mod_eq_of_lt (Nat.lt_trans hNLt (by decide))).symm
    · have h2 : nBits.toNat > 200 := by
        have := of_decide_eq_true hGt
        have hHi : (truncateBits .isize (BitVec.ofNat 128 200)).toNat = 200 := rfl
        rw [hHi] at this; exact this
      refine step_dead_c (hBody := hCallee) ?_
      refine step_assign_rfl_c rfl (hBody := hCallee) ?_
      refine step_goto_c (hBody := hCallee) ?_
      refine step_dead_c (hBody := hCallee) ?_
      refine step_goto_c (hBody := hCallee) ?_
      refine step_dead_c (hBody := hCallee) ?_
      refine hRetCaller (truncateBits .isize (BitVec.ofNat 128 200)) ?_
      unfold Spec.clampSpec Spec.maxPageLimit
      rw [ite_eq_right h1, ite_eq_left h2]
      rfl
  · have h1 : nBits.toNat < 1 := by
      have := of_decide_eq_true hLt
      have hOne : (truncateBits .isize (BitVec.ofNat 128 1)).toNat = 1 := rfl
      rw [hOne] at this; exact this
    refine step_dead_c (hBody := hCallee) ?_
    refine step_assign_rfl_c rfl (hBody := hCallee) ?_
    refine step_goto_c (hBody := hCallee) ?_
    refine step_dead_c (hBody := hCallee) ?_
    refine hRetCaller (truncateBits .isize (BitVec.ofNat 128 1)) ?_
    unfold Spec.clampSpec Spec.maxPageLimit
    rw [ite_eq_left h1]
    rfl

/-! ## Body 4: `should_compact_log` -/

private def post4 (liveRec liveBytes totalRec totalBytes : BitVec 128)
    (cm : CallerMemory) : TerminalOut → Prop :=
  fun o =>
    ∃ out : Out,
      o = .returned out ∧
      out.callerMem = cm ∧
      match out.ret with
      | .bool compact =>
        compact = true ↔
          (totalRec.toNat ≥ liveRec.toNat + Spec.compactDeadRecords ∨
            (totalBytes.toNat ≥ liveBytes.toNat + Spec.compactDeadBytes ∧
              totalBytes.toNat ≥ liveBytes.toNat + liveBytes.toNat))
      | _ => False

private abbrev l4_bb8 (liveRec liveBytes totalRec totalBytes deadRec deadBytes : BitVec 128)
    (s11 s18 : LocalSlot) : List LocalSlot :=
  [ .immediate none, im (usz liveRec), im (usz liveBytes), im (usz totalRec), im (usz totalBytes),
    im (usz deadRec), .dead, .dead, .dead, .dead, .dead, s11,
    im (usz deadBytes), .immediate none, .dead, .dead, .dead, .dead, s18,
    .dead, .dead, .dead, .dead, .dead, .dead ]

private theorem body4_bb8
    {liveRec liveBytes totalRec totalBytes deadRec deadBytes : BitVec 128}
    {s11 s18 : LocalSlot} {cm : CallerMemory}
    (hCM : validCallerMemory cm = true)
    (hLiveBytesT : truncateBits .isize liveBytes = liveBytes)
    (hDeadRecT : truncateBits .isize deadRec = deadRec)
    (hDeadBytesT : truncateBits .isize deadBytes = deadBytes)
    (hDeadRecEq : deadRec.toNat =
      if totalRec.toNat > liveRec.toNat then totalRec.toNat - liveRec.toNat else 0)
    (hDeadBytesEq : deadBytes.toNat =
      if totalBytes.toNat > liveBytes.toNat then totalBytes.toNat - liveBytes.toNat else 0) :
    RunsV2 (entryProgForBody Captured.program 4) (post4 liveRec liveBytes totalRec totalBytes cm)
      (st 4 8 0 (l4_bb8 liveRec liveBytes totalRec totalBytes deadRec deadBytes s11 s18)
        cm (entryMemoryWithCaller cm)) := by
  have hLiveBytesC := checkVal_uint hLiveBytesT
  have hDeadRecC := checkVal_uint hDeadRecT
  have hDeadBytesC := checkVal_uint hDeadBytesT
  refine step_dead ?_
  refine step_live ?_
  refine step_live ?_
  refine step_assign_rfl hDeadRecC ?_
  refine step_assign_binop (evalBinOp_cmp_uint hDeadRecT rfl).2.2.2.1 rfl ?_
  refine step_switch_bool (fun hRecLt => ?_) (fun hRecGe => ?_)
  · have hRecLt' : deadRec.toNat < 16 := by
      have := of_decide_eq_false hRecLt
      have hC16 : (truncateBits .isize (BitVec.ofNat 128 16)).toNat = 16 := rfl
      rw [hC16] at this; omega
    refine step_dead ?_
    refine step_live ?_
    refine step_live ?_
    refine step_assign_rfl hDeadBytesC ?_
    refine step_assign_binop (evalBinOp_cmp_uint hDeadBytesT rfl).2.2.2.1 rfl ?_
    refine step_switch_bool (fun hBytesLt => ?_) (fun hBytesGe => ?_)
    · have hBytesLt' : deadBytes.toNat < 65536 := by
        have := of_decide_eq_false hBytesLt
        have hC64k : (truncateBits .isize (BitVec.ofNat 128 65536)).toNat = 65536 := rfl
        rw [hC64k] at this; omega
      refine step_dead ?_
      refine step_assign_rfl rfl ?_
      refine step_goto ?_
      refine step_dead ?_
      refine step_goto ?_
      refine step_dead ?_
      refine step_dead ?_
      refine step_dead ?_
      refine step_ret_entry hCM ?_
      refine ⟨_, rfl, rfl, ?_⟩
      dsimp only
      unfold Spec.compactDeadRecords Spec.compactDeadBytes
      constructor
      · intro h; cases h
      · intro h
        cases h with
        | inl hR => split at hDeadRecEq <;> omega
        | inr hB => split at hDeadBytesEq <;> omega
    · have hBytesGe' : deadBytes.toNat ≥ 65536 := by
        have := of_decide_eq_true hBytesGe
        have hC64k : (truncateBits .isize (BitVec.ofNat 128 65536)).toNat = 65536 := rfl
        rw [hC64k] at this; exact this
      refine step_dead ?_
      refine step_live ?_
      refine step_assign_rfl hDeadBytesC ?_
      refine step_live ?_
      refine step_assign_rfl hLiveBytesC ?_
      refine step_assign_binop (evalBinOp_cmp_uint hDeadBytesT hLiveBytesT).2.2.2.1 rfl ?_
      refine step_dead ?_
      refine step_dead ?_
      refine step_goto ?_
      refine step_dead ?_
      refine step_goto ?_
      refine step_dead ?_
      refine step_dead ?_
      refine step_dead ?_
      refine step_ret_entry hCM ?_
      refine ⟨_, rfl, rfl, ?_⟩
      dsimp only
      unfold Spec.compactDeadRecords Spec.compactDeadBytes
      constructor
      · intro h
        have hGe := of_decide_eq_true h
        right
        split at hDeadBytesEq <;> omega
      · intro h
        apply decide_eq_true
        cases h with
        | inl hR => split at hDeadRecEq <;> omega
        | inr hB => split at hDeadBytesEq <;> omega
  · have hRecGe' : deadRec.toNat ≥ 16 := by
      have := of_decide_eq_true hRecGe
      have hC16 : (truncateBits .isize (BitVec.ofNat 128 16)).toNat = 16 := rfl
      rw [hC16] at this; exact this
    refine step_dead ?_
    refine step_assign_rfl rfl ?_
    refine step_goto ?_
    refine step_dead ?_
    refine step_dead ?_
    refine step_dead ?_
    refine step_ret_entry hCM ?_
    refine ⟨_, rfl, rfl, ?_⟩
    dsimp only
    unfold Spec.compactDeadRecords Spec.compactDeadBytes
    constructor
    · intro _; left; split at hDeadRecEq <;> omega
    · intro _; rfl

private abbrev l4_bb4 (liveRec liveBytes totalRec totalBytes deadRec : BitVec 128)
    (s11 : LocalSlot) : List LocalSlot :=
  [ .immediate none, im (usz liveRec), im (usz liveBytes), im (usz totalRec), im (usz totalBytes),
    im (usz deadRec), .immediate none, .dead, .dead, .dead, .dead, s11,
    .dead, .dead, .dead, .dead, .dead, .dead, .immediate none,
    .dead, .dead, .dead, .dead, .dead, .dead ]

private theorem body4_bb4 {liveRec liveBytes totalRec totalBytes deadRec : BitVec 128}
    {s11 : LocalSlot} {cm : CallerMemory}
    (hCM : validCallerMemory cm = true)
    (hLiveBytesT : truncateBits .isize liveBytes = liveBytes)
    (hTotalBytesT : truncateBits .isize totalBytes = totalBytes)
    (hDeadRecT : truncateBits .isize deadRec = deadRec)
    (hDeadRecEq : deadRec.toNat =
      if totalRec.toNat > liveRec.toNat then totalRec.toNat - liveRec.toNat else 0) :
    RunsV2 (entryProgForBody Captured.program 4) (post4 liveRec liveBytes totalRec totalBytes cm)
      (st 4 4 0 (l4_bb4 liveRec liveBytes totalRec totalBytes deadRec s11)
        cm (entryMemoryWithCaller cm)) := by
  have hLiveBytesC := checkVal_uint hLiveBytesT
  have hTotalBytesC := checkVal_uint hTotalBytesT
  have hTotalBytesLt : totalBytes.toNat < 2 ^ 64 := toNat_lt_of_trunc hTotalBytesT
  refine step_dead ?_
  refine step_live ?_
  refine step_live ?_
  refine step_live ?_
  refine step_assign_rfl hTotalBytesC ?_
  refine step_live ?_
  refine step_assign_rfl hLiveBytesC ?_
  refine step_assign_binop (evalBinOp_cmp_uint hTotalBytesT hLiveBytesT).2.2.1 rfl ?_
  refine step_switch_bool (fun hNotGt => ?_) (fun hGt => ?_)
  · have hNotGt' : ¬ totalBytes.toNat > liveBytes.toNat := of_decide_eq_false hNotGt
    refine step_dead ?_
    refine step_dead ?_
    refine step_assign_rfl rfl ?_
    refine step_goto ?_
    refine body4_bb8 hCM hLiveBytesT hDeadRecT rfl hDeadRecEq ?_
    rw [ite_eq_right hNotGt']; rfl
  · have hGt' : totalBytes.toNat > liveBytes.toNat := of_decide_eq_true hGt
    have hLe : liveBytes.toNat ≤ totalBytes.toNat := by omega
    have hDiffLt : totalBytes.toNat - liveBytes.toNat < 2 ^ 64 := by omega
    have hDiffT := trunc_ofNat_u64 (w := .isize) rfl hDiffLt
    have hDiffC := checkVal_uint hDiffT
    refine step_dead ?_
    refine step_dead ?_
    refine step_live ?_
    refine step_assign_rfl hTotalBytesC ?_
    refine step_live ?_
    refine step_assign_rfl hLiveBytesC ?_
    refine step_assign_binop (evalBinOp_subWithOverflow_uint64 rfl hTotalBytesT hLiveBytesT hLe)
      (checkVal_tuple2 hDiffC rfl) ?_
    refine step_assert_ok ?_
    refine step_assign_rfl hDiffC ?_
    refine step_dead ?_
    refine step_dead ?_
    refine step_goto ?_
    refine body4_bb8 hCM hLiveBytesT hDeadRecT hDiffT hDeadRecEq ?_
    rw [toNat_ofNat_lt128 hDiffLt, ite_eq_left hGt']

private theorem should_compact_log_ok (q : Query) (hValid : ValidEntryArgsV2 Captured.body_4 q) :
    WellFormedV2 (entryProgForBody Captured.program 4) q ∧
    ¬ DivergesV2 (entryProgForBody Captured.program 4) q ∧
    match q.args with
    | [.scalar liveRecSv, .scalar liveBytesSv, .scalar totalRecSv, .scalar totalBytesSv] =>
      let liveRec := liveRecSv.bits.toNat
      let liveBytes := liveBytesSv.bits.toNat
      let totalRec := totalRecSv.bits.toNat
      let totalBytes := totalBytesSv.bits.toNat
      ∃ out : Out,
        BehaviorV2 (entryProgForBody Captured.program 4) q (.returned out) ∧
        out.callerMem = q.callerMem ∧
        match out.ret with
        | .bool compact =>
          compact = true ↔
            (totalRec ≥ liveRec + Spec.compactDeadRecords ∨
              (totalBytes ≥ liveBytes + Spec.compactDeadBytes ∧
                totalBytes ≥ liveBytes + liveBytes))
        | _ => False
    | _ => False := by
  cases q with | mk args cm =>
  have hInit := initStateV2_entry (p := entryProgForBody Captured.program 4)
    (body := Captured.body_4) (hValid := hValid)
  let ⟨v0, v1, v2, v3, hArgs, h0, h1, h2, h3⟩ := checkArgs4 hValid.2.1
  let ⟨liveRec, hv0, hLiveRecT⟩ := inv_scalar h0
  let ⟨liveBytes, hv1, hLiveBytesT⟩ := inv_scalar h1
  let ⟨totalRec, hv2, hTotalRecT⟩ := inv_scalar h2
  let ⟨totalBytes, hv3, hTotalBytesT⟩ := inv_scalar h3
  subst hv0; subst hv1; subst hv2; subst hv3; subst hArgs
  have hCM := hValid.1
  have hLiveRecC := checkVal_uint hLiveRecT
  have hTotalRecC := checkVal_uint hTotalRecT
  have hTotalRecLt : totalRec.toNat < 2 ^ 64 := toNat_lt_of_trunc hTotalRecT
  have hRuns : RunsV2 (entryProgForBody Captured.program 4)
      (post4 liveRec liveBytes totalRec totalBytes cm)
      (st 4 0 0 (initLocalsLoop Captured.body_4
        [usz liveRec, usz liveBytes, usz totalRec, usz totalBytes] 0 Captured.body_4.locals)
        cm (entryMemoryWithCaller cm)) := by
    refine step_live ?_
    refine step_live ?_
    refine step_live ?_
    refine step_assign_rfl hTotalRecC ?_
    refine step_live ?_
    refine step_assign_rfl hLiveRecC ?_
    refine step_assign_binop (evalBinOp_cmp_uint hTotalRecT hLiveRecT).2.2.1 rfl ?_
    refine step_switch_bool (fun hNotGt => ?_) (fun hGt => ?_)
    · have hNotGt' : ¬ totalRec.toNat > liveRec.toNat := of_decide_eq_false hNotGt
      refine step_dead ?_
      refine step_dead ?_
      refine step_assign_rfl rfl ?_
      refine step_goto ?_
      refine body4_bb4 hCM hLiveBytesT hTotalBytesT rfl ?_
      rw [ite_eq_right hNotGt']; rfl
    · have hGt' : totalRec.toNat > liveRec.toNat := of_decide_eq_true hGt
      have hLe : liveRec.toNat ≤ totalRec.toNat := by omega
      have hDiffLt : totalRec.toNat - liveRec.toNat < 2 ^ 64 := by omega
      have hDiffT := trunc_ofNat_u64 (w := .isize) rfl hDiffLt
      have hDiffC := checkVal_uint hDiffT
      refine step_dead ?_
      refine step_dead ?_
      refine step_live ?_
      refine step_assign_rfl hTotalRecC ?_
      refine step_live ?_
      refine step_assign_rfl hLiveRecC ?_
      refine step_assign_binop (evalBinOp_subWithOverflow_uint64 rfl hTotalRecT hLiveRecT hLe)
        (checkVal_tuple2 hDiffC rfl) ?_
      refine step_assert_ok ?_
      refine step_assign_rfl hDiffC ?_
      refine step_dead ?_
      refine step_dead ?_
      refine step_goto ?_
      refine body4_bb4 hCM hLiveBytesT hTotalBytesT hDiffT ?_
      rw [toNat_ofNat_lt128 hDiffLt, ite_eq_left hGt']
  let ⟨hWf, hNDiv, _, hBeh, out, hOutEq, hMem, hRet⟩ := wf_ndiv_beh_of_runsV2 hInit hRuns
  cases hOutEq
  exact ⟨hWf, hNDiv, out, hBeh, hMem, hRet⟩

/-! ## Body 3: `plan_latest_page` -/

private def post3 (total : BitVec 128) (limitOpt : Option Val)
    (cm : CallerMemory) : TerminalOut → Prop :=
  fun o =>
    ∃ out : Out,
      o = .returned out ∧
      out.callerMem = cm ∧
      match out.ret with
      | .tuple [.scalar startSv, .scalar endSv, .bool hasMore,
                .bool incremental, .optionVal prevOpt] =>
        let startIdx := startSv.bits.toNat
        let endIdx := endSv.bits.toNat
        startIdx ≤ endIdx ∧
        endIdx = total.toNat ∧
        (hasMore = true ↔ startIdx > 0) ∧
        incremental = false ∧
        prevOpt = none ∧
        (match Spec.optUsizeToNat limitOpt with
          | none => startIdx = 0
          | some n =>
            let ps := Spec.clampSpec 1 Spec.maxPageLimit n
            endIdx - startIdx ≤ ps ∧
            startIdx = if total.toNat > ps then total.toNat - ps else 0)
      | _ => False

private abbrev l3_bb8 (total nBits ps startB : BitVec 128) (s13 : LocalSlot) : List LocalSlot :=
  [ .immediate none, im (usz total), im (.optionVal (some (usz nBits))), .immediate none,
    im (usz nBits), im (usz ps), .dead, im (usz startB), .immediate none,
    .dead, .dead, .dead, .dead, s13, .dead, .dead, .dead, .dead, .dead, .dead, .dead ]

private theorem body3_bb8 {total nBits ps startB : BitVec 128}
    {s13 : LocalSlot} {cm : CallerMemory}
    (hCM : validCallerMemory cm = true)
    (hTotalT : truncateBits .isize total = total)
    (hStartT : truncateBits .isize startB = startB)
    (hPsEq : ps.toNat = Spec.clampSpec 1 Spec.maxPageLimit nBits.toNat)
    (hStartEq : startB.toNat = if total.toNat > ps.toNat then total.toNat - ps.toNat else 0) :
    RunsV2 (entryProgForBody Captured.program 3) (post3 total (some (usz nBits)) cm)
      (st 3 8 0 (l3_bb8 total nBits ps startB s13) cm (entryMemoryWithCaller cm)) := by
  have hTotalC := checkVal_uint hTotalT
  have hStartC := checkVal_uint hStartT
  refine step_dead ?_
  refine step_live ?_
  refine step_assign_rfl hStartC ?_
  refine step_live ?_
  refine step_assign_rfl hTotalC ?_
  refine step_live ?_
  refine step_live ?_
  refine step_assign_rfl hStartC ?_
  refine step_assign_binop (evalBinOp_cmp_uint hStartT rfl).2.2.1 rfl ?_
  refine step_dead ?_
  refine step_live ?_
  refine step_assign_rfl rfl ?_
  refine step_assign_struct ?_ ?_
  · exact checkVal_struct5 hStartC hTotalC rfl rfl rfl
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_goto ?_
  refine step_ret_entry hCM ?_
  refine ⟨_, rfl, rfl, ?_⟩
  dsimp only [argValues, Spec.optUsizeToNat]
  have hZ : (truncateBits .isize (BitVec.ofNat 128 0)).toNat = 0 := rfl
  rw [hZ]
  refine ⟨by split at hStartEq <;> omega, rfl,
    ⟨fun h => of_decide_eq_true h, fun h => decide_eq_true h⟩, rfl, rfl, ?_⟩
  rw [← hPsEq]
  refine ⟨by split at hStartEq <;> omega, hStartEq⟩

private theorem plan_latest_page_ok (q : Query) (hValid : ValidEntryArgsV2 Captured.body_3 q) :
    WellFormedV2 (entryProgForBody Captured.program 3) q ∧
    ¬ DivergesV2 (entryProgForBody Captured.program 3) q ∧
    match q.args with
    | [.scalar totalSv, .optionVal limitOpt] =>
      let total := totalSv.bits.toNat
      ∃ out : Out,
        BehaviorV2 (entryProgForBody Captured.program 3) q (.returned out) ∧
        out.callerMem = q.callerMem ∧
        match out.ret with
        | .tuple [.scalar startSv, .scalar endSv, .bool hasMore,
                  .bool incremental, .optionVal prevOpt] =>
          let startIdx := startSv.bits.toNat
          let endIdx := endSv.bits.toNat
          startIdx ≤ endIdx ∧
          endIdx = total ∧
          (hasMore = true ↔ startIdx > 0) ∧
          incremental = false ∧
          prevOpt = none ∧
          (match Spec.optUsizeToNat limitOpt with
            | none => startIdx = 0
            | some n =>
              let ps := Spec.clampSpec 1 Spec.maxPageLimit n
              endIdx - startIdx ≤ ps ∧
              startIdx = if total > ps then total - ps else 0)
        | _ => False
    | _ => False := by
  cases q with | mk args cm =>
  have hInit := initStateV2_entry (p := entryProgForBody Captured.program 3)
    (body := Captured.body_3) (hValid := hValid)
  let ⟨v0, v1, hArgs, h0, h1⟩ := checkArgs2 hValid.2.1
  let ⟨total, hv0, hTotalT⟩ := inv_scalar h0
  subst hv0; subst hArgs
  have hCM := hValid.1
  have hTotalC := checkVal_uint hTotalT
  have hTotalLt : total.toNat < 2 ^ 64 := toNat_lt_of_trunc hTotalT
  cases inv_option_usize h1 with
  | inl hNone =>
    subst hNone
    have hRuns : RunsV2 (entryProgForBody Captured.program 3) (post3 total none cm)
        (st 3 0 0 (initLocalsLoop Captured.body_3 [usz total, .optionVal none] 0 Captured.body_3.locals)
          cm (entryMemoryWithCaller cm)) := by
      refine step_nop ?_
      refine step_assign_rfl checkVal_discr0 ?_
      refine step_switch_opt_none ?_
      -- bb2
      refine step_live ?_
      refine step_assign_rfl hTotalC ?_
      refine step_live ?_
      refine step_assign_rfl rfl ?_
      refine step_assign_struct ?_ ?_
      · exact checkVal_struct5 rfl hTotalC rfl rfl rfl
      refine step_dead ?_
      refine step_dead ?_
      refine step_goto ?_
      refine step_ret_entry hCM ?_
      refine ⟨_, rfl, rfl, ?_⟩
      dsimp only [argValues, Spec.optUsizeToNat]
      have hZ : (truncateBits .isize (BitVec.ofNat 128 0)).toNat = 0 := rfl
      rw [hZ]
      exact ⟨by omega, rfl, ⟨(fun h => by cases h), (fun h => by omega)⟩, rfl, rfl, rfl⟩
    let ⟨hWf, hNDiv, _, hBeh, out, hOutEq, hMem, hRet⟩ := wf_ndiv_beh_of_runsV2 hInit hRuns
    cases hOutEq
    exact ⟨hWf, hNDiv, out, hBeh, hMem, hRet⟩
  | inr hSome =>
    let ⟨nBits, hv1, hNT⟩ := hSome
    subst hv1
    have hNC := checkVal_uint hNT
    have hPsLt : Spec.clampSpec 1 Spec.maxPageLimit nBits.toNat < 2 ^ 64 := by
      unfold Spec.clampSpec Spec.maxPageLimit; split; omega; split <;> omega
    have hPsT := trunc_ofNat_u64 (w := .isize) rfl hPsLt
    have hPsC := checkVal_uint hPsT
    have hRuns : RunsV2 (entryProgForBody Captured.program 3) (post3 total (some (usz nBits)) cm)
        (st 3 0 0 (initLocalsLoop Captured.body_3 [usz total, .optionVal (some (usz nBits))]
          0 Captured.body_3.locals) cm (entryMemoryWithCaller cm)) := by
      refine step_nop ?_
      refine step_assign_rfl checkVal_discr1 ?_
      refine step_switch_opt_some ?_
      -- bb3
      refine step_live ?_
      refine step_assign_rfl hNC ?_
      refine step_live ?_
      refine step_live ?_
      refine step_assign_rfl hNC ?_
      refine step_call_clamp_page_limit hNT ?_
      -- bb4
      refine step_dead ?_
      refine step_live ?_
      refine step_live ?_
      refine step_live ?_
      refine step_assign_rfl hTotalC ?_
      refine step_live ?_
      refine step_assign_rfl hPsC ?_
      refine step_assign_binop (evalBinOp_cmp_uint hTotalT hPsT).2.2.1 rfl ?_
      refine step_switch_bool (fun hNotGt => ?_) (fun hGt => ?_)
      · have hNotGt' : ¬ total.toNat > (BitVec.ofNat 128 (Spec.clampSpec 1 Spec.maxPageLimit nBits.toNat)).toNat :=
          of_decide_eq_false hNotGt
        refine step_dead ?_
        refine step_dead ?_
        refine step_assign_rfl rfl ?_
        refine step_goto ?_
        refine body3_bb8 hCM hTotalT rfl (toNat_ofNat_lt128 hPsLt) ?_
        rw [ite_eq_right hNotGt']; rfl
      · have hGt' : total.toNat > (BitVec.ofNat 128 (Spec.clampSpec 1 Spec.maxPageLimit nBits.toNat)).toNat :=
          of_decide_eq_true hGt
        have hLe : (BitVec.ofNat 128 (Spec.clampSpec 1 Spec.maxPageLimit nBits.toNat)).toNat ≤ total.toNat := by
          omega
        have hDiffLt : total.toNat - (BitVec.ofNat 128 (Spec.clampSpec 1 Spec.maxPageLimit nBits.toNat)).toNat < 2 ^ 64 := by
          omega
        have hDiffT := trunc_ofNat_u64 (w := .isize) rfl hDiffLt
        have hDiffC := checkVal_uint hDiffT
        refine step_dead ?_
        refine step_dead ?_
        refine step_live ?_
        refine step_assign_rfl hTotalC ?_
        refine step_live ?_
        refine step_assign_rfl hPsC ?_
        refine step_assign_binop (evalBinOp_subWithOverflow_uint64 rfl hTotalT hPsT hLe)
          (checkVal_tuple2 hDiffC rfl) ?_
        refine step_assert_ok ?_
        refine step_assign_rfl hDiffC ?_
        refine step_dead ?_
        refine step_dead ?_
        refine step_goto ?_
        refine body3_bb8 hCM hTotalT hDiffT (toNat_ofNat_lt128 hPsLt) ?_
        rw [toNat_ofNat_lt128 hDiffLt, ite_eq_left hGt']
    let ⟨hWf, hNDiv, _, hBeh, out, hOutEq, hMem, hRet⟩ := wf_ndiv_beh_of_runsV2 hInit hRuns
    cases hOutEq
    exact ⟨hWf, hNDiv, out, hBeh, hMem, hRet⟩

/-! ## Body 2: `plan_before_page` -/

private def post2 (total : BitVec 128) (beforeOpt limitOpt : Option Val)
    (cm : CallerMemory) : TerminalOut → Prop :=
  fun o =>
    ∃ out : Out,
      o = .returned out ∧
      out.callerMem = cm ∧
      match out.ret with
      | .tuple [.scalar startSv, .scalar endSv, .bool hasMore,
                .bool incremental, .optionVal prevOpt] =>
        let pageSize := match Spec.optUsizeToNat limitOpt with
          | none => Spec.defaultPageLimit
          | some n => Spec.clampSpec 1 Spec.maxPageLimit n
        let startIdx := startSv.bits.toNat
        let endIdx := endSv.bits.toNat
        startIdx ≤ endIdx ∧
        endIdx ≤ total.toNat ∧
        endIdx - startIdx ≤ pageSize ∧
        (hasMore = true ↔ startIdx > 0) ∧
        incremental = false ∧
        prevOpt = none ∧
        (match Spec.optUsizeToNat beforeOpt with
          | none => startIdx = 0 ∧ endIdx = 0
          | some pPos =>
            endIdx = Spec.natMin total.toNat pPos ∧
            startIdx = if endIdx > pageSize then endIdx - pageSize else 0)
      | _ => False

private abbrev l2_bb14 (total pBits : BitVec 128) (limitOpt : Option Val)
    (posB psB startB : BitVec 128) (s22 : LocalSlot) : List LocalSlot :=
  [ .immediate none, im (usz total), im (.optionVal (some (usz pBits))), im (.optionVal limitOpt),
    im (usz posB), .immediate none, .dead, .dead, .dead, .dead, .immediate none, .dead,
    im (usz psB), .immediate none, .dead, .dead,
    im (usz startB), .immediate none, .dead, .dead, .dead, .dead, s22,
    .dead, .dead, .dead, .dead, .dead ]

private theorem body2_bb14 {total pBits posB psB startB : BitVec 128}
    {limitOpt : Option Val} {s22 : LocalSlot} {cm : CallerMemory}
    (hCM : validCallerMemory cm = true)
    (hPosT : truncateBits .isize posB = posB)
    (hStartT : truncateBits .isize startB = startB)
    (hPosEq : posB.toNat = Spec.natMin total.toNat pBits.toNat)
    (hPsEq : psB.toNat = match Spec.optUsizeToNat limitOpt with
      | none => Spec.defaultPageLimit
      | some n => Spec.clampSpec 1 Spec.maxPageLimit n)
    (hStartEq : startB.toNat = if posB.toNat > psB.toNat then posB.toNat - psB.toNat else 0) :
    RunsV2 (entryProgForBody Captured.program 2) (post2 total (some (usz pBits)) limitOpt cm)
      (st 2 14 0 (l2_bb14 total pBits limitOpt posB psB startB s22)
        cm (entryMemoryWithCaller cm)) := by
  have hPosC := checkVal_uint hPosT
  have hStartC := checkVal_uint hStartT
  refine step_dead ?_
  refine step_live ?_
  refine step_assign_rfl hStartC ?_
  refine step_live ?_
  refine step_assign_rfl hPosC ?_
  refine step_live ?_
  refine step_live ?_
  refine step_assign_rfl hStartC ?_
  refine step_assign_binop (evalBinOp_cmp_uint hStartT rfl).2.2.1 rfl ?_
  refine step_dead ?_
  refine step_live ?_
  refine step_assign_rfl rfl ?_
  refine step_assign_struct ?_ ?_
  · exact checkVal_struct5 hStartC hPosC rfl rfl rfl
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_goto ?_
  refine step_ret_entry hCM ?_
  refine ⟨_, rfl, rfl, ?_⟩
  dsimp only [argValues]
  have hZ : (truncateBits .isize (BitVec.ofNat 128 0)).toNat = 0 := rfl
  rw [hZ]
  rw [← hPsEq]
  refine ⟨by split at hStartEq <;> omega, ?_, by split at hStartEq <;> omega,
    ⟨fun h => of_decide_eq_true h, fun h => decide_eq_true h⟩, rfl, rfl, ?_⟩
  · unfold Spec.natMin at hPosEq; split at hPosEq <;> omega
  · dsimp only [Spec.optUsizeToNat]; exact ⟨hPosEq, hStartEq⟩

private abbrev l2_bb10 (total pBits : BitVec 128) (limitOpt : Option Val)
    (posB psB : BitVec 128) : List LocalSlot :=
  [ .immediate none, im (usz total), im (.optionVal (some (usz pBits))), im (.optionVal limitOpt),
    im (usz posB), .immediate none, .dead, .dead, .dead, .dead, .immediate none, .dead,
    im (usz psB), .immediate none, .dead, .dead,
    .dead, .dead, .dead, .dead, .dead, .dead, .immediate none,
    .dead, .dead, .dead, .dead, .dead ]

private theorem body2_bb10 {total pBits posB psB : BitVec 128}
    {limitOpt : Option Val} {cm : CallerMemory}
    (hCM : validCallerMemory cm = true)
    (hPosT : truncateBits .isize posB = posB)
    (hPsT : truncateBits .isize psB = psB)
    (hPosEq : posB.toNat = Spec.natMin total.toNat pBits.toNat)
    (hPsEq : psB.toNat = match Spec.optUsizeToNat limitOpt with
      | none => Spec.defaultPageLimit
      | some n => Spec.clampSpec 1 Spec.maxPageLimit n) :
    RunsV2 (entryProgForBody Captured.program 2) (post2 total (some (usz pBits)) limitOpt cm)
      (st 2 10 0 (l2_bb10 total pBits limitOpt posB psB) cm (entryMemoryWithCaller cm)) := by
  have hPosC := checkVal_uint hPosT
  have hPsC := checkVal_uint hPsT
  have hPosLt : posB.toNat < 2 ^ 64 := toNat_lt_of_trunc hPosT
  refine step_live ?_
  refine step_live ?_
  refine step_live ?_
  refine step_assign_rfl hPosC ?_
  refine step_live ?_
  refine step_assign_rfl hPsC ?_
  refine step_assign_binop (evalBinOp_cmp_uint hPosT hPsT).2.2.1 rfl ?_
  refine step_switch_bool (fun hNotGt => ?_) (fun hGt => ?_)
  · have hNotGt' : ¬ posB.toNat > psB.toNat := of_decide_eq_false hNotGt
    refine step_dead ?_
    refine step_dead ?_
    refine step_assign_rfl rfl ?_
    refine step_goto ?_
    refine body2_bb14 hCM hPosT rfl hPosEq hPsEq ?_
    rw [ite_eq_right hNotGt']; rfl
  · have hGt' : posB.toNat > psB.toNat := of_decide_eq_true hGt
    have hLe : psB.toNat ≤ posB.toNat := by omega
    have hDiffLt : posB.toNat - psB.toNat < 2 ^ 64 := by omega
    have hDiffT := trunc_ofNat_u64 (w := .isize) rfl hDiffLt
    have hDiffC := checkVal_uint hDiffT
    refine step_dead ?_
    refine step_dead ?_
    refine step_live ?_
    refine step_assign_rfl hPosC ?_
    refine step_live ?_
    refine step_assign_rfl hPsC ?_
    refine step_assign_binop (evalBinOp_subWithOverflow_uint64 rfl hPosT hPsT hLe)
      (checkVal_tuple2 hDiffC rfl) ?_
    refine step_assert_ok ?_
    refine step_assign_rfl hDiffC ?_
    refine step_dead ?_
    refine step_dead ?_
    refine step_goto ?_
    refine body2_bb14 hCM hPosT hDiffT hPosEq hPsEq ?_
    rw [toNat_ofNat_lt128 hDiffLt, ite_eq_left hGt']

private abbrev l2_bb6 (total pBits : BitVec 128) (limitOpt : Option Val)
    (posB : BitVec 128) : List LocalSlot :=
  [ .immediate none, im (usz total), im (.optionVal (some (usz pBits))), im (.optionVal limitOpt),
    im (usz posB), .immediate none, im (usz pBits), .immediate none, .dead, .dead,
    .immediate none, .dead, .dead, .immediate none, .dead, .dead,
    .dead, .dead, .dead, .dead, .dead, .dead, .immediate none,
    .dead, .dead, .dead, .dead, .dead ]

private theorem body2_bb6 {total pBits posB : BitVec 128}
    {limitOpt : Option Val} {cm : CallerMemory}
    (hCM : validCallerMemory cm = true)
    (hPosT : truncateBits .isize posB = posB)
    (hLimChk : checkValV2 (.optionVal limitOpt) (.option (.int .isize false)) = true)
    (hPosEq : posB.toNat = Spec.natMin total.toNat pBits.toNat) :
    RunsV2 (entryProgForBody Captured.program 2) (post2 total (some (usz pBits)) limitOpt cm)
      (st 2 6 0 (l2_bb6 total pBits limitOpt posB) cm (entryMemoryWithCaller cm)) := by
  cases inv_option_usize hLimChk with
  | inl hNone =>
    cases hNone
    refine step_dead ?_
    refine step_dead ?_
    refine step_live ?_
    refine step_nop ?_
    refine step_assign_rfl checkVal_discr0 ?_
    refine step_switch_opt_none ?_
    -- bb7
    refine step_assign_rfl rfl ?_
    refine step_goto ?_
    refine body2_bb10 hCM hPosT rfl hPosEq rfl
  | inr hSome =>
    let ⟨nBits, hEq, hNT⟩ := hSome
    cases hEq
    have hNC := checkVal_uint hNT
    have hPsLt : Spec.clampSpec 1 Spec.maxPageLimit nBits.toNat < 2 ^ 64 := by
      unfold Spec.clampSpec Spec.maxPageLimit; split; omega; split <;> omega
    have hPsT := trunc_ofNat_u64 (w := .isize) rfl hPsLt
    refine step_dead ?_
    refine step_dead ?_
    refine step_live ?_
    refine step_nop ?_
    refine step_assign_rfl checkVal_discr1 ?_
    refine step_switch_opt_some ?_
    -- bb8
    refine step_live ?_
    refine step_assign_rfl hNC ?_
    refine step_live ?_
    refine step_assign_rfl hNC ?_
    refine step_call_clamp_page_limit hNT ?_
    -- bb9
    refine step_dead ?_
    refine step_dead ?_
    refine step_goto ?_
    refine body2_bb10 hCM hPosT hPsT hPosEq (toNat_ofNat_lt128 hPsLt)

private theorem plan_before_page_ok (q : Query) (hValid : ValidEntryArgsV2 Captured.body_2 q) :
    WellFormedV2 (entryProgForBody Captured.program 2) q ∧
    ¬ DivergesV2 (entryProgForBody Captured.program 2) q ∧
    match q.args with
    | [.scalar totalSv, .optionVal beforeOpt, .optionVal limitOpt] =>
      let total := totalSv.bits.toNat
      let pageSize := match Spec.optUsizeToNat limitOpt with
        | none => Spec.defaultPageLimit
        | some n => Spec.clampSpec 1 Spec.maxPageLimit n
      ∃ out : Out,
        BehaviorV2 (entryProgForBody Captured.program 2) q (.returned out) ∧
        out.callerMem = q.callerMem ∧
        match out.ret with
        | .tuple [.scalar startSv, .scalar endSv, .bool hasMore,
                  .bool incremental, .optionVal prevOpt] =>
          let startIdx := startSv.bits.toNat
          let endIdx := endSv.bits.toNat
          startIdx ≤ endIdx ∧
          endIdx ≤ total ∧
          endIdx - startIdx ≤ pageSize ∧
          (hasMore = true ↔ startIdx > 0) ∧
          incremental = false ∧
          prevOpt = none ∧
          (match Spec.optUsizeToNat beforeOpt with
            | none => startIdx = 0 ∧ endIdx = 0
            | some pPos =>
              endIdx = Spec.natMin total pPos ∧
              startIdx = if endIdx > pageSize then endIdx - pageSize else 0)
        | _ => False
    | _ => False := by
  cases q with | mk args cm =>
  have hInit := initStateV2_entry (p := entryProgForBody Captured.program 2)
    (body := Captured.body_2) (hValid := hValid)
  let ⟨v0, v1, v2, hArgs, h0, h1, h2⟩ := checkArgs3 hValid.2.1
  let ⟨total, hv0, hTotalT⟩ := inv_scalar h0
  subst hv0; subst hArgs
  have hCM := hValid.1
  have hTotalC := checkVal_uint hTotalT
  have hLimOpt : ∃ o, v2 = .optionVal o := by
    cases inv_option_usize h2 with
    | inl h => exact ⟨none, h⟩
    | inr h => let ⟨b, hb, _⟩ := h; exact ⟨some (usz b), hb⟩
  let ⟨limitOpt, hv2⟩ := hLimOpt
  subst hv2
  cases inv_option_usize h1 with
  | inl hNone =>
    subst hNone
    have hRuns : RunsV2 (entryProgForBody Captured.program 2) (post2 total none limitOpt cm)
        (st 2 0 0 (initLocalsLoop Captured.body_2
          [usz total, .optionVal none, .optionVal limitOpt] 0 Captured.body_2.locals)
          cm (entryMemoryWithCaller cm)) := by
      refine step_live ?_
      refine step_nop ?_
      refine step_assign_rfl checkVal_discr0 ?_
      refine step_switch_opt_none ?_
      -- bb2
      refine step_live ?_
      refine step_assign_rfl rfl ?_
      refine step_assign_struct ?_ ?_
      · exact checkVal_struct5 rfl rfl rfl rfl rfl
      refine step_dead ?_
      refine step_dead ?_
      refine step_goto ?_
      refine step_ret_entry hCM ?_
      refine ⟨_, rfl, rfl, ?_⟩
      dsimp only [argValues, Spec.optUsizeToNat]
      have hZ : (truncateBits .isize (BitVec.ofNat 128 0)).toNat = 0 := rfl
      rw [hZ]
      exact ⟨by omega, by omega, by omega, ⟨(fun h => by cases h), (fun h => by omega)⟩,
        rfl, rfl, rfl, rfl⟩
    let ⟨hWf, hNDiv, _, hBeh, out, hOutEq, hMem, hRet⟩ := wf_ndiv_beh_of_runsV2 hInit hRuns
    cases hOutEq
    exact ⟨hWf, hNDiv, out, hBeh, hMem, hRet⟩
  | inr hSome =>
    let ⟨pBits, hv1, hPT⟩ := hSome
    subst hv1
    have hPC := checkVal_uint hPT
    have hRuns : RunsV2 (entryProgForBody Captured.program 2)
        (post2 total (some (usz pBits)) limitOpt cm)
        (st 2 0 0 (initLocalsLoop Captured.body_2
          [usz total, .optionVal (some (usz pBits)), .optionVal limitOpt] 0 Captured.body_2.locals)
          cm (entryMemoryWithCaller cm)) := by
      refine step_live ?_
      refine step_nop ?_
      refine step_assign_rfl checkVal_discr1 ?_
      refine step_switch_opt_some ?_
      -- bb3
      refine step_live ?_
      refine step_assign_rfl hPC ?_
      refine step_live ?_
      refine step_live ?_
      refine step_assign_rfl hPC ?_
      refine step_live ?_
      refine step_assign_rfl hTotalC ?_
      refine step_assign_binop (evalBinOp_cmp_uint hPT hTotalT).2.2.1 rfl ?_
      refine step_switch_bool (fun hNotGt => ?_) (fun hGt => ?_)
      · have hNotGt' : ¬ pBits.toNat > total.toNat := of_decide_eq_false hNotGt
        refine step_dead ?_
        refine step_dead ?_
        refine step_assign_rfl hPC ?_
        refine step_goto ?_
        exact body2_bb6 hCM hPT h2 (by unfold Spec.natMin; split <;> omega)
      · have hGt' : pBits.toNat > total.toNat := of_decide_eq_true hGt
        refine step_dead ?_
        refine step_dead ?_
        refine step_assign_rfl hTotalC ?_
        refine step_goto ?_
        exact body2_bb6 hCM hTotalT h2 (by unfold Spec.natMin; split <;> omega)
    let ⟨hWf, hNDiv, _, hBeh, out, hOutEq, hMem, hRet⟩ := wf_ndiv_beh_of_runsV2 hInit hRuns
    cases hOutEq
    exact ⟨hWf, hNDiv, out, hBeh, hMem, hRet⟩

/-! ## Body 1: `plan_after_seq_page` -/

private def post1 (total tabSeq afterSeq : BitVec 128) (firstPosOpt limitOpt : Option Val)
    (cm : CallerMemory) : TerminalOut → Prop :=
  fun o =>
    ∃ out : Out,
      o = .returned out ∧
      out.callerMem = cm ∧
      match out.ret with
      | .tuple [.scalar startSv, .scalar endSv, .bool hasMore,
                .bool incremental, .optionVal prevOpt] =>
        let maxInc := match Spec.optUsizeToNat limitOpt with
          | none => Spec.maxPageLimit
          | some n => Spec.clampSpec 1 Spec.maxPageLimit n
        let pageSize := match Spec.optUsizeToNat limitOpt with
          | none => Spec.defaultPageLimit
          | some n => Spec.clampSpec 1 Spec.maxPageLimit n
        let startIdx := startSv.bits.toNat
        let endIdx := endSv.bits.toNat
        startIdx ≤ endIdx ∧
        endIdx = total.toNat ∧
        (hasMore = true ↔ (incremental = false ∧ startIdx > 0) ∨
          (incremental = true ∧
            afterSeq.toNat < tabSeq.toNat ∧
            match Spec.optUsizeToNat firstPosOpt with
            | none => False
            | some pos => pos ≤ total.toNat ∧ total.toNat - pos ≤ maxInc ∧ pos > 0)) ∧
        endIdx - startIdx ≤ (if incremental then maxInc else pageSize) ∧
        (incremental = true ↔
          (afterSeq.toNat = tabSeq.toNat ∨
            (afterSeq.toNat < tabSeq.toNat ∧
              match Spec.optUsizeToNat firstPosOpt with
              | none => True
              | some pos => pos ≤ total.toNat ∧ total.toNat - pos ≤ maxInc))) ∧
        (match prevOpt with
          | none => incremental = false ∨ startIdx = 0
          | some (.scalar pSv) =>
            incremental = true ∧ pSv.bits.toNat < total.toNat ∧ pSv.bits.toNat + 1 = startIdx
          | some _ => False)
      | _ => False

private abbrev l1_mid29 (s37 : LocalSlot) : List LocalSlot :=
  [ .dead, .dead, .dead, .dead, .immediate none, .dead, .dead, .dead, .dead, .dead,
    .immediate none, .immediate none, .dead, .dead, .dead, .dead, .dead, .dead, .immediate none,
    .dead, .dead, .dead, .dead, .dead, .dead, .dead, .dead, .dead, s37, .dead, .immediate none ]

private abbrev l1_bb29 (total tabSeq afterSeq : BitVec 128) (firstPosOpt limitOpt : Option Val)
    (psB startB : BitVec 128) (s37 s56 : LocalSlot) : List LocalSlot :=
  [ .immediate none, im (usz total), im (u64 tabSeq), im (u64 afterSeq),
    im (.optionVal firstPosOpt), im (.optionVal limitOpt),
    .dead, .dead, .dead, .dead, .immediate none, .dead, .dead, .dead, .dead, .dead, .dead, .dead, .dead,
    .immediate none, .immediate none, .dead, .dead, .dead, .dead, .dead, .dead, .immediate none,
    .dead, .dead, .dead, .dead, .dead, .dead, .dead, .dead, .dead, s37, .dead, .immediate none,
    .dead, .dead, .dead, .dead, .dead, .dead,
    im (usz psB), .immediate none, .dead, .dead,
    im (usz startB), .immediate none, .dead, .dead, .dead, .dead, s56,
    .dead, .dead, .dead, .dead, .dead ]

private theorem body1_bb29 {total tabSeq afterSeq psB startB : BitVec 128}
    {firstPosOpt limitOpt : Option Val} {s37 s56 : LocalSlot} {cm : CallerMemory}
    (hCM : validCallerMemory cm = true)
    (hTotalT : truncateBits .isize total = total)
    (hStartT : truncateBits .isize startB = startB)
    (hPsEq : psB.toNat = match Spec.optUsizeToNat limitOpt with
      | none => Spec.defaultPageLimit
      | some n => Spec.clampSpec 1 Spec.maxPageLimit n)
    (hStartEq : startB.toNat = if total.toNat > psB.toNat then total.toNat - psB.toNat else 0)
    (hNotInc : ¬ (afterSeq.toNat = tabSeq.toNat ∨
      (afterSeq.toNat < tabSeq.toNat ∧
        match Spec.optUsizeToNat firstPosOpt with
        | none => True
        | some pos => pos ≤ total.toNat ∧ total.toNat - pos ≤
            (match Spec.optUsizeToNat limitOpt with
             | none => Spec.maxPageLimit
             | some n => Spec.clampSpec 1 Spec.maxPageLimit n)))) :
    RunsV2 (entryProgForBody Captured.program 1)
      (post1 total tabSeq afterSeq firstPosOpt limitOpt cm)
      (st 1 29 0 (l1_bb29 total tabSeq afterSeq firstPosOpt limitOpt psB startB s37 s56)
        cm (entryMemoryWithCaller cm)) := by
  have hTotalC := checkVal_uint hTotalT
  have hStartC := checkVal_uint hStartT
  refine step_dead ?_
  refine step_live ?_
  refine step_assign_rfl hStartC ?_
  refine step_live ?_
  refine step_assign_rfl hTotalC ?_
  refine step_live ?_
  refine step_live ?_
  refine step_assign_rfl hStartC ?_
  refine step_assign_binop (evalBinOp_cmp_uint hStartT rfl).2.2.1 rfl ?_
  refine step_dead ?_
  refine step_live ?_
  refine step_assign_rfl rfl ?_
  refine step_assign_struct ?_ ?_
  · exact checkVal_struct5 hStartC hTotalC rfl rfl rfl
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_goto ?_
  -- bb31
  refine step_ret_entry hCM ?_
  refine ⟨_, rfl, rfl, ?_⟩
  dsimp only [argValues]
  have hZ : (truncateBits .isize (BitVec.ofNat 128 0)).toNat = 0 := rfl
  rw [hZ]
  refine ⟨by split at hStartEq <;> omega, rfl, ?_, ?_, ?_, Or.inl rfl⟩
  · constructor
    · intro h; left; exact ⟨rfl, of_decide_eq_true h⟩
    · intro h
      cases h with
      | inl h1 => exact decide_eq_true h1.2
      | inr h2 => cases h2.1
  · rw [ite_eq_right Bool.false_ne_true, ← hPsEq]
    split at hStartEq <;> omega
  · constructor
    · intro h; cases h
    · intro h; exact False.elim (hNotInc h)

private abbrev l1_bb25 (total tabSeq afterSeq : BitVec 128) (firstPosOpt limitOpt : Option Val)
    (psB : BitVec 128) (s37 : LocalSlot) : List LocalSlot :=
  [ .immediate none, im (usz total), im (u64 tabSeq), im (u64 afterSeq),
    im (.optionVal firstPosOpt), im (.optionVal limitOpt),
    .dead, .dead, .dead, .dead, .immediate none, .dead, .dead, .dead, .dead, .dead, .dead, .dead, .dead,
    .immediate none, .immediate none, .dead, .dead, .dead, .dead, .dead, .dead, .immediate none,
    .dead, .dead, .dead, .dead, .dead, .dead, .dead, .dead, .dead, s37, .dead, .immediate none,
    .dead, .dead, .dead, .dead, .dead, .dead,
    im (usz psB), .immediate none, .dead, .dead,
    .dead, .dead, .dead, .dead, .dead, .dead, .immediate none,
    .dead, .dead, .dead, .dead, .dead ]

private theorem body1_bb25 {total tabSeq afterSeq psB : BitVec 128}
    {firstPosOpt limitOpt : Option Val} {s37 : LocalSlot} {cm : CallerMemory}
    (hCM : validCallerMemory cm = true)
    (hTotalT : truncateBits .isize total = total)
    (hPsT : truncateBits .isize psB = psB)
    (hPsEq : psB.toNat = match Spec.optUsizeToNat limitOpt with
      | none => Spec.defaultPageLimit
      | some n => Spec.clampSpec 1 Spec.maxPageLimit n)
    (hNotInc : ¬ (afterSeq.toNat = tabSeq.toNat ∨
      (afterSeq.toNat < tabSeq.toNat ∧
        match Spec.optUsizeToNat firstPosOpt with
        | none => True
        | some pos => pos ≤ total.toNat ∧ total.toNat - pos ≤
            (match Spec.optUsizeToNat limitOpt with
             | none => Spec.maxPageLimit
             | some n => Spec.clampSpec 1 Spec.maxPageLimit n)))) :
    RunsV2 (entryProgForBody Captured.program 1)
      (post1 total tabSeq afterSeq firstPosOpt limitOpt cm)
      (st 1 25 0 (l1_bb25 total tabSeq afterSeq firstPosOpt limitOpt psB s37)
        cm (entryMemoryWithCaller cm)) := by
  have hTotalC := checkVal_uint hTotalT
  have hPsC := checkVal_uint hPsT
  have hTotalLt : total.toNat < 2 ^ 64 := toNat_lt_of_trunc hTotalT
  refine step_live ?_
  refine step_live ?_
  refine step_live ?_
  refine step_assign_rfl hTotalC ?_
  refine step_live ?_
  refine step_assign_rfl hPsC ?_
  refine step_assign_binop (evalBinOp_cmp_uint hTotalT hPsT).2.2.1 rfl ?_
  refine step_switch_bool (fun hNotGt => ?_) (fun hGt => ?_)
  · have hNotGt' : ¬ total.toNat > psB.toNat := of_decide_eq_false hNotGt
    refine step_dead ?_
    refine step_dead ?_
    refine step_assign_rfl rfl ?_
    refine step_goto ?_
    refine body1_bb29 hCM hTotalT rfl hPsEq ?_ hNotInc
    rw [ite_eq_right hNotGt']; rfl
  · have hGt' : total.toNat > psB.toNat := of_decide_eq_true hGt
    have hLe : psB.toNat ≤ total.toNat := by omega
    have hDiffLt : total.toNat - psB.toNat < 2 ^ 64 := by omega
    have hDiffT := trunc_ofNat_u64 (w := .isize) rfl hDiffLt
    have hDiffC := checkVal_uint hDiffT
    refine step_dead ?_
    refine step_dead ?_
    refine step_live ?_
    refine step_assign_rfl hTotalC ?_
    refine step_live ?_
    refine step_assign_rfl hPsC ?_
    refine step_assign_binop (evalBinOp_subWithOverflow_uint64 rfl hTotalT hPsT hLe)
      (checkVal_tuple2 hDiffC rfl) ?_
    refine step_assert_ok ?_
    refine step_assign_rfl hDiffC ?_
    refine step_dead ?_
    refine step_dead ?_
    refine step_goto ?_
    refine body1_bb29 hCM hTotalT hDiffT hPsEq ?_ hNotInc
    rw [toNat_ofNat_lt128 hDiffLt, ite_eq_left hGt']

private abbrev l1_bb21 (total tabSeq afterSeq : BitVec 128) (firstPosOpt limitOpt : Option Val)
    (s37 : LocalSlot) : List LocalSlot :=
  [ .immediate none, im (usz total), im (u64 tabSeq), im (u64 afterSeq),
    im (.optionVal firstPosOpt), im (.optionVal limitOpt),
    .dead, .dead, .dead, .dead, .immediate none, .dead, .dead, .dead, .dead,
    im .unit, .immediate none, .dead, .dead,
    .immediate none, .immediate none, .dead, .dead, .dead, .dead, .dead, .dead, .immediate none,
    .dead, .dead, .dead, .dead, .dead, .dead, .dead, .dead, .dead, s37, .dead, .immediate none,
    .dead, .dead, .dead, .dead, .dead, .dead,
    .dead, .immediate none, .dead, .dead,
    .dead, .dead, .dead, .dead, .dead, .dead, .immediate none,
    .dead, .dead, .dead, .dead, .dead ]

private theorem body1_bb21 {total tabSeq afterSeq : BitVec 128}
    {firstPosOpt limitOpt : Option Val} {s37 : LocalSlot} {cm : CallerMemory}
    (hCM : validCallerMemory cm = true)
    (hTotalT : truncateBits .isize total = total)
    (hLimChk : checkValV2 (.optionVal limitOpt) (.option (.int .isize false)) = true)
    (hNotInc : ¬ (afterSeq.toNat = tabSeq.toNat ∨
      (afterSeq.toNat < tabSeq.toNat ∧
        match Spec.optUsizeToNat firstPosOpt with
        | none => True
        | some pos => pos ≤ total.toNat ∧ total.toNat - pos ≤
            (match Spec.optUsizeToNat limitOpt with
             | none => Spec.maxPageLimit
             | some n => Spec.clampSpec 1 Spec.maxPageLimit n)))) :
    RunsV2 (entryProgForBody Captured.program 1)
      (post1 total tabSeq afterSeq firstPosOpt limitOpt cm)
      (st 1 21 0 (l1_bb21 total tabSeq afterSeq firstPosOpt limitOpt s37)
        cm (entryMemoryWithCaller cm)) := by
  cases inv_option_usize hLimChk with
  | inl hNone =>
    cases hNone
    refine step_dead ?_
    refine step_dead ?_
    refine step_live ?_
    refine step_nop ?_
    refine step_assign_rfl checkVal_discr0 ?_
    refine step_switch_opt_none ?_
    -- bb22
    refine step_assign_rfl rfl ?_
    refine step_goto ?_
    exact body1_bb25 hCM hTotalT rfl rfl hNotInc
  | inr hSome =>
    let ⟨nBits, hEq, hNT⟩ := hSome
    cases hEq
    have hNC := checkVal_uint hNT
    have hPsLt : Spec.clampSpec 1 Spec.maxPageLimit nBits.toNat < 2 ^ 64 := by
      unfold Spec.clampSpec Spec.maxPageLimit; split; omega; split <;> omega
    have hPsT := trunc_ofNat_u64 (w := .isize) rfl hPsLt
    refine step_dead ?_
    refine step_dead ?_
    refine step_live ?_
    refine step_nop ?_
    refine step_assign_rfl checkVal_discr1 ?_
    refine step_switch_opt_some ?_
    -- bb23
    refine step_live ?_
    refine step_assign_rfl hNC ?_
    refine step_live ?_
    refine step_assign_rfl hNC ?_
    refine step_call_clamp_page_limit hNT ?_
    -- bb24
    refine step_dead ?_
    refine step_dead ?_
    refine step_goto ?_
    exact body1_bb25 hCM hTotalT hPsT (toNat_ofNat_lt128 hPsLt) hNotInc

private abbrev l1_bb13 (total tabSeq afterSeq posBits : BitVec 128) (limitOpt : Option Val)
    (maxIncB : BitVec 128) : List LocalSlot :=
  [ .immediate none, im (usz total), im (u64 tabSeq), im (u64 afterSeq),
    im (.optionVal (some (usz posBits))), im (.optionVal limitOpt),
    .dead, .dead, .dead, .dead, .immediate none, .dead, .dead, .dead, .dead,
    im .unit, .immediate none, .dead, .dead,
    .immediate none, .immediate none, .dead, .dead, .dead, .dead,
    im (usz posBits), im (usz maxIncB), .immediate none,
    .dead, .dead, .dead, .dead, .dead, .dead, .dead, .dead, .dead, .immediate none,
    .dead, .immediate none, .dead, .dead, .dead, .dead, .dead, .dead,
    .dead, .immediate none, .dead, .dead,
    .dead, .dead, .dead, .dead, .dead, .dead, .immediate none,
    .dead, .dead, .dead, .dead, .dead ]

private theorem body1_bb13 {total tabSeq afterSeq posBits maxIncB : BitVec 128}
    {limitOpt : Option Val} {cm : CallerMemory}
    (hCM : validCallerMemory cm = true)
    (hTotalT : truncateBits .isize total = total)
    (hPosT : truncateBits .isize posBits = posBits)
    (hMaxIncT : truncateBits .isize maxIncB = maxIncB)
    (hLimChk : checkValV2 (.optionVal limitOpt) (.option (.int .isize false)) = true)
    (hAfterLt : afterSeq.toNat < tabSeq.toNat)
    (hMaxIncEq : maxIncB.toNat = match Spec.optUsizeToNat limitOpt with
      | none => Spec.maxPageLimit
      | some n => Spec.clampSpec 1 Spec.maxPageLimit n) :
    RunsV2 (entryProgForBody Captured.program 1)
      (post1 total tabSeq afterSeq (some (usz posBits)) limitOpt cm)
      (st 1 13 0 (l1_bb13 total tabSeq afterSeq posBits limitOpt maxIncB)
        cm (entryMemoryWithCaller cm)) := by
  have hTotalC := checkVal_uint hTotalT
  have hPosC := checkVal_uint hPosT
  have hMaxIncC := checkVal_uint hMaxIncT
  have hTotalLt : total.toNat < 2 ^ 64 := toNat_lt_of_trunc hTotalT
  have hPosLt : posBits.toNat < 2 ^ 64 := toNat_lt_of_trunc hPosT
  refine step_live ?_
  refine step_live ?_
  refine step_assign_rfl hPosC ?_
  refine step_live ?_
  refine step_assign_rfl hTotalC ?_
  refine step_assign_binop (evalBinOp_cmp_uint hPosT hTotalT).2.1 rfl ?_
  refine step_switch_bool (fun hPosGt => ?_) (fun hPosLe => ?_)
  · -- bb19: pos > total -> fallback to bb20 -> bb21
    have hPosGt' : ¬ posBits.toNat ≤ total.toNat := of_decide_eq_false hPosGt
    refine step_dead ?_
    refine step_dead ?_
    refine step_goto ?_
    -- bb20
    refine step_assign_rfl rfl ?_
    refine step_dead ?_
    refine step_dead ?_
    refine step_dead ?_
    refine step_dead ?_
    refine step_goto ?_
    exact body1_bb21 hCM hTotalT hLimChk (by
      intro h
      cases h with
      | inl hEq => omega
      | inr hAnd => exact hPosGt' hAnd.2.1)
  · -- bb14: pos <= total
    have hPosLe' : posBits.toNat ≤ total.toNat := of_decide_eq_true hPosLe
    have hDiffLt : total.toNat - posBits.toNat < 2 ^ 64 := by omega
    have hDiffT := trunc_ofNat_u64 (w := .isize) rfl hDiffLt
    have hDiffC := checkVal_uint hDiffT
    refine step_dead ?_
    refine step_dead ?_
    refine step_live ?_
    refine step_live ?_
    refine step_live ?_
    refine step_assign_rfl hTotalC ?_
    refine step_live ?_
    refine step_assign_rfl hPosC ?_
    refine step_assign_binop (evalBinOp_subWithOverflow_uint64 rfl hTotalT hPosT hPosLe')
      (checkVal_tuple2 hDiffC rfl) ?_
    refine step_assert_ok ?_
    -- bb15
    refine step_assign_rfl hDiffC ?_
    refine step_dead ?_
    refine step_dead ?_
    refine step_live ?_
    refine step_assign_rfl hMaxIncC ?_
    refine step_assign_binop (evalBinOp_cmp_uint hDiffT hMaxIncT).2.1 rfl ?_
    refine step_switch_bool (fun hTooMany => ?_) (fun hFits => ?_)
    · -- bb18: total - pos > max_inc -> bb20 -> bb21
      have hTooMany' : ¬ total.toNat - posBits.toNat ≤ maxIncB.toNat := by
        have := of_decide_eq_false hTooMany
        rw [toNat_ofNat_lt128 hDiffLt] at this
        exact this
      refine step_dead ?_
      refine step_dead ?_
      refine step_goto ?_
      -- bb20
      refine step_assign_rfl rfl ?_
      refine step_dead ?_
      refine step_dead ?_
      refine step_dead ?_
      refine step_dead ?_
      refine step_goto ?_
      exact body1_bb21 hCM hTotalT hLimChk (by
        intro h
        cases h with
        | inl hEq => omega
        | inr hAnd =>
          have hSub : total.toNat - posBits.toNat ≤ maxIncB.toNat := by
            rw [hMaxIncEq]; exact hAnd.2.2
          exact hTooMany' hSub)
    · -- bb16: incremental return!
      have hFits' : total.toNat - posBits.toNat ≤ maxIncB.toNat := by
        have := of_decide_eq_true hFits
        rw [toNat_ofNat_lt128 hDiffLt] at this
        exact this
      refine step_dead ?_
      refine step_dead ?_
      refine step_live ?_
      refine step_assign_rfl hPosC ?_
      refine step_live ?_
      refine step_assign_rfl hTotalC ?_
      refine step_live ?_
      refine step_live ?_
      refine step_assign_rfl hPosC ?_
      refine step_assign_binop (evalBinOp_cmp_uint hPosT rfl).2.2.1 rfl ?_
      refine step_dead ?_
      refine step_live ?_
      refine step_live ?_
      refine step_assign_rfl hPosC ?_
      refine step_checkedSub_one_isize hPosT ?_
      -- bb17
      refine step_dead ?_
      refine step_assign_struct ?_ ?_
      · exact checkVal_struct5 hPosC hTotalC rfl rfl (checkVal_checkedSubOneVal hPosLt)
      refine step_dead ?_
      refine step_dead ?_
      refine step_dead ?_
      refine step_dead ?_
      refine step_dead ?_
      refine step_dead ?_
      refine step_dead ?_
      refine step_dead ?_
      refine step_goto ?_
      -- bb30
      refine step_dead ?_
      refine step_dead ?_
      refine step_goto ?_
      -- bb31
      unfold checkedSubOneVal
      by_cases hP0 : posBits.toNat = 0
      · rw [ite_eq_left hP0]
        refine step_ret_entry hCM ?_
        refine ⟨_, rfl, rfl, ?_⟩
        dsimp only [argValues]
        have hZ : (truncateBits .isize (BitVec.ofNat 128 0)).toNat = 0 := rfl
        rw [hZ]
        refine ⟨hPosLe', rfl, ?_, ?_, ?_, Or.inr hP0⟩
        · constructor
          · intro h; have := of_decide_eq_true h; omega
          · intro h
            cases h with
            | inl h1 => cases h1.1
            | inr h2 =>
              have hPosGt : posBits.toNat > 0 := h2.2.2.2.2
              omega
        · rw [ite_eq_left rfl, ← hMaxIncEq]; exact hFits'
        · exact ⟨fun _ => Or.inr ⟨hAfterLt, hPosLe', hMaxIncEq ▸ hFits'⟩, fun _ => rfl⟩
      · rw [ite_eq_right hP0]
        have hSubLt : posBits.toNat - 1 < 2 ^ 64 := by omega
        refine step_ret_entry hCM ?_
        refine ⟨_, rfl, rfl, ?_⟩
        dsimp only [argValues]
        have hZ : (truncateBits .isize (BitVec.ofNat 128 0)).toNat = 0 := rfl
        rw [hZ]
        refine ⟨hPosLe', rfl, ?_, ?_, ?_, rfl, ?_, ?_⟩
        · constructor
          · intro _; right
            have hPosGt : posBits.toNat > 0 := by omega
            exact ⟨rfl, hAfterLt, hPosLe', hMaxIncEq ▸ hFits', hPosGt⟩
          · intro _; exact decide_eq_true (by omega)
        · rw [ite_eq_left rfl, ← hMaxIncEq]; exact hFits'
        · exact ⟨fun _ => Or.inr ⟨hAfterLt, hPosLe', hMaxIncEq ▸ hFits'⟩, fun _ => rfl⟩
        · rw [toNat_ofNat_lt128 hSubLt]; omega
        · rw [toNat_ofNat_lt128 hSubLt]; omega

private theorem plan_after_seq_page_ok (q : Query) (hValid : ValidEntryArgsV2 Captured.body_1 q) :
    WellFormedV2 (entryProgForBody Captured.program 1) q ∧
    ¬ DivergesV2 (entryProgForBody Captured.program 1) q ∧
    match q.args with
    | [.scalar totalSv, .scalar tabSeqSv, .scalar afterSeqSv,
       .optionVal firstPosOpt, .optionVal limitOpt] =>
      let total := totalSv.bits.toNat
      let tabSeq := tabSeqSv.bits.toNat
      let afterSeq := afterSeqSv.bits.toNat
      let maxInc := match Spec.optUsizeToNat limitOpt with
        | none => Spec.maxPageLimit
        | some n => Spec.clampSpec 1 Spec.maxPageLimit n
      let pageSize := match Spec.optUsizeToNat limitOpt with
        | none => Spec.defaultPageLimit
        | some n => Spec.clampSpec 1 Spec.maxPageLimit n
      ∃ out : Out,
        BehaviorV2 (entryProgForBody Captured.program 1) q (.returned out) ∧
        out.callerMem = q.callerMem ∧
        match out.ret with
        | .tuple [.scalar startSv, .scalar endSv, .bool hasMore,
                  .bool incremental, .optionVal prevOpt] =>
          let startIdx := startSv.bits.toNat
          let endIdx := endSv.bits.toNat
          startIdx ≤ endIdx ∧
          endIdx = total ∧
          (hasMore = true ↔ (incremental = false ∧ startIdx > 0) ∨
            (incremental = true ∧
              afterSeq < tabSeq ∧
              match Spec.optUsizeToNat firstPosOpt with
              | none => False
              | some pos => pos ≤ total ∧ total - pos ≤ maxInc ∧ pos > 0)) ∧
          endIdx - startIdx ≤ (if incremental then maxInc else pageSize) ∧
          (incremental = true ↔
            (afterSeq = tabSeq ∨
              (afterSeq < tabSeq ∧
                match Spec.optUsizeToNat firstPosOpt with
                | none => True
                | some pos => pos ≤ total ∧ total - pos ≤ maxInc))) ∧
          (match prevOpt with
            | none => incremental = false ∨ startIdx = 0
            | some (.scalar pSv) =>
              incremental = true ∧ pSv.bits.toNat < total ∧ pSv.bits.toNat + 1 = startIdx
            | some _ => False)
        | _ => False
    | _ => False := by
  cases q with | mk args cm =>
  have hInit := initStateV2_entry (p := entryProgForBody Captured.program 1)
    (body := Captured.body_1) (hValid := hValid)
  let ⟨v0, v1, v2, v3, v4, hArgs, h0, h1, h2, h3, h4⟩ := checkArgs5 hValid.2.1
  let ⟨total, hv0, hTotalT⟩ := inv_scalar h0
  let ⟨tabSeq, hv1, hTabT⟩ := inv_scalar h1
  let ⟨afterSeq, hv2, hAfterT⟩ := inv_scalar h2
  subst hv0; subst hv1; subst hv2; subst hArgs
  have hCM := hValid.1
  have hTotalC := checkVal_uint hTotalT
  have hTabC := checkVal_uint hTabT
  have hAfterC := checkVal_uint hAfterT
  have hTotalLt : total.toNat < 2 ^ 64 := toNat_lt_of_trunc hTotalT
  have hFirstOpt : ∃ o, v3 = .optionVal o := by
    cases inv_option_usize h3 with
    | inl h => exact ⟨none, h⟩
    | inr h => let ⟨b, hb, _⟩ := h; exact ⟨some (usz b), hb⟩
  have hLimOpt : ∃ o, v4 = .optionVal o := by
    cases inv_option_usize h4 with
    | inl h => exact ⟨none, h⟩
    | inr h => let ⟨b, hb, _⟩ := h; exact ⟨some (usz b), hb⟩
  let ⟨firstPosOpt, hv3⟩ := hFirstOpt
  let ⟨limitOpt, hv4⟩ := hLimOpt
  subst hv3; subst hv4
  have hRuns : RunsV2 (entryProgForBody Captured.program 1)
      (post1 total tabSeq afterSeq firstPosOpt limitOpt cm)
      (st 1 0 0 (initLocalsLoop Captured.body_1
        [usz total, u64 tabSeq, u64 afterSeq, .optionVal firstPosOpt, .optionVal limitOpt]
        0 Captured.body_1.locals) cm (entryMemoryWithCaller cm)) := by
    refine step_live ?_
    refine step_live ?_
    refine step_live ?_
    refine step_assign_rfl hAfterC ?_
    refine step_live ?_
    refine step_assign_rfl hTabC ?_
    refine step_assign_binop (evalBinOp_cmp_uint hAfterT hTabT).2.2.2.2 rfl ?_
    refine step_switch_bool (fun hNe => ?_) (fun hEq => ?_)
    · -- bb3: after_seq != tab_seq
      have hNe' : afterSeq.toNat ≠ tabSeq.toNat := of_decide_eq_false hNe
      refine step_dead ?_
      refine step_dead ?_
      refine step_assign_rfl rfl ?_
      refine step_dead ?_
      refine step_dead ?_
      refine step_live ?_
      refine step_live ?_
      refine step_live ?_
      refine step_assign_rfl hAfterC ?_
      refine step_live ?_
      refine step_assign_rfl hTabC ?_
      refine step_assign_binop (evalBinOp_cmp_uint hAfterT hTabT).1 rfl ?_
      refine step_switch_bool (fun hNotLt => ?_) (fun hLt => ?_)
      · -- bb5: after_seq > tab_seq -> fallback bb21
        have hNotLt' : ¬ afterSeq.toNat < tabSeq.toNat := of_decide_eq_false hNotLt
        refine step_dead ?_
        refine step_dead ?_
        refine step_assign_rfl rfl ?_
        refine step_goto ?_
        exact body1_bb21 (s37 := .immediate none) hCM hTotalT h4 (by
          intro h
          cases h with
          | inl hE => exact hNe' hE
          | inr hA => exact hNotLt' hA.1)
      · -- bb4: after_seq < tab_seq
        have hLt' : afterSeq.toNat < tabSeq.toNat := of_decide_eq_true hLt
        cases inv_option_usize h3 with
        | inl hFpNone =>
          cases hFpNone
          refine step_dead ?_
          refine step_dead ?_
          refine step_nop ?_
          refine step_assign_rfl checkVal_discr0 ?_
          refine step_switch_opt_none ?_
          -- bb8: first_pos = None -> incremental empty delta
          refine step_live ?_
          refine step_assign_rfl hTotalC ?_
          refine step_live ?_
          refine step_assign_rfl hTotalC ?_
          refine step_live ?_
          refine step_live ?_
          refine step_assign_rfl hTotalC ?_
          refine step_checkedSub_one_isize hTotalT ?_
          -- bb9
          refine step_dead ?_
          refine step_assign_struct ?_ ?_
          · exact checkVal_struct5 hTotalC hTotalC rfl rfl (checkVal_checkedSubOneVal hTotalLt)
          refine step_dead ?_
          refine step_dead ?_
          refine step_dead ?_
          refine step_goto ?_
          -- bb30
          refine step_dead ?_
          refine step_dead ?_
          refine step_goto ?_
          -- bb31
          unfold checkedSubOneVal
          by_cases hT0 : total.toNat = 0
          · rw [ite_eq_left hT0]
            refine step_ret_entry hCM ?_
            refine ⟨_, rfl, rfl, ?_⟩
            dsimp only [argValues]
            refine ⟨Nat.le_refl _, rfl, ?_, by omega,
              ⟨fun _ => Or.inr ⟨hLt', trivial⟩, fun _ => rfl⟩, Or.inr hT0⟩
            constructor
            · intro h; cases h
            · intro h; cases h with | inl h1 => cases h1.1 | inr h2 => exact False.elim h2.2.2
          · rw [ite_eq_right hT0]
            have hSubLt : total.toNat - 1 < 2 ^ 64 := by omega
            refine step_ret_entry hCM ?_
            refine ⟨_, rfl, rfl, ?_⟩
            dsimp only [argValues]
            refine ⟨Nat.le_refl _, rfl, ?_, by omega,
              ⟨fun _ => Or.inr ⟨hLt', trivial⟩, fun _ => rfl⟩,
              rfl, by rw [toNat_ofNat_lt128 hSubLt]; omega,
              by rw [toNat_ofNat_lt128 hSubLt]; omega⟩
            constructor
            · intro h; cases h
            · intro h; cases h with | inl h1 => cases h1.1 | inr h2 => exact False.elim h2.2.2
        | inr hFpSome =>
          let ⟨posBits, hFpVal, hPosT⟩ := hFpSome
          cases hFpVal
          have hPosC := checkVal_uint hPosT
          refine step_dead ?_
          refine step_dead ?_
          refine step_nop ?_
          refine step_assign_rfl checkVal_discr1 ?_
          refine step_switch_opt_some ?_
          -- bb7: first_pos = Some(pos), match limit
          cases inv_option_usize h4 with
          | inl hLimNone =>
            cases hLimNone
            refine step_live ?_
            refine step_assign_rfl hPosC ?_
            refine step_live ?_
            refine step_nop ?_
            refine step_assign_rfl checkVal_discr0 ?_
            refine step_switch_opt_none ?_
            -- bb10: limit = None -> max_inc = 200
            refine step_assign_rfl rfl ?_
            refine step_goto ?_
            exact body1_bb13 hCM hTotalT hPosT rfl rfl hLt' rfl
          | inr hLimSome =>
            let ⟨nBits, hLimVal, hNT⟩ := hLimSome
            cases hLimVal
            have hNC := checkVal_uint hNT
            have hMaxLt : Spec.clampSpec 1 Spec.maxPageLimit nBits.toNat < 2 ^ 64 := by
              unfold Spec.clampSpec Spec.maxPageLimit; split; omega; split <;> omega
            have hMaxT := trunc_ofNat_u64 (w := .isize) rfl hMaxLt
            refine step_live ?_
            refine step_assign_rfl hPosC ?_
            refine step_live ?_
            refine step_nop ?_
            refine step_assign_rfl checkVal_discr1 ?_
            refine step_switch_opt_some ?_
            -- bb11: limit = Some(n) -> call clamp_page_limit
            refine step_live ?_
            refine step_assign_rfl hNC ?_
            refine step_live ?_
            refine step_assign_rfl hNC ?_
            refine step_call_clamp_page_limit hNT ?_
            -- bb12
            refine step_dead ?_
            refine step_dead ?_
            refine step_goto ?_
            exact body1_bb13 hCM hTotalT hPosT hMaxT (checkVal_opt_some_uint hNT) hLt' (toNat_ofNat_lt128 hMaxLt)
    · -- bb1: after_seq == tab_seq
      have hEq' : afterSeq.toNat = tabSeq.toNat := of_decide_eq_true hEq
      refine step_dead ?_
      refine step_dead ?_
      refine step_live ?_
      refine step_assign_rfl hTotalC ?_
      refine step_live ?_
      refine step_assign_rfl hTotalC ?_
      refine step_live ?_
      refine step_live ?_
      refine step_assign_rfl hTotalC ?_
      refine step_checkedSub_one_isize hTotalT ?_
      -- bb2
      refine step_dead ?_
      refine step_assign_struct ?_ ?_
      · exact checkVal_struct5 hTotalC hTotalC rfl rfl (checkVal_checkedSubOneVal hTotalLt)
      refine step_dead ?_
      refine step_dead ?_
      refine step_dead ?_
      refine step_dead ?_
      refine step_dead ?_
      refine step_goto ?_
      -- bb31
      unfold checkedSubOneVal
      by_cases hT0 : total.toNat = 0
      · rw [ite_eq_left hT0]
        refine step_ret_entry hCM ?_
        refine ⟨_, rfl, rfl, ?_⟩
        dsimp only [argValues]
        refine ⟨Nat.le_refl _, rfl, ?_, by omega,
          ⟨fun _ => Or.inl hEq', fun _ => rfl⟩, Or.inr hT0⟩
        constructor
        · intro h; cases h
        · intro h; cases h with | inl h1 => cases h1.1 | inr h2 => omega
      · rw [ite_eq_right hT0]
        have hSubLt : total.toNat - 1 < 2 ^ 64 := by omega
        refine step_ret_entry hCM ?_
        refine ⟨_, rfl, rfl, ?_⟩
        dsimp only [argValues]
        refine ⟨Nat.le_refl _, rfl, ?_, by omega,
          ⟨fun _ => Or.inl hEq', fun _ => rfl⟩,
          rfl, by rw [toNat_ofNat_lt128 hSubLt]; omega,
          by rw [toNat_ofNat_lt128 hSubLt]; omega⟩
        constructor
        · intro h; cases h
        · intro h; cases h with | inl h1 => cases h1.1 | inr h2 => omega
  let ⟨hWf, hNDiv, _, hBeh, out, hOutEq, hMem, hRet⟩ := wf_ndiv_beh_of_runsV2 hInit hRuns
  cases hOutEq
  exact ⟨hWf, hNDiv, out, hBeh, hMem, hRet⟩

/-! ## Program-wide static admission and top-level `UnitTheoremV2` -/

private theorem body1_locals_wf :
    Captured.body_1.locals.all (recTyWfV2 none) = true :=
  list_all_append_true
    (list_all_append_true (by rfl) (by rfl))
    (list_all_append_true (by rfl) (by rfl))

private theorem body1_locals_noRec :
    (recAdtKeysListV2 Captured.body_1.locals).1 = [] :=
  recAdtKeysListV2_append_fst
    (recAdtKeysListV2_append_fst (by rfl) (by rfl))
    (recAdtKeysListV2_append_fst (by rfl) (by rfl))

private theorem program_recTys_admitted :
    programRecTysAdmittedV2 Captured.program = true := by
  apply programRecTysAdmittedV2_of
  · change (Captured.body_0.locals ++
      (Captured.body_1.locals ++
      (Captured.body_2.locals ++
      (Captured.body_3.locals ++
      (Captured.body_4.locals ++ []))))).all (recTyWfV2 none) = true
    exact list_all_append_true (by rfl)
      (list_all_append_true body1_locals_wf
        (list_all_append_true (by rfl)
          (list_all_append_true (by rfl)
            (list_all_append_true (by rfl) rfl))))
  · change (recAdtKeysListV2 (Captured.body_0.locals ++
      (Captured.body_1.locals ++
      (Captured.body_2.locals ++
      (Captured.body_3.locals ++
      (Captured.body_4.locals ++ [])))))).1 = []
    exact recAdtKeysListV2_append_fst (by rfl)
      (recAdtKeysListV2_append_fst body1_locals_noRec
        (recAdtKeysListV2_append_fst (by rfl)
          (recAdtKeysListV2_append_fst (by rfl)
            (recAdtKeysListV2_append_fst (by rfl) rfl))))

theorem verify : Expected.claim := by
  refine ⟨rfl, rfl, rfl, rfl, rfl, rfl, ?_, ?_⟩
  · intro defId body hGet
    match defId with
    | 0 =>
      cases hGet
      exact ⟨rfl, bodyStaticAdmittedV2_of program_recTys_admitted,
        fun q hV _ => (clamp_page_limit_ok q hV).1⟩
    | 1 =>
      cases hGet
      exact ⟨rfl, bodyStaticAdmittedV2_of program_recTys_admitted,
        fun q hV _ => (plan_after_seq_page_ok q hV).1⟩
    | 2 =>
      cases hGet
      exact ⟨rfl, bodyStaticAdmittedV2_of program_recTys_admitted,
        fun q hV _ => (plan_before_page_ok q hV).1⟩
    | 3 =>
      cases hGet
      exact ⟨rfl, bodyStaticAdmittedV2_of program_recTys_admitted,
        fun q hV _ => (plan_latest_page_ok q hV).1⟩
    | 4 =>
      cases hGet
      exact ⟨rfl, bodyStaticAdmittedV2_of program_recTys_admitted,
        fun q hV _ => (should_compact_log_ok q hV).1⟩
    | n + 5 => cases hGet
  · refine ⟨rfl, ?_, ?_, ?_, ?_, ?_⟩
    · exact ⟨rfl, fun q hV => (clamp_page_limit_ok q hV).2⟩
    · exact ⟨rfl, fun q hV => (plan_after_seq_page_ok q hV).2⟩
    · exact ⟨rfl, fun q hV => (plan_before_page_ok q hV).2⟩
    · exact ⟨rfl, fun q hV => (plan_latest_page_ok q hV).2⟩
    · exact ⟨rfl, fun q hV => (should_compact_log_ok q hV).2⟩

end Proof
