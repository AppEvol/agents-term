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

private theorem checkVal_struct2 {v0 v1 : Val} {t0 t1 : MirTy}
    (h0 : checkValV2 v0 t0 = true) (h1 : checkValV2 v1 t1 = true) :
    checkValV2List [v0, v1] [t0, t1] = true :=
  checkVal_list_cons h0 (checkVal_list_cons h1 rfl)

private theorem checkVal_struct3 {v0 v1 v2 : Val} {t0 t1 t2 : MirTy}
    (h0 : checkValV2 v0 t0 = true) (h1 : checkValV2 v1 t1 = true)
    (h2 : checkValV2 v2 t2 = true) :
    checkValV2List [v0, v1, v2] [t0, t1, t2] = true :=
  checkVal_list_cons h0 (checkVal_list_cons h1 (checkVal_list_cons h2 rfl))

private theorem checkVal_struct6 {v0 v1 v2 v3 v4 v5 : Val}
    {t0 t1 t2 t3 t4 t5 : MirTy}
    (h0 : checkValV2 v0 t0 = true) (h1 : checkValV2 v1 t1 = true)
    (h2 : checkValV2 v2 t2 = true) (h3 : checkValV2 v3 t3 = true)
    (h4 : checkValV2 v4 t4 = true) (h5 : checkValV2 v5 t5 = true) :
    checkValV2List [v0, v1, v2, v3, v4, v5] [t0, t1, t2, t3, t4, t5] = true :=
  checkVal_list_cons h0 (checkVal_list_cons h1 (checkVal_list_cons h2
    (checkVal_list_cons h3 (checkVal_list_cons h4 (checkVal_list_cons h5 rfl)))))

private theorem satAdd_eq_natMin (a b : Nat) :
    (if a + b ≤ u64MaxNat then a + b else u64MaxNat) = Spec.natMin Spec.u64Max (a + b) := by
  unfold u64MaxNat Spec.u64Max Spec.natMin
  split <;> split <;> omega

/-! ## Body 0: `clamp_cols` -/

private theorem clamp_cols_ok (q : Query) (hValid : ValidEntryArgsV2 Captured.body_0 q) :
    WellFormedV2 (entryProgForBody Captured.program 0) q ∧
    ¬ DivergesV2 (entryProgForBody Captured.program 0) q ∧
    match q.args with
    | [.scalar cols] =>
      let r := Spec.clampSpec 10 512 cols.bits.toNat
      10 ≤ r ∧ r ≤ 512 ∧
      ∃ out : Out,
        BehaviorV2 (entryProgForBody Captured.program 0) q (.returned out) ∧
        out.ret = .scalar ⟨.i16, false, BitVec.ofNat 128 r⟩ ∧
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
  have hBitsLt : bits.toNat < 65536 := toNat_lt_of_trunc hT
  let post : TerminalOut → Prop := fun o =>
    o = .returned ⟨u16 (BitVec.ofNat 128 (Spec.clampSpec 10 512 bits.toNat)), cm⟩
  have hRuns : RunsV2 (entryProgForBody Captured.program 0) post
      (st 0 0 0 (initLocalsLoop Captured.body_0 [u16 bits] 0 Captured.body_0.locals)
        cm (entryMemoryWithCaller cm)) := by
    refine step_live ?_
    refine step_live ?_
    refine step_assign_rfl hC ?_
    refine step_assign_binop (evalBinOp_cmp_uint hT rfl).1 rfl ?_
    refine step_switch_bool (fun hNotLt => ?_) (fun hLt => ?_)
    · refine step_dead ?_
      refine step_live ?_
      refine step_live ?_
      refine step_assign_rfl hC ?_
      refine step_assign_binop (evalBinOp_cmp_uint hT rfl).2.2.1 rfl ?_
      refine step_switch_bool (fun hNotGt => ?_) (fun hGt => ?_)
      · refine step_dead ?_
        refine step_assign_rfl hC ?_
        refine step_goto ?_
        refine step_dead ?_
        refine step_goto ?_
        refine step_dead ?_
        refine step_ret_entry hCM ?_
        have h1 : ¬ bits.toNat < 10 := of_decide_eq_false hNotLt
        have h2 : ¬ bits.toNat > 512 := of_decide_eq_false hNotGt
        have hEq : BitVec.ofNat 128 (Spec.clampSpec 10 512 bits.toNat) = bits := by
          unfold Spec.clampSpec
          rw [ite_eq_right h1, ite_eq_right h2]
          apply bitVec_eq_of_toNat_eq
          exact Nat.mod_eq_of_lt (Nat.lt_trans hBitsLt (by decide))
        show TerminalOut.returned ⟨u16 bits, cm⟩ = _
        rw [hEq]
      · refine step_dead ?_
        refine step_assign_rfl rfl ?_
        refine step_goto ?_
        refine step_dead ?_
        refine step_goto ?_
        refine step_dead ?_
        refine step_ret_entry hCM ?_
        have h1 : ¬ bits.toNat < 10 := of_decide_eq_false hNotLt
        have h2 : bits.toNat > 512 := of_decide_eq_true hGt
        show TerminalOut.returned ⟨u16 (BitVec.ofNat 128 512), cm⟩ = _
        unfold Spec.clampSpec
        rw [ite_eq_right h1, ite_eq_left h2]
    · refine step_dead ?_
      refine step_assign_rfl rfl ?_
      refine step_goto ?_
      refine step_dead ?_
      refine step_ret_entry hCM ?_
      have h1 : bits.toNat < 10 := of_decide_eq_true hLt
      show TerminalOut.returned ⟨u16 (BitVec.ofNat 128 10), cm⟩ = _
      unfold Spec.clampSpec
      rw [ite_eq_left h1]
  let ⟨_, hExec⟩ := execProgV2_of_runsV2 hInit hRuns
  let ⟨hWf, hBeh, hNDiv, _⟩ := spec_and_behaviorV2_of_exec_eq hExec
  refine ⟨hWf, hNDiv, ?_, ?_, _, hBeh, rfl, rfl⟩
  · unfold Spec.clampSpec; split; omega; split <;> omega
  · unfold Spec.clampSpec; split; omega; split <;> omega

/-! ## Body 1: `clamp_rows` -/

private theorem clamp_rows_ok (q : Query) (hValid : ValidEntryArgsV2 Captured.body_1 q) :
    WellFormedV2 (entryProgForBody Captured.program 1) q ∧
    ¬ DivergesV2 (entryProgForBody Captured.program 1) q ∧
    match q.args with
    | [.scalar rows] =>
      let r := Spec.clampSpec 4 256 rows.bits.toNat
      4 ≤ r ∧ r ≤ 256 ∧
      ∃ out : Out,
        BehaviorV2 (entryProgForBody Captured.program 1) q (.returned out) ∧
        out.ret = .scalar ⟨.i16, false, BitVec.ofNat 128 r⟩ ∧
        out.callerMem = q.callerMem
    | _ => False := by
  cases q with | mk args cm =>
  have hInit := initStateV2_entry (p := entryProgForBody Captured.program 1)
    (body := Captured.body_1) (hValid := hValid)
  let ⟨v0, hArgs, hChk0⟩ := checkArgs1 hValid.2.1
  let ⟨bits, hv0, hT⟩ := inv_scalar hChk0
  subst hv0; subst hArgs
  have hCM := hValid.1
  have hC := checkVal_uint hT
  have hBitsLt : bits.toNat < 65536 := toNat_lt_of_trunc hT
  let post : TerminalOut → Prop := fun o =>
    o = .returned ⟨u16 (BitVec.ofNat 128 (Spec.clampSpec 4 256 bits.toNat)), cm⟩
  have hRuns : RunsV2 (entryProgForBody Captured.program 1) post
      (st 1 0 0 (initLocalsLoop Captured.body_1 [u16 bits] 0 Captured.body_1.locals)
        cm (entryMemoryWithCaller cm)) := by
    refine step_live ?_
    refine step_live ?_
    refine step_assign_rfl hC ?_
    refine step_assign_binop (evalBinOp_cmp_uint hT rfl).1 rfl ?_
    refine step_switch_bool (fun hNotLt => ?_) (fun hLt => ?_)
    · refine step_dead ?_
      refine step_live ?_
      refine step_live ?_
      refine step_assign_rfl hC ?_
      refine step_assign_binop (evalBinOp_cmp_uint hT rfl).2.2.1 rfl ?_
      refine step_switch_bool (fun hNotGt => ?_) (fun hGt => ?_)
      · refine step_dead ?_
        refine step_assign_rfl hC ?_
        refine step_goto ?_
        refine step_dead ?_
        refine step_goto ?_
        refine step_dead ?_
        refine step_ret_entry hCM ?_
        have h1 : ¬ bits.toNat < 4 := of_decide_eq_false hNotLt
        have h2 : ¬ bits.toNat > 256 := of_decide_eq_false hNotGt
        have hEq : BitVec.ofNat 128 (Spec.clampSpec 4 256 bits.toNat) = bits := by
          unfold Spec.clampSpec
          rw [ite_eq_right h1, ite_eq_right h2]
          apply bitVec_eq_of_toNat_eq
          exact Nat.mod_eq_of_lt (Nat.lt_trans hBitsLt (by decide))
        show TerminalOut.returned ⟨u16 bits, cm⟩ = _
        rw [hEq]
      · refine step_dead ?_
        refine step_assign_rfl rfl ?_
        refine step_goto ?_
        refine step_dead ?_
        refine step_goto ?_
        refine step_dead ?_
        refine step_ret_entry hCM ?_
        have h1 : ¬ bits.toNat < 4 := of_decide_eq_false hNotLt
        have h2 : bits.toNat > 256 := of_decide_eq_true hGt
        show TerminalOut.returned ⟨u16 (BitVec.ofNat 128 256), cm⟩ = _
        unfold Spec.clampSpec
        rw [ite_eq_right h1, ite_eq_left h2]
    · refine step_dead ?_
      refine step_assign_rfl rfl ?_
      refine step_goto ?_
      refine step_dead ?_
      refine step_ret_entry hCM ?_
      have h1 : bits.toNat < 4 := of_decide_eq_true hLt
      show TerminalOut.returned ⟨u16 (BitVec.ofNat 128 4), cm⟩ = _
      unfold Spec.clampSpec
      rw [ite_eq_left h1]
  let ⟨_, hExec⟩ := execProgV2_of_runsV2 hInit hRuns
  let ⟨hWf, hBeh, hNDiv, _⟩ := spec_and_behaviorV2_of_exec_eq hExec
  refine ⟨hWf, hNDiv, ?_, ?_, _, hBeh, rfl, rfl⟩
  · unfold Spec.clampSpec; split; omega; split <;> omega
  · unfold Spec.clampSpec; split; omega; split <;> omega

/-! ## Body 4: `next_replay_chunk` -/

private def post4 (cur buf chunk seq : BitVec 128) (cm : CallerMemory) : TerminalOut → Prop :=
  fun o =>
    ∃ out : Out,
      o = .returned out ∧
      out.callerMem = cm ∧
      match out.ret with
      | .tuple [.scalar endSv, .scalar nextSeqSv] =>
        let step := if chunk.toNat = 0 then 1 else chunk.toNat
        let endIdx := endSv.bits.toNat
        let nextSeq := nextSeqSv.bits.toNat
        endIdx ≤ buf.toNat ∧
        (cur.toNat < buf.toNat →
          cur.toNat < endIdx ∧
          endIdx - cur.toNat ≤ step ∧
          endIdx = Spec.natMin buf.toNat (cur.toNat + step) ∧
          nextSeq = Spec.natMin Spec.u64Max (seq.toNat + (endIdx - cur.toNat))) ∧
        (buf.toNat ≤ cur.toNat →
          endIdx = buf.toNat ∧ nextSeq = seq.toNat)
      | _ => False

private abbrev l4_bb11 (cur buf chunk seq step rawEnd endB emitB : BitVec 128)
    (s21 : LocalSlot) : List LocalSlot :=
  [ .immediate none, im (usz cur), im (usz buf), im (usz chunk), im (u64 seq),
    im (usz step), .dead, .dead, im (usz rawEnd), .dead, .dead,
    im (usz endB), .dead, .dead, .dead, im (usz emitB), .immediate none,
    .dead, .dead, .dead, .dead, s21, .dead, .dead, .dead, .dead, .dead, .dead ]

private theorem body4_bb11 {cur buf chunk seq step rawEnd endB emitB : BitVec 128}
    {s21 : LocalSlot} {cm : CallerMemory}
    (hCM : validCallerMemory cm = true)
    (hSeqT : truncateBits .i64 seq = seq)
    (hEndT : truncateBits .isize endB = endB)
    (hEmitT : truncateBits .isize emitB = emitB)
    (hSpec :
      let stepN := if chunk.toNat = 0 then 1 else chunk.toNat
      let nextN := Spec.natMin Spec.u64Max (seq.toNat + emitB.toNat)
      endB.toNat ≤ buf.toNat ∧
      (cur.toNat < buf.toNat →
        cur.toNat < endB.toNat ∧
        endB.toNat - cur.toNat ≤ stepN ∧
        endB.toNat = Spec.natMin buf.toNat (cur.toNat + stepN) ∧
        nextN = Spec.natMin Spec.u64Max (seq.toNat + (endB.toNat - cur.toNat))) ∧
      (buf.toNat ≤ cur.toNat →
        endB.toNat = buf.toNat ∧ nextN = seq.toNat)) :
    RunsV2 (entryProgForBody Captured.program 4) (post4 cur buf chunk seq cm)
      (st 4 11 0 (l4_bb11 cur buf chunk seq step rawEnd endB emitB s21)
        cm (entryMemoryWithCaller cm)) := by
  have hSeqC := checkVal_uint hSeqT
  have hEndC := checkVal_uint hEndT
  have hEmitC := checkVal_uint hEmitT
  have hEmitLt : emitB.toNat < 2 ^ 64 := toNat_lt_of_trunc hEmitT
  have hEmit64T : truncateBits .i64 emitB = emitB := by
    apply bitVec_eq_of_toNat_eq
    rw [toNat_truncateBits, intWidthModulus_eq_pow]
    exact Nat.mod_eq_of_lt hEmitLt
  have hEmit64C := checkVal_uint hEmit64T
  refine step_dead ?_
  refine step_live ?_
  refine step_live ?_
  refine step_assign_rfl hSeqC ?_
  refine step_live ?_
  refine step_live ?_
  refine step_assign_rfl hEmitC ?_
  refine step_assign_cast (evalIntToIntCast_u64_pair rfl rfl hEmitT) hEmit64C ?_
  refine step_dead ?_
  refine step_satAdd_u64 rfl hSeqT hEmit64T ?_
  have hNextLt : (if seq.toNat + emitB.toNat ≤ u64MaxNat
      then seq.toNat + emitB.toNat else u64MaxNat) < 2 ^ 64 := by
    unfold u64MaxNat; split <;> omega
  have hNextC := checkVal_ofNat_u64 (w := .i64) rfl hNextLt
  refine step_dead ?_
  refine step_dead ?_
  refine step_live ?_
  refine step_assign_rfl hEndC ?_
  refine step_live ?_
  refine step_assign_rfl hNextC ?_
  refine step_assign_struct ?_ ?_
  · exact checkVal_struct2 hEndC hNextC
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_ret_entry hCM ?_
  refine ⟨_, rfl, rfl, ?_⟩
  dsimp only [argValues]
  rw [toNat_ofNat_lt128 hNextLt, satAdd_eq_natMin]
  exact hSpec

private abbrev l4_bb7 (cur buf chunk seq step rawEnd endB : BitVec 128) : List LocalSlot :=
  [ .immediate none, im (usz cur), im (usz buf), im (usz chunk), im (u64 seq),
    im (usz step), .dead, .dead, im (usz rawEnd), .dead, .dead,
    im (usz endB), .immediate none, .dead, .dead ] ++
  List.replicate 6 .dead ++ [.immediate none] ++ List.replicate 6 .dead

private theorem body4_bb7 {cur buf chunk seq step rawEnd endB : BitVec 128}
    {cm : CallerMemory}
    (hCM : validCallerMemory cm = true)
    (hCurT : truncateBits .isize cur = cur)
    (hSeqT : truncateBits .i64 seq = seq)
    (hEndT : truncateBits .isize endB = endB)
    (hEndEq : endB.toNat =
      Spec.natMin buf.toNat (cur.toNat + (if chunk.toNat = 0 then 1 else chunk.toNat))) :
    RunsV2 (entryProgForBody Captured.program 4) (post4 cur buf chunk seq cm)
      (st 4 7 0 (l4_bb7 cur buf chunk seq step rawEnd endB)
        cm (entryMemoryWithCaller cm)) := by
  have hCurC := checkVal_uint hCurT
  have hEndC := checkVal_uint hEndT
  have hSeqLt : seq.toNat < 2 ^ 64 := toNat_lt_of_trunc hSeqT
  have hEndLt : endB.toNat < 2 ^ 64 := toNat_lt_of_trunc hEndT
  refine step_dead ?_
  refine step_live ?_
  refine step_live ?_
  refine step_live ?_
  refine step_assign_rfl hEndC ?_
  refine step_live ?_
  refine step_assign_rfl hCurC ?_
  refine step_assign_binop (evalBinOp_cmp_uint hEndT hCurT).2.2.2.1 rfl ?_
  refine step_switch_bool (fun hNotGe => ?_) (fun hGe => ?_)
  · have hLt : endB.toNat < cur.toNat := by
      have := of_decide_eq_false hNotGe; omega
    refine step_dead ?_
    refine step_dead ?_
    refine step_assign_rfl rfl ?_
    refine step_goto ?_
    refine body4_bb11 hCM hSeqT hEndT rfl ?_
    dsimp only
    have hZ : (truncateBits .isize (BitVec.ofNat 128 0)).toNat = 0 := rfl
    rw [hZ]
    unfold Spec.natMin Spec.u64Max at *
    refine ⟨?_, ?_, ?_⟩
    · split at hEndEq <;> split at hEndEq <;> omega
    · intro hCB
      split at hEndEq <;> split at hEndEq <;> omega
    · intro hBC
      refine ⟨?_, ?_⟩
      · split at hEndEq <;> split at hEndEq <;> omega
      · split <;> omega
  · have hGe' : cur.toNat ≤ endB.toNat := of_decide_eq_true hGe
    have hDiffLt : endB.toNat - cur.toNat < 2 ^ 64 := by omega
    have hDiffT := trunc_ofNat_u64 (w := .isize) rfl hDiffLt
    have hDiffC := checkVal_uint hDiffT
    refine step_dead ?_
    refine step_dead ?_
    refine step_live ?_
    refine step_assign_rfl hEndC ?_
    refine step_live ?_
    refine step_assign_rfl hCurC ?_
    refine step_assign_binop (evalBinOp_subWithOverflow_uint64 rfl hEndT hCurT hGe')
      (checkVal_tuple2 hDiffC rfl) ?_
    refine step_assert_ok ?_
    refine step_assign_rfl hDiffC ?_
    refine step_dead ?_
    refine step_dead ?_
    refine step_goto ?_
    refine body4_bb11 hCM hSeqT hEndT hDiffT ?_
    dsimp only
    rw [toNat_ofNat_lt128 hDiffLt]
    unfold Spec.natMin Spec.u64Max at *
    refine ⟨?_, ?_, ?_⟩
    · split at hEndEq <;> split at hEndEq <;> omega
    · intro hCB
      refine ⟨?_, ?_, hEndEq, rfl⟩
      · split at hEndEq <;> split at hEndEq <;> omega
      · by_cases hC0 : chunk.toNat = 0
        · rw [ite_eq_left hC0] at hEndEq ⊢; split at hEndEq <;> omega
        · rw [ite_eq_right hC0] at hEndEq ⊢; split at hEndEq <;> omega
    · intro hBC
      have hEndBuf : endB.toNat = buf.toNat := by
        split at hEndEq <;> split at hEndEq <;> omega
      refine ⟨hEndBuf, ?_⟩
      split <;> omega

private abbrev l4_bb3 (cur buf chunk seq step : BitVec 128) : List LocalSlot :=
  [ .immediate none, im (usz cur), im (usz buf), im (usz chunk), im (u64 seq),
    im (usz step), .immediate none, .dead ] ++
  List.replicate 13 .dead ++ [.immediate none] ++ List.replicate 6 .dead

private theorem body4_bb3 {cur buf chunk seq step : BitVec 128}
    {cm : CallerMemory}
    (hCM : validCallerMemory cm = true)
    (hCurT : truncateBits .isize cur = cur)
    (hBufT : truncateBits .isize buf = buf)
    (hSeqT : truncateBits .i64 seq = seq)
    (hStepT : truncateBits .isize step = step)
    (hStepEq : step.toNat = if chunk.toNat = 0 then 1 else chunk.toNat) :
    RunsV2 (entryProgForBody Captured.program 4) (post4 cur buf chunk seq cm)
      (st 4 3 0 (l4_bb3 cur buf chunk seq step)
        cm (entryMemoryWithCaller cm)) := by
  have hCurC := checkVal_uint hCurT
  have hBufC := checkVal_uint hBufT
  have hStepC := checkVal_uint hStepT
  have hBufLt : buf.toNat < 2 ^ 64 := toNat_lt_of_trunc hBufT
  refine step_dead ?_
  refine step_live ?_
  refine step_live ?_
  refine step_assign_rfl hCurC ?_
  refine step_live ?_
  refine step_assign_rfl hStepC ?_
  refine step_satAdd_u64 rfl hCurT hStepT ?_
  let rawN := if cur.toNat + step.toNat ≤ u64MaxNat then cur.toNat + step.toNat else u64MaxNat
  have hRawLt : rawN < 2 ^ 64 := by dsimp [rawN]; unfold u64MaxNat; split <;> omega
  have hRawT := trunc_ofNat_u64 (w := .isize) rfl hRawLt
  have hRawC := checkVal_uint hRawT
  refine step_dead ?_
  refine step_dead ?_
  refine step_live ?_
  refine step_live ?_
  refine step_live ?_
  refine step_assign_rfl hRawC ?_
  refine step_live ?_
  refine step_assign_rfl hBufC ?_
  refine step_assign_binop (evalBinOp_cmp_uint hRawT hBufT).2.2.1 rfl ?_
  refine step_switch_bool (fun hNotGt => ?_) (fun hGt => ?_)
  · have hLe : (BitVec.ofNat 128 rawN).toNat ≤ buf.toNat := by
      have := of_decide_eq_false hNotGt; omega
    rw [toNat_ofNat_lt128 hRawLt] at hLe
    refine step_dead ?_
    refine step_dead ?_
    refine step_assign_rfl hRawC ?_
    refine step_goto ?_
    refine body4_bb7 hCM hCurT hSeqT hRawT ?_
    rw [toNat_ofNat_lt128 hRawLt, ← hStepEq]
    dsimp [rawN] at hLe ⊢
    unfold u64MaxNat Spec.natMin at *
    split at hLe <;> split <;> split <;> omega
  · have hGt' : (BitVec.ofNat 128 rawN).toNat > buf.toNat := of_decide_eq_true hGt
    rw [toNat_ofNat_lt128 hRawLt] at hGt'
    refine step_dead ?_
    refine step_dead ?_
    refine step_assign_rfl hBufC ?_
    refine step_goto ?_
    refine body4_bb7 hCM hCurT hSeqT hBufT ?_
    rw [← hStepEq]
    dsimp [rawN] at hGt'
    unfold u64MaxNat Spec.natMin at *
    split at hGt' <;> split <;> omega

private theorem next_replay_chunk_ok (q : Query) (hValid : ValidEntryArgsV2 Captured.body_4 q) :
    WellFormedV2 (entryProgForBody Captured.program 4) q ∧
    ¬ DivergesV2 (entryProgForBody Captured.program 4) q ∧
    match q.args with
    | [.scalar curSv, .scalar bufSv, .scalar chunkSv, .scalar seqSv] =>
      let cursor := curSv.bits.toNat
      let bufLen := bufSv.bits.toNat
      let chunkBytes := chunkSv.bits.toNat
      let chunkSeq := seqSv.bits.toNat
      let step := if chunkBytes = 0 then 1 else chunkBytes
      ∃ out : Out,
        BehaviorV2 (entryProgForBody Captured.program 4) q (.returned out) ∧
        out.callerMem = q.callerMem ∧
        match out.ret with
        | .tuple [.scalar endSv, .scalar nextSeqSv] =>
          let endIdx := endSv.bits.toNat
          let nextSeq := nextSeqSv.bits.toNat
          endIdx ≤ bufLen ∧
          (cursor < bufLen →
            cursor < endIdx ∧
            endIdx - cursor ≤ step ∧
            endIdx = Spec.natMin bufLen (cursor + step) ∧
            nextSeq = Spec.natMin Spec.u64Max (chunkSeq + (endIdx - cursor))) ∧
          (bufLen ≤ cursor →
            endIdx = bufLen ∧ nextSeq = chunkSeq)
        | _ => False
    | _ => False := by
  cases q with | mk args cm =>
  have hInit := initStateV2_entry (p := entryProgForBody Captured.program 4)
    (body := Captured.body_4) (hValid := hValid)
  let ⟨v0, v1, v2, v3, hArgs, h0, h1, h2, h3⟩ := checkArgs4 hValid.2.1
  let ⟨cur, hv0, hCurT⟩ := inv_scalar h0
  let ⟨buf, hv1, hBufT⟩ := inv_scalar h1
  let ⟨chunk, hv2, hChunkT⟩ := inv_scalar h2
  let ⟨seq, hv3, hSeqT⟩ := inv_scalar h3
  subst hv0; subst hv1; subst hv2; subst hv3; subst hArgs
  have hCM := hValid.1
  have hChunkC := checkVal_uint hChunkT
  have hRuns : RunsV2 (entryProgForBody Captured.program 4) (post4 cur buf chunk seq cm)
      (st 4 0 0 (initLocalsLoop Captured.body_4 [usz cur, usz buf, usz chunk, u64 seq]
        0 Captured.body_4.locals) cm (entryMemoryWithCaller cm)) := by
    refine step_live ?_
    refine step_live ?_
    refine step_live ?_
    refine step_assign_rfl hChunkC ?_
    refine step_assign_binop (evalBinOp_cmp_uint hChunkT rfl).2.2.2.2 rfl ?_
    refine step_switch_bool (fun hNe => ?_) (fun hEq => ?_)
    · have hNe' : chunk.toNat ≠ 0 := of_decide_eq_false hNe
      refine step_dead ?_
      refine step_assign_rfl hChunkC ?_
      refine step_goto ?_
      refine body4_bb3 hCM hCurT hBufT hSeqT hChunkT ?_
      rw [ite_eq_right hNe']
    · have hEq' : chunk.toNat = 0 := of_decide_eq_true hEq
      refine step_dead ?_
      refine step_assign_rfl rfl ?_
      refine step_goto ?_
      refine body4_bb3 hCM hCurT hBufT hSeqT rfl ?_
      rw [ite_eq_left hEq']
      rfl
  let ⟨hWf, hNDiv, _, hBeh, out, hOutEq, hMem, hRet⟩ := wf_ndiv_beh_of_runsV2 hInit hRuns
  cases hOutEq
  exact ⟨hWf, hNDiv, out, hBeh, hMem, hRet⟩

/-! ## Body 3: `plan_replay` -/

private def post3 (base next buf after : BitVec 128) (mismatch : Bool)
    (cm : CallerMemory) : TerminalOut → Prop :=
  fun o =>
    ∃ out : Out,
      o = .returned out ∧
      out.callerMem = cm ∧
      match out.ret with
      | .tuple [.scalar replayFromSv, .bool truncated, .scalar startIdxSv] =>
        let replayFrom := replayFromSv.bits.toNat
        let startIdx := startIdxSv.bits.toNat
        (truncated = true ↔ (mismatch = true ∨ after.toNat < base.toNat ∨ after.toNat > next.toNat)) ∧
        replayFrom = (if truncated then base.toNat else after.toNat) ∧
        startIdx ≤ buf.toNat ∧
        ((base.toNat ≤ next.toNat ∧ next.toNat - base.toNat = buf.toNat) →
          base.toNat ≤ replayFrom ∧ replayFrom ≤ next.toNat ∧
          startIdx = replayFrom - base.toNat)
      | _ => False

private abbrev l3_bb16 (base next buf after : BitVec 128) (mismatch : Bool)
    (oor trunc : Bool) (rfrom offset startIdx : BitVec 128) (s23 : LocalSlot) : List LocalSlot :=
  [ .immediate none, im (u64 base), im (u64 next), im (usz buf), im (.bool mismatch), im (u64 after),
    im (.bool oor), .dead, .dead, .dead, .dead, .dead,
    im (.bool trunc), .dead, im (u64 rfrom), .dead,
    im (usz offset), .dead, .dead, .dead, .dead, .dead, .dead, s23,
    im (usz startIdx), .immediate none, .dead, .dead, .dead, .dead, .dead ]

private theorem body3_bb16 {base next buf after rfrom offset startIdx : BitVec 128}
    {mismatch oor trunc : Bool} {s23 : LocalSlot} {cm : CallerMemory}
    (hCM : validCallerMemory cm = true)
    (hRfromT : truncateBits .i64 rfrom = rfrom)
    (hStartT : truncateBits .isize startIdx = startIdx)
    (hTruncIff : trunc = true ↔ (mismatch = true ∨ after.toNat < base.toNat ∨ after.toNat > next.toNat))
    (hRfromEq : rfrom.toNat = if trunc then base.toNat else after.toNat)
    (hStartLe : startIdx.toNat ≤ buf.toNat)
    (hStartExact : (base.toNat ≤ next.toNat ∧ next.toNat - base.toNat = buf.toNat) →
      base.toNat ≤ rfrom.toNat ∧ rfrom.toNat ≤ next.toNat ∧ startIdx.toNat = rfrom.toNat - base.toNat) :
    RunsV2 (entryProgForBody Captured.program 3) (post3 base next buf after mismatch cm)
      (st 3 16 0 (l3_bb16 base next buf after mismatch oor trunc rfrom offset startIdx s23)
        cm (entryMemoryWithCaller cm)) := by
  have hRfromC := checkVal_uint hRfromT
  have hStartC := checkVal_uint hStartT
  refine step_dead ?_
  refine step_live ?_
  refine step_assign_rfl hRfromC ?_
  refine step_live ?_
  refine step_assign_rfl rfl ?_
  refine step_live ?_
  refine step_assign_rfl hStartC ?_
  refine step_assign_struct ?_ ?_
  · exact checkVal_struct3 hRfromC rfl hStartC
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_ret_entry hCM ?_
  refine ⟨_, rfl, rfl, ?_⟩
  dsimp only [argValues]
  exact ⟨hTruncIff, hRfromEq, hStartLe, hStartExact⟩

private abbrev l3_bb13 (base next buf after : BitVec 128) (mismatch : Bool)
    (oor trunc : Bool) (rfrom offset : BitVec 128) (s23 : LocalSlot) : List LocalSlot :=
  [ .immediate none, im (u64 base), im (u64 next), im (usz buf), im (.bool mismatch), im (u64 after),
    im (.bool oor), .dead, .dead, .dead, .dead, .dead,
    im (.bool trunc), .dead, im (u64 rfrom), .dead,
    im (usz offset), .immediate none, .dead, .dead, .dead, .dead, .dead, s23,
    .dead, .dead, .dead, .dead, .dead, .dead, .dead ]

private theorem body3_bb13 {base next buf after rfrom offset : BitVec 128}
    {mismatch oor trunc : Bool} {s23 : LocalSlot} {cm : CallerMemory}
    (hCM : validCallerMemory cm = true)
    (hBufT : truncateBits .isize buf = buf)
    (hRfromT : truncateBits .i64 rfrom = rfrom)
    (hOffT : truncateBits .isize offset = offset)
    (hTruncIff : trunc = true ↔ (mismatch = true ∨ after.toNat < base.toNat ∨ after.toNat > next.toNat))
    (hRfromEq : rfrom.toNat = if trunc then base.toNat else after.toNat)
    (hOffEq : offset.toNat = if rfrom.toNat ≥ base.toNat then rfrom.toNat - base.toNat else 0) :
    RunsV2 (entryProgForBody Captured.program 3) (post3 base next buf after mismatch cm)
      (st 3 13 0 (l3_bb13 base next buf after mismatch oor trunc rfrom offset s23)
        cm (entryMemoryWithCaller cm)) := by
  have hBufC := checkVal_uint hBufT
  have hOffC := checkVal_uint hOffT
  refine step_dead ?_
  refine step_live ?_
  refine step_live ?_
  refine step_live ?_
  refine step_assign_rfl hOffC ?_
  refine step_live ?_
  refine step_assign_rfl hBufC ?_
  refine step_assign_binop (evalBinOp_cmp_uint hOffT hBufT).2.2.1 rfl ?_
  refine step_switch_bool (fun hNotGt => ?_) (fun hGt => ?_)
  · have hLe : offset.toNat ≤ buf.toNat := by
      have := of_decide_eq_false hNotGt; omega
    refine step_dead ?_
    refine step_dead ?_
    refine step_assign_rfl hOffC ?_
    refine step_goto ?_
    refine body3_bb16 hCM hRfromT hOffT hTruncIff hRfromEq hLe ?_
    intro ⟨hBN, hDiff⟩
    cases hTr : trunc with
    | true =>
      rw [hTr, ite_eq_left rfl] at hRfromEq
      have hGe : rfrom.toNat ≥ base.toNat := by omega
      rw [ite_eq_left hGe] at hOffEq
      omega
    | false =>
      have hNoTr : ¬ (mismatch = true ∨ after.toNat < base.toNat ∨ after.toNat > next.toNat) := by
        intro h; exact Bool.false_ne_true (hTr ▸ hTruncIff.mpr h)
      rw [hTr, ite_eq_right Bool.false_ne_true] at hRfromEq
      have hGe : rfrom.toNat ≥ base.toNat := by omega
      rw [ite_eq_left hGe] at hOffEq
      omega
  · have hGt' : offset.toNat > buf.toNat := of_decide_eq_true hGt
    refine step_dead ?_
    refine step_dead ?_
    refine step_assign_rfl hBufC ?_
    refine step_goto ?_
    refine body3_bb16 hCM hRfromT hBufT hTruncIff hRfromEq (Nat.le_refl _) ?_
    intro ⟨hBN, hDiff⟩
    cases hTr : trunc with
    | true =>
      rw [hTr, ite_eq_left rfl] at hRfromEq
      have hGe : rfrom.toNat ≥ base.toNat := by omega
      rw [ite_eq_left hGe] at hOffEq
      omega
    | false =>
      have hNoTr : ¬ (mismatch = true ∨ after.toNat < base.toNat ∨ after.toNat > next.toNat) := by
        intro h; exact Bool.false_ne_true (hTr ▸ hTruncIff.mpr h)
      rw [hTr, ite_eq_right Bool.false_ne_true] at hRfromEq
      have hGe : rfrom.toNat ≥ base.toNat := by omega
      rw [ite_eq_left hGe] at hOffEq
      omega

private abbrev l3_bb9 (base next buf after : BitVec 128) (mismatch : Bool)
    (oor trunc : Bool) (rfrom : BitVec 128) : List LocalSlot :=
  [ .immediate none, im (u64 base), im (u64 next), im (usz buf), im (.bool mismatch), im (u64 after),
    im (.bool oor), .dead, .dead, .dead, .dead, .dead,
    im (.bool trunc), .dead, im (u64 rfrom), .immediate none ] ++
  List.replicate 7 .dead ++ [.immediate none] ++ List.replicate 7 .dead

private theorem body3_bb9 {base next buf after rfrom : BitVec 128}
    {mismatch oor trunc : Bool} {cm : CallerMemory}
    (hCM : validCallerMemory cm = true)
    (hBaseT : truncateBits .i64 base = base)
    (hBufT : truncateBits .isize buf = buf)
    (hRfromT : truncateBits .i64 rfrom = rfrom)
    (hTruncIff : trunc = true ↔ (mismatch = true ∨ after.toNat < base.toNat ∨ after.toNat > next.toNat))
    (hRfromEq : rfrom.toNat = if trunc then base.toNat else after.toNat) :
    RunsV2 (entryProgForBody Captured.program 3) (post3 base next buf after mismatch cm)
      (st 3 9 0 (l3_bb9 base next buf after mismatch oor trunc rfrom)
        cm (entryMemoryWithCaller cm)) := by
  have hBaseC := checkVal_uint hBaseT
  have hRfromC := checkVal_uint hRfromT
  have hRfromLt : rfrom.toNat < 2 ^ 64 := toNat_lt_of_trunc hRfromT
  refine step_dead ?_
  refine step_live ?_
  refine step_live ?_
  refine step_live ?_
  refine step_assign_rfl hRfromC ?_
  refine step_live ?_
  refine step_assign_rfl hBaseC ?_
  refine step_assign_binop (evalBinOp_cmp_uint hRfromT hBaseT).2.2.2.1 rfl ?_
  refine step_switch_bool (fun hNotGe => ?_) (fun hGe => ?_)
  · have hNotGe' : ¬ rfrom.toNat ≥ base.toNat := of_decide_eq_false hNotGe
    refine step_dead ?_
    refine step_dead ?_
    refine step_assign_rfl rfl ?_
    refine step_goto ?_
    refine body3_bb13 hCM hBufT hRfromT rfl hTruncIff hRfromEq ?_
    rw [ite_eq_right hNotGe']
    rfl
  · have hGe' : base.toNat ≤ rfrom.toNat := of_decide_eq_true hGe
    have hDiffLt : rfrom.toNat - base.toNat < 2 ^ 64 := by omega
    have hDiff64T := trunc_ofNat_u64 (w := .i64) rfl hDiffLt
    have hDiff64C := checkVal_uint hDiff64T
    have hDiffSzT := trunc_ofNat_u64 (w := .isize) rfl hDiffLt
    have hDiffSzC := checkVal_uint hDiffSzT
    refine step_dead ?_
    refine step_dead ?_
    refine step_live ?_
    refine step_live ?_
    refine step_assign_rfl hRfromC ?_
    refine step_live ?_
    refine step_assign_rfl hBaseC ?_
    refine step_assign_binop (evalBinOp_subWithOverflow_uint64 rfl hRfromT hBaseT hGe')
      (checkVal_tuple2 hDiff64C rfl) ?_
    refine step_assert_ok ?_
    refine step_assign_rfl hDiff64C ?_
    refine step_dead ?_
    refine step_dead ?_
    refine step_assign_cast (evalIntToIntCast_u64_pair rfl rfl hDiff64T) hDiffSzC ?_
    refine step_dead ?_
    refine step_goto ?_
    refine body3_bb13 hCM hBufT hRfromT hDiffSzT hTruncIff hRfromEq ?_
    rw [toNat_ofNat_lt128 hDiffLt, ite_eq_left hGe']

private abbrev l3_bb6 (base next buf after : BitVec 128) (mismatch oor trunc : Bool) :
    List LocalSlot :=
  [ .immediate none, im (u64 base), im (u64 next), im (usz buf), im (.bool mismatch), im (u64 after),
    im (.bool oor), .dead, .dead, .dead, .dead, .dead,
    im (.bool trunc), .immediate none ] ++
  List.replicate 9 .dead ++ [.immediate none] ++ List.replicate 7 .dead

private theorem body3_bb6 {base next buf after : BitVec 128}
    {mismatch oor trunc : Bool} {cm : CallerMemory}
    (hCM : validCallerMemory cm = true)
    (hBaseT : truncateBits .i64 base = base)
    (hBufT : truncateBits .isize buf = buf)
    (hAfterT : truncateBits .i64 after = after)
    (hTruncIff : trunc = true ↔ (mismatch = true ∨ after.toNat < base.toNat ∨ after.toNat > next.toNat)) :
    RunsV2 (entryProgForBody Captured.program 3) (post3 base next buf after mismatch cm)
      (st 3 6 0 (l3_bb6 base next buf after mismatch oor trunc)
        cm (entryMemoryWithCaller cm)) := by
  have hBaseC := checkVal_uint hBaseT
  have hAfterC := checkVal_uint hAfterT
  refine step_dead ?_
  refine step_live ?_
  refine step_live ?_
  refine step_assign_rfl rfl ?_
  refine step_switch_bool (fun hF => ?_) (fun hT => ?_)
  · refine step_assign_rfl hAfterC ?_
    refine step_goto ?_
    refine body3_bb9 hCM hBaseT hBufT hAfterT hTruncIff ?_
    rw [hF]; rfl
  · refine step_assign_rfl hBaseC ?_
    refine step_goto ?_
    refine body3_bb9 hCM hBaseT hBufT hBaseT hTruncIff ?_
    rw [hT]; rfl

private abbrev l3_bb3 (base next buf after : BitVec 128) (mismatch oor : Bool) :
    List LocalSlot :=
  [ .immediate none, im (u64 base), im (u64 next), im (usz buf), im (.bool mismatch), im (u64 after),
    im (.bool oor), .immediate none ] ++
  List.replicate 15 .dead ++ [.immediate none] ++ List.replicate 7 .dead

private theorem body3_bb3 {base next buf after : BitVec 128}
    {mismatch oor : Bool} {cm : CallerMemory}
    (hCM : validCallerMemory cm = true)
    (hBaseT : truncateBits .i64 base = base)
    (hBufT : truncateBits .isize buf = buf)
    (hAfterT : truncateBits .i64 after = after)
    (hOorIff : oor = true ↔ (after.toNat < base.toNat ∨ after.toNat > next.toNat)) :
    RunsV2 (entryProgForBody Captured.program 3) (post3 base next buf after mismatch cm)
      (st 3 3 0 (l3_bb3 base next buf after mismatch oor)
        cm (entryMemoryWithCaller cm)) := by
  refine step_dead ?_
  refine step_live ?_
  refine step_live ?_
  refine step_assign_rfl rfl ?_
  refine step_switch_bool (fun hF => ?_) (fun hT => ?_)
  · refine step_assign_rfl rfl ?_
    refine step_goto ?_
    refine body3_bb6 hCM hBaseT hBufT hAfterT ?_
    constructor
    · intro h; exact Or.inr (hOorIff.mp h)
    · intro h
      cases h with
      | inl hm => rw [hF] at hm; cases hm
      | inr ho => exact hOorIff.mpr ho
  · refine step_assign_rfl rfl ?_
    refine step_goto ?_
    refine body3_bb6 hCM hBaseT hBufT hAfterT ?_
    constructor
    · intro _; exact Or.inl hT
    · intro _; rfl

private theorem plan_replay_ok (q : Query) (hValid : ValidEntryArgsV2 Captured.body_3 q) :
    WellFormedV2 (entryProgForBody Captured.program 3) q ∧
    ¬ DivergesV2 (entryProgForBody Captured.program 3) q ∧
    match q.args with
    | [.scalar baseSv, .scalar nextSv, .scalar bufSv, .bool mismatch, .scalar afterSv] =>
      let baseSeq := baseSv.bits.toNat
      let nextSeq := nextSv.bits.toNat
      let bufLen := bufSv.bits.toNat
      let afterSeq := afterSv.bits.toNat
      ∃ out : Out,
        BehaviorV2 (entryProgForBody Captured.program 3) q (.returned out) ∧
        out.callerMem = q.callerMem ∧
        match out.ret with
        | .tuple [.scalar replayFromSv, .bool truncated, .scalar startIdxSv] =>
          let replayFrom := replayFromSv.bits.toNat
          let startIdx := startIdxSv.bits.toNat
          (truncated = true ↔ (mismatch = true ∨ afterSeq < baseSeq ∨ afterSeq > nextSeq)) ∧
          replayFrom = (if truncated then baseSeq else afterSeq) ∧
          startIdx ≤ bufLen ∧
          ((baseSeq ≤ nextSeq ∧ nextSeq - baseSeq = bufLen) →
            baseSeq ≤ replayFrom ∧ replayFrom ≤ nextSeq ∧
            startIdx = replayFrom - baseSeq)
        | _ => False
    | _ => False := by
  cases q with | mk args cm =>
  have hInit := initStateV2_entry (p := entryProgForBody Captured.program 3)
    (body := Captured.body_3) (hValid := hValid)
  let ⟨v0, v1, v2, v3, v4, hArgs, h0, h1, h2, h3, h4⟩ := checkArgs5 hValid.2.1
  let ⟨base, hv0, hBaseT⟩ := inv_scalar h0
  let ⟨next, hv1, hNextT⟩ := inv_scalar h1
  let ⟨buf, hv2, hBufT⟩ := inv_scalar h2
  let ⟨mismatch, hv3⟩ := inv_bool h3
  let ⟨after, hv4, hAfterT⟩ := inv_scalar h4
  subst hv0; subst hv1; subst hv2; subst hv3; subst hv4; subst hArgs
  have hCM := hValid.1
  have hBaseC := checkVal_uint hBaseT
  have hNextC := checkVal_uint hNextT
  have hAfterC := checkVal_uint hAfterT
  have hRuns : RunsV2 (entryProgForBody Captured.program 3)
      (post3 base next buf after mismatch cm)
      (st 3 0 0 (initLocalsLoop Captured.body_3
        [u64 base, u64 next, usz buf, .bool mismatch, u64 after] 0 Captured.body_3.locals)
        cm (entryMemoryWithCaller cm)) := by
    refine step_live ?_
    refine step_live ?_
    refine step_live ?_
    refine step_assign_rfl hAfterC ?_
    refine step_live ?_
    refine step_assign_rfl hBaseC ?_
    refine step_assign_binop (evalBinOp_cmp_uint hAfterT hBaseT).1 rfl ?_
    refine step_switch_bool (fun hNotLt => ?_) (fun hLt => ?_)
    · have hNotLt' : ¬ after.toNat < base.toNat := of_decide_eq_false hNotLt
      refine step_dead ?_
      refine step_dead ?_
      refine step_live ?_
      refine step_assign_rfl hAfterC ?_
      refine step_live ?_
      refine step_assign_rfl hNextC ?_
      refine step_assign_binop (evalBinOp_cmp_uint hAfterT hNextT).2.2.1 rfl ?_
      refine step_dead ?_
      refine step_dead ?_
      refine step_goto ?_
      refine body3_bb3 hCM hBaseT hBufT hAfterT ?_
      constructor
      · intro h; exact Or.inr (of_decide_eq_true h)
      · intro h
        cases h with
        | inl hlt => exact False.elim (hNotLt' hlt)
        | inr hgt => exact decide_eq_true hgt
    · have hLt' : after.toNat < base.toNat := of_decide_eq_true hLt
      refine step_dead ?_
      refine step_dead ?_
      refine step_assign_rfl rfl ?_
      refine step_goto ?_
      refine body3_bb3 hCM hBaseT hBufT hAfterT ?_
      exact ⟨fun _ => Or.inl hLt', fun _ => rfl⟩
  let ⟨hWf, hNDiv, _, hBeh, out, hOutEq, hMem, hRet⟩ := wf_ndiv_beh_of_runsV2 hInit hRuns
  cases hOutEq
  exact ⟨hWf, hNDiv, out, hBeh, hMem, hRet⟩

/-! ## Body 2: `plan_append` -/

private def post2 (cap buf base next chunk : BitVec 128)
    (cm : CallerMemory) : TerminalOut → Prop :=
  fun o =>
    ∃ out : Out,
      o = .returned out ∧
      out.callerMem = cm ∧
      match out.ret with
      | .tuple [.bool clearExisting, .scalar dropSv, .scalar keepSv,
                .scalar newLenSv, .scalar newBaseSv, .scalar newNextSv] =>
        let dropN := dropSv.bits.toNat
        let keepFrom := keepSv.bits.toNat
        let newLen := newLenSv.bits.toNat
        let newBase := newBaseSv.bits.toNat
        let newNext := newNextSv.bits.toNat
        newLen ≤ cap.toNat ∧
        keepFrom ≤ chunk.toNat ∧
        newNext = Spec.natMin Spec.u64Max (next.toNat + chunk.toNat) ∧
        ((buf.toNat ≤ cap.toNat ∧ base.toNat ≤ next.toNat ∧ next.toNat - base.toNat = buf.toNat) →
          dropN ≤ buf.toNat ∧
          newLen = Spec.natMin cap.toNat (buf.toNat + chunk.toNat) ∧
          newBase ≤ newNext ∧
          newNext - newBase = newLen ∧
          (chunk.toNat - keepFrom) + (if clearExisting then 0 else buf.toNat - dropN) = newLen)
      | _ => False

private abbrev l2_mid33 : List LocalSlot :=
  List.replicate 6 .dead ++ [.immediate none] ++
  List.replicate 7 .dead ++ [.immediate none] ++
  List.replicate 3 .dead ++ [.immediate none] ++
  List.replicate 9 .dead ++ [.immediate none] ++
  List.replicate 4 .dead

private abbrev l2_tail36 : List LocalSlot :=
  List.replicate 7 .dead ++ [.immediate none] ++
  List.replicate 9 .dead ++ [.immediate none] ++
  List.replicate 4 .dead ++ [.immediate none] ++
  List.replicate 8 .dead ++ [.immediate none] ++
  List.replicate 4 .dead

private abbrev l2_bb13 (cap buf base next chunk curLen newNext keepFrom newLen newBase : BitVec 128)
    (s29 s39 : LocalSlot) : List LocalSlot :=
  [ .immediate none, im (usz cap), im (usz buf), im (u64 base), im (u64 next), im (usz chunk),
    im (usz curLen), .dead, .dead, .dead, im (u64 newNext), .dead, .dead, .dead,
    .dead, .dead, .dead, .immediate none, .dead, .dead, .dead,
    .immediate (some .unit), .immediate none, .dead, .dead, .immediate none,
    im (usz keepFrom), .dead, .dead, s29,
    im (usz newLen), im (u64 newBase), .immediate none,
    .dead, .dead, .dead, .dead, .dead, .dead, s39 ] ++ l2_tail36

private theorem body2_bb13
    {cap buf base next chunk curLen newNext keepFrom newLen newBase : BitVec 128}
    {s29 s39 : LocalSlot} {cm : CallerMemory}
    (hCM : validCallerMemory cm = true)
    (hNewNextT : truncateBits .i64 newNext = newNext)
    (hKeepT : truncateBits .isize keepFrom = keepFrom)
    (hNewLenT : truncateBits .isize newLen = newLen)
    (hNewBaseT : truncateBits .i64 newBase = newBase)
    (hCapPos : cap.toNat > 0)
    (hChunkGe : cap.toNat ≤ chunk.toNat)
    (hNewNextEq : newNext.toNat = Spec.natMin Spec.u64Max (next.toNat + chunk.toNat))
    (hKeepEq : keepFrom.toNat = chunk.toNat - cap.toNat)
    (hNewLenEq : newLen.toNat = cap.toNat)
    (hNewBaseEq : newBase.toNat =
      if newNext.toNat ≥ newLen.toNat then newNext.toNat - newLen.toNat else 0) :
    RunsV2 (entryProgForBody Captured.program 2) (post2 cap buf base next chunk cm)
      (st 2 13 0 (l2_bb13 cap buf base next chunk curLen newNext keepFrom newLen newBase s29 s39)
        cm (entryMemoryWithCaller cm)) := by
  have hNewNextC := checkVal_uint hNewNextT
  have hKeepC := checkVal_uint hKeepT
  have hNewLenC := checkVal_uint hNewLenT
  have hNewBaseC := checkVal_uint hNewBaseT
  have hNewLenLt : newLen.toNat < 2 ^ 64 := toNat_lt_of_trunc hNewLenT
  refine step_dead ?_
  refine step_live ?_
  refine step_assign_rfl hKeepC ?_
  refine step_live ?_
  refine step_assign_rfl hNewLenC ?_
  refine step_live ?_
  refine step_assign_rfl hNewBaseC ?_
  refine step_live ?_
  refine step_assign_rfl hNewNextC ?_
  refine step_assign_struct ?_ ?_
  · exact checkVal_struct6 rfl rfl hKeepC hNewLenC hNewBaseC hNewNextC
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_goto ?_
  -- bb24
  refine step_dead ?_
  refine step_dead ?_
  refine step_goto ?_
  -- bb25
  refine step_ret_entry hCM ?_
  refine ⟨_, rfl, rfl, ?_⟩
  dsimp only [argValues]
  have hZ : (truncateBits .isize (BitVec.ofNat 128 0)).toNat = 0 := rfl
  rw [hZ]
  refine ⟨by omega, by omega, hNewNextEq, ?_⟩
  intro ⟨hBC, hBN, hDiff⟩
  have hGe : newNext.toNat ≥ newLen.toNat := by
    unfold Spec.natMin Spec.u64Max at hNewNextEq
    split at hNewNextEq <;> omega
  rw [ite_eq_left hGe] at hNewBaseEq
  refine ⟨by omega, ?_, by omega, by omega, ?_⟩
  · unfold Spec.natMin; split <;> omega
  · rw [ite_eq_left rfl]; omega

private abbrev l2_bb23
    (cap buf base next chunk curLen newNext avail dropE newLen newBase : BitVec 128)
    (s47 s57 s62 s71 : LocalSlot) : List LocalSlot :=
  [ .immediate none, im (usz cap), im (usz buf), im (u64 base), im (u64 next), im (usz chunk),
    im (usz curLen), .dead, .dead, .dead, im (u64 newNext) ] ++
  l2_mid33 ++
  [ im (usz avail), .dead, .dead, s47,
    im (usz dropE), im (usz newLen), .dead, .dead, .dead, .dead, .dead, .dead, .dead, s57,
    .dead, .dead, .dead, .dead, s62,
    im (u64 newBase), .immediate none, .dead, .dead, .dead, .dead, .dead, .dead, s71,
    .dead, .dead, .dead, .dead ]

private theorem body2_bb23
    {cap buf base next chunk curLen newNext avail dropE newLen newBase : BitVec 128}
    {s47 s57 s62 s71 : LocalSlot} {cm : CallerMemory}
    (hCM : validCallerMemory cm = true)
    (hCapT : truncateBits .isize cap = cap)
    (hNewNextT : truncateBits .i64 newNext = newNext)
    (hDropT : truncateBits .isize dropE = dropE)
    (hNewLenT : truncateBits .isize newLen = newLen)
    (hNewBaseT : truncateBits .i64 newBase = newBase)
    (hNewNextEq : newNext.toNat = Spec.natMin Spec.u64Max (next.toNat + chunk.toNat))
    (hNewLenLeCap : newLen.toNat ≤ cap.toNat)
    (hNewBaseEq : newBase.toNat =
      if newNext.toNat ≥ newLen.toNat then newNext.toNat - newLen.toNat else base.toNat)
    (hInv : (buf.toNat ≤ cap.toNat ∧ base.toNat ≤ next.toNat ∧ next.toNat - base.toNat = buf.toNat) →
      dropE.toNat ≤ buf.toNat ∧
      newLen.toNat = Spec.natMin cap.toNat (buf.toNat + chunk.toNat) ∧
      newLen.toNat ≤ newNext.toNat ∧
      chunk.toNat + (buf.toNat - dropE.toNat) = newLen.toNat) :
    RunsV2 (entryProgForBody Captured.program 2) (post2 cap buf base next chunk cm)
      (st 2 23 0
        (l2_bb23 cap buf base next chunk curLen newNext avail dropE newLen newBase s47 s57 s62 s71)
        cm (entryMemoryWithCaller cm)) := by
  have hNewNextC := checkVal_uint hNewNextT
  have hDropC := checkVal_uint hDropT
  have hNewLenC := checkVal_uint hNewLenT
  have hNewBaseC := checkVal_uint hNewBaseT
  refine step_dead ?_
  refine step_live ?_
  refine step_assign_rfl hDropC ?_
  refine step_live ?_
  refine step_assign_rfl hNewLenC ?_
  refine step_live ?_
  refine step_assign_rfl hNewBaseC ?_
  refine step_live ?_
  refine step_assign_rfl hNewNextC ?_
  refine step_assign_struct ?_ ?_
  · exact checkVal_struct6 rfl hDropC rfl hNewLenC hNewBaseC hNewNextC
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_dead ?_
  refine step_goto ?_
  -- bb25
  refine step_ret_entry hCM ?_
  refine ⟨_, rfl, rfl, ?_⟩
  dsimp only [argValues]
  have hZ : (truncateBits .isize (BitVec.ofNat 128 0)).toNat = 0 := rfl
  rw [hZ]
  refine ⟨hNewLenLeCap, by omega, hNewNextEq, ?_⟩
  intro hPre
  let ⟨hDropLe, hLenEq, hLenLeNext, hCons⟩ := hInv hPre
  rw [ite_eq_left hLenLeNext] at hNewBaseEq
  refine ⟨hDropLe, hLenEq, by omega, by omega, ?_⟩
  rw [ite_eq_right Bool.false_ne_true]; omega

private abbrev l2_bb19
    (cap buf base next chunk curLen newNext avail dropE newLen : BitVec 128)
    (s47 s57 s62 : LocalSlot) : List LocalSlot :=
  [ .immediate none, im (usz cap), im (usz buf), im (u64 base), im (u64 next), im (usz chunk),
    im (usz curLen), .dead, .dead, .dead, im (u64 newNext) ] ++
  l2_mid33 ++
  [ im (usz avail), .dead, .dead, s47,
    .dead, .dead, im (.tuple [usz dropE, usz newLen]), .immediate none,
    .dead, .dead, .dead, .dead, .dead, s57,
    .dead, .dead, .dead, .dead, s62 ] ++
  List.replicate 8 .dead ++ [.immediate none] ++ List.replicate 4 .dead

private theorem body2_bb19
    {cap buf base next chunk curLen newNext avail dropE newLen : BitVec 128}
    {s47 s57 s62 : LocalSlot} {cm : CallerMemory}
    (hCM : validCallerMemory cm = true)
    (hCapT : truncateBits .isize cap = cap)
    (hBaseT : truncateBits .i64 base = base)
    (hNewNextT : truncateBits .i64 newNext = newNext)
    (hDropT : truncateBits .isize dropE = dropE)
    (hNewLenT : truncateBits .isize newLen = newLen)
    (hNewNextEq : newNext.toNat = Spec.natMin Spec.u64Max (next.toNat + chunk.toNat))
    (hNewLenLeCap : newLen.toNat ≤ cap.toNat)
    (hInv : (buf.toNat ≤ cap.toNat ∧ base.toNat ≤ next.toNat ∧ next.toNat - base.toNat = buf.toNat) →
      dropE.toNat ≤ buf.toNat ∧
      newLen.toNat = Spec.natMin cap.toNat (buf.toNat + chunk.toNat) ∧
      newLen.toNat ≤ newNext.toNat ∧
      chunk.toNat + (buf.toNat - dropE.toNat) = newLen.toNat) :
    RunsV2 (entryProgForBody Captured.program 2) (post2 cap buf base next chunk cm)
      (st 2 19 0
        (l2_bb19 cap buf base next chunk curLen newNext avail dropE newLen s47 s57 s62)
        cm (entryMemoryWithCaller cm)) := by
  have hBaseC := checkVal_uint hBaseT
  have hNewNextC := checkVal_uint hNewNextT
  have hDropC := checkVal_uint hDropT
  have hNewLenC := checkVal_uint hNewLenT
  have hNewLenLt : newLen.toNat < 2 ^ 64 := toNat_lt_of_trunc hNewLenT
  have hNewNextLt : newNext.toNat < 2 ^ 64 := toNat_lt_of_trunc hNewNextT
  have hNewLen64T : truncateBits .i64 newLen = newLen := by
    apply bitVec_eq_of_toNat_eq
    rw [toNat_truncateBits, intWidthModulus_eq_pow]
    exact Nat.mod_eq_of_lt hNewLenLt
  have hNewLen64C := checkVal_uint hNewLen64T
  refine step_dead ?_
  refine step_nop ?_
  refine step_live ?_
  refine step_assign_rfl hDropC ?_
  refine step_live ?_
  refine step_assign_rfl hNewLenC ?_
  refine step_dead ?_
  refine step_live ?_
  refine step_live ?_
  refine step_live ?_
  refine step_assign_rfl hNewNextC ?_
  refine step_live ?_
  refine step_live ?_
  refine step_assign_rfl hNewLenC ?_
  refine step_assign_cast (evalIntToIntCast_u64_pair rfl rfl hNewLenT) hNewLen64C ?_
  refine step_dead ?_
  refine step_assign_binop (evalBinOp_cmp_uint hNewNextT hNewLen64T).2.2.2.1 rfl ?_
  refine step_switch_bool (fun hNotGe => ?_) (fun hGe => ?_)
  · have hNotGe' : ¬ newNext.toNat ≥ newLen.toNat := of_decide_eq_false hNotGe
    refine step_dead ?_
    refine step_dead ?_
    refine step_assign_rfl hBaseC ?_
    refine step_goto ?_
    refine body2_bb23 hCM hCapT hNewNextT hDropT hNewLenT hBaseT hNewNextEq hNewLenLeCap ?_ hInv
    rw [ite_eq_right hNotGe']
  · have hGe' : newLen.toNat ≤ newNext.toNat := of_decide_eq_true hGe
    have hDiffLt : newNext.toNat - newLen.toNat < 2 ^ 64 := by omega
    have hDiffT := trunc_ofNat_u64 (w := .i64) rfl hDiffLt
    have hDiffC := checkVal_uint hDiffT
    refine step_dead ?_
    refine step_dead ?_
    refine step_live ?_
    refine step_assign_rfl hNewNextC ?_
    refine step_live ?_
    refine step_live ?_
    refine step_assign_rfl hNewLenC ?_
    refine step_assign_cast (evalIntToIntCast_u64_pair rfl rfl hNewLenT) hNewLen64C ?_
    refine step_dead ?_
    refine step_assign_binop (evalBinOp_subWithOverflow_uint64 rfl hNewNextT hNewLen64T hGe')
      (checkVal_tuple2 hDiffC rfl) ?_
    refine step_assert_ok ?_
    refine step_assign_rfl hDiffC ?_
    refine step_dead ?_
    refine step_dead ?_
    refine step_goto ?_
    refine body2_bb23 hCM hCapT hNewNextT hDropT hNewLenT hDiffT hNewNextEq hNewLenLeCap ?_ hInv
    rw [toNat_ofNat_lt128 hDiffLt, ite_eq_left hGe']

private abbrev l2_bb3 (cap buf base next chunk curLen : BitVec 128) : List LocalSlot :=
  [ .immediate none, im (usz cap), im (usz buf), im (u64 base), im (u64 next), im (usz chunk),
    im (usz curLen), .immediate none, .dead, .dead, .dead ] ++
  l2_mid33 ++
  List.replicate 3 .dead ++ [.immediate none] ++
  List.replicate 9 .dead ++ [.immediate none] ++
  List.replicate 4 .dead ++ [.immediate none] ++
  List.replicate 8 .dead ++ [.immediate none] ++
  List.replicate 4 .dead

private theorem body2_bb3 {cap buf base next chunk curLen : BitVec 128}
    {cm : CallerMemory}
    (hCM : validCallerMemory cm = true)
    (hCapT : truncateBits .isize cap = cap)
    (hBufT : truncateBits .isize buf = buf)
    (hBaseT : truncateBits .i64 base = base)
    (hNextT : truncateBits .i64 next = next)
    (hChunkT : truncateBits .isize chunk = chunk)
    (hCurT : truncateBits .isize curLen = curLen)
    (hCurEq : curLen.toNat = if buf.toNat > cap.toNat then cap.toNat else buf.toNat) :
    RunsV2 (entryProgForBody Captured.program 2) (post2 cap buf base next chunk cm)
      (st 2 3 0 (l2_bb3 cap buf base next chunk curLen)
        cm (entryMemoryWithCaller cm)) := by
  have hCapC := checkVal_uint hCapT
  have hNextC := checkVal_uint hNextT
  have hChunkC := checkVal_uint hChunkT
  have hCurC := checkVal_uint hCurT
  have hCapLt : cap.toNat < 2 ^ 64 := toNat_lt_of_trunc hCapT
  have hChunkLt : chunk.toNat < 2 ^ 64 := toNat_lt_of_trunc hChunkT
  have hChunk64T : truncateBits .i64 chunk = chunk := by
    apply bitVec_eq_of_toNat_eq
    rw [toNat_truncateBits, intWidthModulus_eq_pow]
    exact Nat.mod_eq_of_lt hChunkLt
  have hChunk64C := checkVal_uint hChunk64T
  refine step_dead ?_
  refine step_live ?_
  refine step_live ?_
  refine step_assign_rfl hNextC ?_
  refine step_live ?_
  refine step_live ?_
  refine step_assign_rfl hChunkC ?_
  refine step_assign_cast (evalIntToIntCast_u64_pair rfl rfl hChunkT) hChunk64C ?_
  refine step_dead ?_
  refine step_satAdd_u64 rfl hNextT hChunk64T ?_
  let newNextN := if next.toNat + chunk.toNat ≤ u64MaxNat
    then next.toNat + chunk.toNat else u64MaxNat
  have hNewNextLt : newNextN < 2 ^ 64 := by dsimp [newNextN]; unfold u64MaxNat; split <;> omega
  have hNewNextT := trunc_ofNat_u64 (w := .i64) rfl hNewNextLt
  have hNewNextC := checkVal_uint hNewNextT
  have hNewNextEq : (BitVec.ofNat 128 newNextN).toNat =
      Spec.natMin Spec.u64Max (next.toNat + chunk.toNat) := by
    rw [toNat_ofNat_lt128 hNewNextLt]
    exact satAdd_eq_natMin next.toNat chunk.toNat
  -- bb4
  refine step_dead ?_
  refine step_dead ?_
  refine step_live ?_
  refine step_live ?_
  refine step_live ?_
  refine step_assign_rfl hCapC ?_
  refine step_assign_binop (evalBinOp_cmp_uint hCapT rfl).2.2.2.2 rfl ?_
  refine step_switch_bool (fun hCapNe0 => ?_) (fun hCapEq0 => ?_)
  · -- bb6: capacity != 0
    have hCapPos : cap.toNat > 0 := by
      have hNe := of_decide_eq_false hCapNe0
      have hZ : (truncateBits .isize (BitVec.ofNat 128 0)).toNat = 0 := rfl
      rw [hZ] at hNe
      omega
    refine step_dead ?_
    refine step_assign_rfl rfl ?_
    refine step_dead ?_
    refine step_dead ?_
    refine step_live ?_
    refine step_live ?_
    refine step_live ?_
    refine step_assign_rfl hChunkC ?_
    refine step_live ?_
    refine step_assign_rfl hCapC ?_
    refine step_assign_binop (evalBinOp_cmp_uint hChunkT hCapT).2.2.2.1 rfl ?_
    refine step_switch_bool (fun hChunkLtCap => ?_) (fun hChunkGeCap => ?_)
    · -- bb8: chunk_len < capacity
      have hChunkLtCap' : chunk.toNat < cap.toNat := by
        have := of_decide_eq_false hChunkLtCap; omega
      have hCurLeCap : curLen.toNat ≤ cap.toNat := by
        rw [hCurEq]; split <;> omega
      have hAvailLt : cap.toNat - curLen.toNat < 2 ^ 64 := by omega
      have hAvailT := trunc_ofNat_u64 (w := .isize) rfl hAvailLt
      have hAvailC := checkVal_uint hAvailT
      refine step_dead ?_
      refine step_dead ?_
      refine step_assign_rfl rfl ?_
      refine step_dead ?_
      refine step_dead ?_
      refine step_live ?_
      refine step_live ?_
      refine step_assign_rfl hCapC ?_
      refine step_live ?_
      refine step_assign_rfl hCurC ?_
      refine step_assign_binop (evalBinOp_subWithOverflow_uint64 rfl hCapT hCurT hCurLeCap)
        (checkVal_tuple2 hAvailC rfl) ?_
      refine step_assert_ok ?_
      -- bb14
      refine step_assign_rfl hAvailC ?_
      refine step_dead ?_
      refine step_dead ?_
      refine step_live ?_
      refine step_live ?_
      refine step_live ?_
      refine step_assign_rfl hChunkC ?_
      refine step_live ?_
      refine step_assign_rfl hAvailC ?_
      refine step_assign_binop (evalBinOp_cmp_uint hChunkT hAvailT).2.2.1 rfl ?_
      refine step_switch_bool (fun hNotGt => ?_) (fun hGt => ?_)
      · -- bb17: chunk_len <= avail
        have hLeAvail : chunk.toNat ≤ cap.toNat - curLen.toNat := by
          have := of_decide_eq_false hNotGt
          rw [toNat_ofNat_lt128 hAvailLt] at this
          omega
        have hSumLt : curLen.toNat + chunk.toNat < 2 ^ 64 := by omega
        have hSumT := trunc_ofNat_u64 (w := .isize) rfl hSumLt
        have hSumC := checkVal_uint hSumT
        refine step_dead ?_
        refine step_dead ?_
        refine step_live ?_
        refine step_live ?_
        refine step_assign_rfl hCurC ?_
        refine step_live ?_
        refine step_assign_rfl hChunkC ?_
        refine step_assign_binop (evalBinOp_addWithOverflow_uint64 rfl hCurT hChunkT hSumLt)
          (checkVal_tuple2 hSumC rfl) ?_
        refine step_assert_ok ?_
        -- bb18
        refine step_assign_rfl hSumC ?_
        refine step_dead ?_
        refine step_dead ?_
        refine step_assign_tuple ?_ ?_
        · exact checkVal_list_cons rfl (checkVal_list_cons hSumC rfl)
        refine step_dead ?_
        refine step_goto ?_
        refine body2_bb19 hCM hCapT hBaseT hNewNextT rfl hSumT hNewNextEq ?_ ?_
        · rw [toNat_ofNat_lt128 hSumLt]; omega
        · intro ⟨hBC, hBN, hDiff⟩
          have hCurBuf : curLen.toNat = buf.toNat := by rw [hCurEq]; split <;> omega
          have hZ : (truncateBits .isize (BitVec.ofNat 128 0)).toNat = 0 := rfl
          rw [hZ, toNat_ofNat_lt128 hSumLt]
          refine ⟨by omega, ?_, ?_, by omega⟩
          · unfold Spec.natMin; split <;> omega
          · rw [hNewNextEq]; unfold Spec.natMin Spec.u64Max; split <;> omega
      · -- bb15: chunk_len > avail
        have hGtAvail : cap.toNat - curLen.toNat < chunk.toNat := by
          have := of_decide_eq_true hGt
          rw [toNat_ofNat_lt128 hAvailLt] at this
          omega
        have hAvailLeChunk : (BitVec.ofNat 128 (cap.toNat - curLen.toNat)).toNat ≤ chunk.toNat := by
          rw [toNat_ofNat_lt128 hAvailLt]; omega
        have hDropLt : chunk.toNat - (BitVec.ofNat 128 (cap.toNat - curLen.toNat)).toNat < 2 ^ 64 := by
          omega
        have hDropT := trunc_ofNat_u64 (w := .isize) rfl hDropLt
        have hDropC := checkVal_uint hDropT
        refine step_dead ?_
        refine step_dead ?_
        refine step_live ?_
        refine step_live ?_
        refine step_assign_rfl hChunkC ?_
        refine step_live ?_
        refine step_assign_rfl hAvailC ?_
        refine step_assign_binop (evalBinOp_subWithOverflow_uint64 rfl hChunkT hAvailT hAvailLeChunk)
          (checkVal_tuple2 hDropC rfl) ?_
        refine step_assert_ok ?_
        -- bb16
        refine step_assign_rfl hDropC ?_
        refine step_dead ?_
        refine step_dead ?_
        refine step_live ?_
        refine step_assign_rfl hCapC ?_
        refine step_assign_tuple ?_ ?_
        · exact checkVal_list_cons hDropC (checkVal_list_cons hCapC rfl)
        refine step_dead ?_
        refine step_dead ?_
        refine step_goto ?_
        refine body2_bb19 hCM hCapT hBaseT hNewNextT hDropT hCapT hNewNextEq (Nat.le_refl _) ?_
        intro ⟨hBC, hBN, hDiff⟩
        have hCurBuf : curLen.toNat = buf.toNat := by rw [hCurEq]; split <;> omega
        rw [toNat_ofNat_lt128 hDropLt, toNat_ofNat_lt128 hAvailLt]
        refine ⟨by omega, ?_, ?_, by omega⟩
        · unfold Spec.natMin; split <;> omega
        · rw [hNewNextEq]; unfold Spec.natMin Spec.u64Max; split <;> omega
    · -- bb7: chunk_len >= capacity
      have hChunkGeCap' : cap.toNat ≤ chunk.toNat := of_decide_eq_true hChunkGeCap
      have hKeepLt : chunk.toNat - cap.toNat < 2 ^ 64 := by omega
      have hKeepT := trunc_ofNat_u64 (w := .isize) rfl hKeepLt
      have hKeepC := checkVal_uint hKeepT
      have hCap64T : truncateBits .i64 cap = cap := by
        apply bitVec_eq_of_toNat_eq
        rw [toNat_truncateBits, intWidthModulus_eq_pow]
        exact Nat.mod_eq_of_lt hCapLt
      have hCap64C := checkVal_uint hCap64T
      refine step_dead ?_
      refine step_dead ?_
      refine step_live ?_
      refine step_live ?_
      refine step_assign_rfl hChunkC ?_
      refine step_live ?_
      refine step_assign_rfl hCapC ?_
      refine step_assign_binop (evalBinOp_subWithOverflow_uint64 rfl hChunkT hCapT hChunkGeCap')
        (checkVal_tuple2 hKeepC rfl) ?_
      refine step_assert_ok ?_
      -- bb9
      refine step_assign_rfl hKeepC ?_
      refine step_dead ?_
      refine step_dead ?_
      refine step_live ?_
      refine step_assign_rfl hCapC ?_
      refine step_live ?_
      refine step_live ?_
      refine step_live ?_
      refine step_assign_rfl hNewNextC ?_
      refine step_live ?_
      refine step_live ?_
      refine step_assign_rfl hCapC ?_
      refine step_assign_cast (evalIntToIntCast_u64_pair rfl rfl hCapT) hCap64C ?_
      refine step_dead ?_
      refine step_assign_binop (evalBinOp_cmp_uint hNewNextT hCap64T).2.2.2.1 rfl ?_
      refine step_switch_bool (fun hNotGe => ?_) (fun hGe => ?_)
      · have hNotGe' : ¬ (BitVec.ofNat 128 newNextN).toNat ≥ cap.toNat :=
          of_decide_eq_false hNotGe
        refine step_dead ?_
        refine step_dead ?_
        refine step_assign_rfl rfl ?_
        refine step_goto ?_
        refine body2_bb13 (newBase := truncateBits .i64 (BitVec.ofNat 128 0))
          hCM hNewNextT hKeepT hCapT rfl hCapPos hChunkGeCap'
          hNewNextEq (toNat_ofNat_lt128 hKeepLt) rfl ?_
        rw [ite_eq_right hNotGe']; rfl
      · have hGe' : cap.toNat ≤ (BitVec.ofNat 128 newNextN).toNat :=
          of_decide_eq_true hGe
        have hSubLt : (BitVec.ofNat 128 newNextN).toNat - cap.toNat < 2 ^ 64 := by
          rw [toNat_ofNat_lt128 hNewNextLt]; omega
        have hSubT := trunc_ofNat_u64 (w := .i64) rfl hSubLt
        have hSubC := checkVal_uint hSubT
        refine step_dead ?_
        refine step_dead ?_
        refine step_live ?_
        refine step_assign_rfl hNewNextC ?_
        refine step_live ?_
        refine step_live ?_
        refine step_assign_rfl hCapC ?_
        refine step_assign_cast (evalIntToIntCast_u64_pair rfl rfl hCapT) hCap64C ?_
        refine step_dead ?_
        refine step_assign_binop (evalBinOp_subWithOverflow_uint64 rfl hNewNextT hCap64T hGe')
          (checkVal_tuple2 hSubC rfl) ?_
        refine step_assert_ok ?_
        -- bb11
        refine step_assign_rfl hSubC ?_
        refine step_dead ?_
        refine step_dead ?_
        refine step_goto ?_
        refine body2_bb13 hCM hNewNextT hKeepT hCapT hSubT hCapPos hChunkGeCap'
          hNewNextEq (toNat_ofNat_lt128 hKeepLt) rfl ?_
        rw [toNat_ofNat_lt128 hSubLt, ite_eq_left hGe']
  · -- bb5: capacity == 0
    have hCap0 : cap.toNat = 0 := by
      have hEq := of_decide_eq_true hCapEq0
      have hZ : (truncateBits .isize (BitVec.ofNat 128 0)).toNat = 0 := rfl
      rw [hZ] at hEq
      exact hEq
    refine step_dead ?_
    refine step_live ?_
    refine step_assign_rfl hChunkC ?_
    refine step_live ?_
    refine step_assign_rfl hNewNextC ?_
    refine step_live ?_
    refine step_assign_rfl hNewNextC ?_
    refine step_assign_struct ?_ ?_
    · exact checkVal_struct6 rfl rfl hChunkC rfl hNewNextC hNewNextC
    refine step_dead ?_
    refine step_dead ?_
    refine step_dead ?_
    refine step_dead ?_
    refine step_dead ?_
    refine step_goto ?_
    -- bb24
    refine step_dead ?_
    refine step_dead ?_
    refine step_goto ?_
    -- bb25
    refine step_ret_entry hCM ?_
    refine ⟨_, rfl, rfl, ?_⟩
    dsimp only [argValues]
    have hZ : (truncateBits .isize (BitVec.ofNat 128 0)).toNat = 0 := rfl
    rw [hZ]
    refine ⟨by omega, Nat.le_refl _, hNewNextEq, ?_⟩
    intro _
    refine ⟨by omega, ?_, Nat.le_refl _, by omega, ?_⟩
    · unfold Spec.natMin; rw [hCap0]; split <;> omega
    · rw [ite_eq_left rfl]; omega

private theorem plan_append_ok (q : Query) (hValid : ValidEntryArgsV2 Captured.body_2 q) :
    WellFormedV2 (entryProgForBody Captured.program 2) q ∧
    ¬ DivergesV2 (entryProgForBody Captured.program 2) q ∧
    match q.args with
    | [.scalar capSv, .scalar bufSv, .scalar baseSv, .scalar nextSv, .scalar chunkSv] =>
      let cap := capSv.bits.toNat
      let bufLen := bufSv.bits.toNat
      let baseSeq := baseSv.bits.toNat
      let nextSeq := nextSv.bits.toNat
      let chunkLen := chunkSv.bits.toNat
      ∃ out : Out,
        BehaviorV2 (entryProgForBody Captured.program 2) q (.returned out) ∧
        out.callerMem = q.callerMem ∧
        match out.ret with
        | .tuple [.bool clearExisting, .scalar dropSv, .scalar keepSv,
                  .scalar newLenSv, .scalar newBaseSv, .scalar newNextSv] =>
          let dropN := dropSv.bits.toNat
          let keepFrom := keepSv.bits.toNat
          let newLen := newLenSv.bits.toNat
          let newBase := newBaseSv.bits.toNat
          let newNext := newNextSv.bits.toNat
          newLen ≤ cap ∧
          keepFrom ≤ chunkLen ∧
          newNext = Spec.natMin Spec.u64Max (nextSeq + chunkLen) ∧
          ((bufLen ≤ cap ∧ baseSeq ≤ nextSeq ∧ nextSeq - baseSeq = bufLen) →
            dropN ≤ bufLen ∧
            newLen = Spec.natMin cap (bufLen + chunkLen) ∧
            newBase ≤ newNext ∧
            newNext - newBase = newLen ∧
            (chunkLen - keepFrom) + (if clearExisting then 0 else bufLen - dropN) = newLen)
        | _ => False
    | _ => False := by
  cases q with | mk args cm =>
  have hInit := initStateV2_entry (p := entryProgForBody Captured.program 2)
    (body := Captured.body_2) (hValid := hValid)
  let ⟨v0, v1, v2, v3, v4, hArgs, h0, h1, h2, h3, h4⟩ := checkArgs5 hValid.2.1
  let ⟨cap, hv0, hCapT⟩ := inv_scalar h0
  let ⟨buf, hv1, hBufT⟩ := inv_scalar h1
  let ⟨base, hv2, hBaseT⟩ := inv_scalar h2
  let ⟨next, hv3, hNextT⟩ := inv_scalar h3
  let ⟨chunk, hv4, hChunkT⟩ := inv_scalar h4
  subst hv0; subst hv1; subst hv2; subst hv3; subst hv4; subst hArgs
  have hCM := hValid.1
  have hCapC := checkVal_uint hCapT
  have hBufC := checkVal_uint hBufT
  have hRuns : RunsV2 (entryProgForBody Captured.program 2)
      (post2 cap buf base next chunk cm)
      (st 2 0 0 (initLocalsLoop Captured.body_2
        [usz cap, usz buf, u64 base, u64 next, usz chunk] 0 Captured.body_2.locals)
        cm (entryMemoryWithCaller cm)) := by
    refine step_live ?_
    refine step_live ?_
    refine step_live ?_
    refine step_assign_rfl hBufC ?_
    refine step_live ?_
    refine step_assign_rfl hCapC ?_
    refine step_assign_binop (evalBinOp_cmp_uint hBufT hCapT).2.2.1 rfl ?_
    refine step_switch_bool (fun hNotGt => ?_) (fun hGt => ?_)
    · have hNotGt' : ¬ buf.toNat > cap.toNat := of_decide_eq_false hNotGt
      refine step_dead ?_
      refine step_dead ?_
      refine step_assign_rfl hBufC ?_
      refine step_goto ?_
      refine body2_bb3 hCM hCapT hBufT hBaseT hNextT hChunkT hBufT ?_
      rw [ite_eq_right hNotGt']
    · have hGt' : buf.toNat > cap.toNat := of_decide_eq_true hGt
      refine step_dead ?_
      refine step_dead ?_
      refine step_assign_rfl hCapC ?_
      refine step_goto ?_
      refine body2_bb3 hCM hCapT hBufT hBaseT hNextT hChunkT hCapT ?_
      rw [ite_eq_left hGt']
  let ⟨hWf, hNDiv, _, hBeh, out, hOutEq, hMem, hRet⟩ := wf_ndiv_beh_of_runsV2 hInit hRuns
  cases hOutEq
  exact ⟨hWf, hNDiv, out, hBeh, hMem, hRet⟩

/-! ## Program-wide static admission and top-level `UnitTheoremV2` -/

private theorem body2_locals_wf :
    Captured.body_2.locals.all (recTyWfV2 none) = true := by
  change (([_] ++ _) ++ _).all _ = true
  exact list_all_append_true
    (list_all_append_true (by rfl) (by rfl))
    (list_all_append_true (by rfl) (list_all_append_true (by rfl) (by rfl)))

private theorem body2_locals_noRec :
    (recAdtKeysListV2 Captured.body_2.locals).1 = [] := by
  exact recAdtKeysListV2_append_fst
    (recAdtKeysListV2_append_fst (by rfl) (by rfl))
    (recAdtKeysListV2_append_fst (by rfl) (recAdtKeysListV2_append_fst (by rfl) (by rfl)))

private theorem program_recTys_admitted :
    programRecTysAdmittedV2 Captured.program = true := by
  apply programRecTysAdmittedV2_of
  · change (Captured.body_0.locals ++
      (Captured.body_1.locals ++
      (Captured.body_2.locals ++
      (Captured.body_3.locals ++
      (Captured.body_4.locals ++ []))))).all (recTyWfV2 none) = true
    exact list_all_append_true (by rfl)
      (list_all_append_true (by rfl)
        (list_all_append_true body2_locals_wf
          (list_all_append_true (by rfl)
            (list_all_append_true (by rfl) rfl))))
  · change (recAdtKeysListV2 (Captured.body_0.locals ++
      (Captured.body_1.locals ++
      (Captured.body_2.locals ++
      (Captured.body_3.locals ++
      (Captured.body_4.locals ++ [])))))).1 = []
    exact recAdtKeysListV2_append_fst (by rfl)
      (recAdtKeysListV2_append_fst (by rfl)
        (recAdtKeysListV2_append_fst body2_locals_noRec
          (recAdtKeysListV2_append_fst (by rfl)
            (recAdtKeysListV2_append_fst (by rfl) rfl))))

theorem verify : Expected.claim := by
  refine ⟨rfl, rfl, rfl, rfl, rfl, rfl, ?_, ?_⟩
  · intro defId body hGet
    match defId with
    | 0 =>
      cases hGet
      exact ⟨rfl, bodyStaticAdmittedV2_of program_recTys_admitted,
        fun q hV _ => (clamp_cols_ok q hV).1⟩
    | 1 =>
      cases hGet
      exact ⟨rfl, bodyStaticAdmittedV2_of program_recTys_admitted,
        fun q hV _ => (clamp_rows_ok q hV).1⟩
    | 2 =>
      cases hGet
      exact ⟨rfl, bodyStaticAdmittedV2_of program_recTys_admitted,
        fun q hV _ => (plan_append_ok q hV).1⟩
    | 3 =>
      cases hGet
      exact ⟨rfl, bodyStaticAdmittedV2_of program_recTys_admitted,
        fun q hV _ => (plan_replay_ok q hV).1⟩
    | 4 =>
      cases hGet
      exact ⟨rfl, bodyStaticAdmittedV2_of program_recTys_admitted,
        fun q hV _ => (next_replay_chunk_ok q hV).1⟩
    | n + 5 => cases hGet
  · refine ⟨rfl, ?_, ?_, ?_, ?_, ?_⟩
    · exact ⟨rfl, fun q hV => (clamp_cols_ok q hV).2⟩
    · exact ⟨rfl, fun q hV => (clamp_rows_ok q hV).2⟩
    · exact ⟨rfl, fun q hV => (plan_append_ok q hV).2⟩
    · exact ⟨rfl, fun q hV => (plan_replay_ok q hV).2⟩
    · exact ⟨rfl, fun q hV => (next_replay_chunk_ok q hV).2⟩

end Proof
