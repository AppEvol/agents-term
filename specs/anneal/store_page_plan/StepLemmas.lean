prelude
import Init.Data.BitVec.Lemmas
import Init.Data.Nat.Lemmas
import Init.Data.List.Lemmas
import Init.Omega
import Anneal.MirWp
import Anneal.MirWp.V2StepShield
import Anneal.MirSymExec.V2

/-! Reusable Profile v2 stepping, `Option<usize>`, `checked_sub`, and intra-crate call lemmas for
`daemon/src/store/page_plan.rs`. -/

namespace StepLemmas

open Trusted.MirAst Trusted.MirSemantics Anneal.MirWp Anneal.MirSymExec.V2

abbrev u64 (bits : BitVec 128) : Val := .scalar ⟨.i64, false, bits⟩
abbrev usz (bits : BitVec 128) : Val := .scalar ⟨.isize, false, bits⟩
abbrev im (v : Val) : LocalSlot := .immediate (some v)

abbrev st (d b i : Nat) (l : List LocalSlot) (cm : CallerMemory)
    (m : MemoryState) : State :=
  stateV2 (frameV2 d b i l) cm m

theorem initStateV2_entry {p : Program} {body : Body} {args : List Val}
    {cm : CallerMemory}
    (hPW : Nat.beq p.pointerWidthBits 64 = true := by rfl)
    (hPV : Nat.beq p.mirProfileVersion 2 = true := by rfl)
    (hEntry : Trusted.MirSemantics.getElem? p.bodies p.entryDefId = some body := by rfl)
    (hNonEmpty : body.basicBlocks.isEmpty = false := by rfl)
    (hArgLt : Nat.blt body.argumentCount body.locals.length = true := by rfl)
    (hSto : storageAnnotationsInBounds body = true := by rfl)
    (hDiscr : discriminantTypesValidV2 body = true := by rfl)
    (hCast : castTypesValid body = true := by rfl)
    (hLocs : body.locals.all isSupportedV2LocalTy = true := by rfl)
    (hValid : ValidEntryArgsV2 body ⟨args, cm⟩)
    (hAct : assertConditionTypesValid body = true := by rfl)
    (hNoRaw : tyListHasRawPtrV2
      ((body.locals.drop 1).take body.argumentCount) = false := by rfl)
    (hNotExt : body.isExternal = false := by rfl) :
    initStateV2 p ⟨args, cm⟩ = .ok (stateV2 (frameV2 p.entryDefId 0 0
      (initLocalsLoop body args 0 body.locals)) cm
      (entryMemoryWithCaller cm)) := by
  let ⟨hCM, hArgs, hRefs, hDisj⟩ := hValid
  have h := Anneal.MirWp.initStateV2_ok_of hPW hPV hCM hEntry hNonEmpty hArgLt
    hSto hDiscr hCast hAct hLocs hArgs hRefs hDisj hNotExt
  unfold entryMemoryForArgsV2 at h
  rw [hNoRaw] at h
  exact h

theorem list_all_append_true {α : Type} {f : α → Bool} {xs ys : List α}
    (hx : xs.all f = true) (hy : ys.all f = true) :
    (xs ++ ys).all f = true := by
  induction xs with
  | nil => exact hy
  | cons x xs ih =>
    change (f x && xs.all f) = true at hx
    change (f x && (xs ++ ys).all f) = true
    cases hfx : f x with
    | false => rw [hfx] at hx; cases hx
    | true =>
      rw [hfx] at hx
      exact ih hx

theorem recAdtKeysListV2_append_fst {xs ys : List MirTy}
    (hx : (recAdtKeysListV2 xs).1 = []) (hy : (recAdtKeysListV2 ys).1 = []) :
    (recAdtKeysListV2 (xs ++ ys)).1 = [] := by
  induction xs with
  | nil => exact hy
  | cons x xs ih =>
    change (recAdtKeysV2 x).1 ++ (recAdtKeysListV2 xs).1 = [] at hx
    change (recAdtKeysV2 x).1 ++ (recAdtKeysListV2 (xs ++ ys)).1 = []
    cases h1 : (recAdtKeysV2 x).1 with
    | cons _ _ => rw [h1] at hx; cases hx
    | nil =>
      rw [h1] at hx
      exact ih hx

theorem programRecTysAdmittedV2_of {p : Program}
    (hWf : (bodiesLocalTysV2 p.bodies).all (recTyWfV2 none) = true)
    (hNoRec : (recAdtKeysListV2 (bodiesLocalTysV2 p.bodies)).1 = []) :
    programRecTysAdmittedV2 p = true := by
  unfold programRecTysAdmittedV2 recTysCoherentV2
  dsimp only
  rw [hWf, hNoRec]
  rfl

theorem bodyStaticAdmittedV2_of {p : Program} {body : Body}
    (hRec : programRecTysAdmittedV2 p = true)
    (hPW : Nat.beq p.pointerWidthBits 64 = true := by rfl)
    (hPV : Nat.beq p.mirProfileVersion 2 = true := by rfl)
    (hId : (!stringIsEmpty body.identity) = true := by rfl)
    (hNonExt : (!(body.isExternal || body.basicBlocks.isEmpty)) = true := by rfl)
    (hArgLt : Nat.blt body.argumentCount body.locals.length = true := by rfl)
    (hSto : storageAnnotationsInBounds body = true := by rfl)
    (hDiscr : discriminantTypesValidV2 body = true := by rfl)
    (hCast : castTypesValid body = true := by rfl)
    (hAct : assertConditionTypesValid body = true := by rfl)
    (hMix : (!bodyMixesRefsAndRawPtrsV2 body) = true := by rfl)
    (hFake : bodyFakeAddressOfValidV2 body = true := by rfl)
    (hNest : (!bodyHasNestedRefSignatureV2 body) = true := by rfl)
    (hLocs : body.locals.all isSupportedV2LocalTy = true := by rfl) :
    BodyStaticAdmittedV2 p body = true := by
  unfold BodyStaticAdmittedV2
  rw [hPW, hPV, hId, hNonExt, hArgLt, hSto, hDiscr, hCast, hAct, hMix, hFake, hNest, hLocs, hRec]
  rfl

/-! ## Scalar validity and arithmetic -/

theorem intWidth_beq_self (w : IntWidth) : IntWidth.beq w w = true := by
  cases w <;> rfl

theorem intWidthModulus_eq_pow (w : IntWidth) : intWidthModulus w = 2 ^ w.bitWidth := by
  cases w <;> rfl

theorem checkVal_uint {w : IntWidth} {bits : BitVec 128}
    (hT : truncateBits w bits = bits) :
    checkValV2 (.scalar ⟨w, false, bits⟩) (.int w false) = true :=
  checkVal_int_iff.mpr ⟨bits, rfl, hT⟩

theorem checkVal_list_cons {v : Val} {vs : List Val} {t : MirTy} {ts : List MirTy}
    (hv : checkValV2 v t = true) (hvs : checkValV2List vs ts = true) :
    checkValV2List (v :: vs) (t :: ts) = true := by
  unfold checkValV2List
  rw [hv, hvs]
  rfl

theorem checkVal_tuple2 {v0 v1 : Val} {t0 t1 : MirTy}
    (h0 : checkValV2 v0 t0 = true) (h1 : checkValV2 v1 t1 = true) :
    checkValV2 (.tuple [v0, v1]) (.tuple [t0, t1]) = true := by
  unfold checkValV2
  exact checkVal_list_cons h0 (checkVal_list_cons h1 rfl)

theorem checkVal_opt_none {t : MirTy} :
    checkValV2 (.optionVal none) (.option t) = true := rfl

theorem checkVal_opt_some_uint {w : IntWidth} {bits : BitVec 128}
    (hT : truncateBits w bits = bits) :
    checkValV2 (.optionVal (some (.scalar ⟨w, false, bits⟩))) (.option (.int w false)) = true := by
  unfold checkValV2
  exact checkVal_uint hT

theorem checkVal_discr0 :
    checkValV2 (.scalar ⟨.isize, true, BitVec.ofNat 128 0⟩) (.int .isize true) = true :=
  checkVal_int_iff.mpr ⟨BitVec.ofNat 128 0, rfl,
    truncateBits_ofNat_of_lt .isize (by rw [intWidthModulus_eq_pow]; decide)⟩

theorem checkVal_discr1 :
    checkValV2 (.scalar ⟨.isize, true, BitVec.ofNat 128 1⟩) (.int .isize true) = true :=
  checkVal_int_iff.mpr ⟨BitVec.ofNat 128 1, rfl,
    truncateBits_ofNat_of_lt .isize (by rw [intWidthModulus_eq_pow]; decide)⟩

theorem decode_uint {w : IntWidth} {bits : BitVec 128}
    (hT : truncateBits w bits = bits) :
    decodeScalar ⟨w, false, bits⟩ = Int.ofNat bits.toNat := by
  change Int.ofNat (truncateBits w bits).toNat = _
  rw [hT]

theorem toNat_lt_modulus {w : IntWidth} {bits : BitVec 128}
    (hT : truncateBits w bits = bits) :
    bits.toNat < intWidthModulus w := by
  rw [← hT, toNat_truncateBits, intWidthModulus_eq_pow]
  exact Nat.mod_lt _ (Nat.two_pow_pos _)

theorem toNat_lt_of_trunc {w : IntWidth} {bits : BitVec 128}
    (hT : truncateBits w bits = bits) :
    bits.toNat < 2 ^ w.bitWidth := by
  rw [← intWidthModulus_eq_pow]
  exact toNat_lt_modulus hT

theorem toNat_ofNat_lt128 {n : Nat} (h : n < 2 ^ 64) :
    (BitVec.ofNat 128 n).toNat = n := by
  change n % 2 ^ 128 = n
  exact Nat.mod_eq_of_lt (Nat.lt_trans h (by decide))

theorem trunc_ofNat_u64 {w : IntWidth} (hw : w.bitWidth = 64) {n : Nat}
    (h : n < 2 ^ 64) :
    truncateBits w (BitVec.ofNat 128 n) = BitVec.ofNat 128 n := by
  apply truncateBits_ofNat_of_lt
  rw [intWidthModulus_eq_pow, hw]
  exact h

theorem bvOfInt_ofNat (k : Nat) :
    bvOfInt 128 (Int.ofNat k) = BitVec.ofNat 128 k := by
  apply bitVec_eq_of_toNat_eq
  change Nat.mod (Nat.mod k (Nat.pow 2 128)) (2 ^ 128) = Nat.mod k (2 ^ 128)
  exact Nat.mod_mod k (2 ^ 128)

theorem truncateScalar_uint {w : IntWidth} {k : Nat} (h : k < 2 ^ w.bitWidth) :
    truncateScalar w false (Int.ofNat k) =
      .ok (⟨w, false, BitVec.ofNat 128 k⟩, false) := by
  have hMod : k < intWidthModulus w := by rw [intWidthModulus_eq_pow]; exact h
  unfold truncateScalar
  rw [ite_bool_false rfl]
  dsimp only
  rw [bvOfInt_ofNat, truncateBits_ofNat_of_lt w hMod, bne_self_eq_false]

theorem evalBinOp_cmp_uint {w : IntWidth} {a b : BitVec 128}
    (hA : truncateBits w a = a) (hB : truncateBits w b = b) :
    (evalBinOp .lt (.scalar ⟨w, false, a⟩) (.scalar ⟨w, false, b⟩) =
      .ok (Val.bool (decide (a.toNat < b.toNat)))) ∧
    (evalBinOp .le (.scalar ⟨w, false, a⟩) (.scalar ⟨w, false, b⟩) =
      .ok (Val.bool (decide (a.toNat ≤ b.toNat)))) ∧
    (evalBinOp .gt (.scalar ⟨w, false, a⟩) (.scalar ⟨w, false, b⟩) =
      .ok (Val.bool (decide (a.toNat > b.toNat)))) ∧
    (evalBinOp .ge (.scalar ⟨w, false, a⟩) (.scalar ⟨w, false, b⟩) =
      .ok (Val.bool (decide (a.toNat ≥ b.toNat)))) ∧
    (evalBinOp .eq (.scalar ⟨w, false, a⟩) (.scalar ⟨w, false, b⟩) =
      .ok (Val.bool (decide (a.toNat = b.toNat)))) := by
  refine ⟨?_, ?_, ?_, ?_, ?_⟩
  · unfold evalBinOp; dsimp only
    rw [intWidth_beq_self, decode_uint hA, decode_uint hB]
    change Except.ok (Val.bool (decide (Int.ofNat a.toNat < Int.ofNat b.toNat))) = _
    simp [Int.ofNat_lt]
  · unfold evalBinOp; dsimp only
    rw [intWidth_beq_self, decode_uint hA, decode_uint hB]
    change Except.ok (Val.bool (decide (Int.ofNat a.toNat ≤ Int.ofNat b.toNat))) = _
    simp [Int.ofNat_le]
  · unfold evalBinOp; dsimp only
    rw [intWidth_beq_self, decode_uint hA, decode_uint hB]
    change Except.ok (Val.bool (decide (Int.ofNat a.toNat > Int.ofNat b.toNat))) = _
    simp [Int.ofNat_lt]
  · unfold evalBinOp; dsimp only
    rw [intWidth_beq_self, decode_uint hA, decode_uint hB]
    change Except.ok (Val.bool (decide (Int.ofNat a.toNat ≥ Int.ofNat b.toNat))) = _
    simp [Int.ofNat_le]
  · unfold evalBinOp; dsimp only
    rw [intWidth_beq_self, decode_uint hA, decode_uint hB]
    change Except.ok (Val.bool (decide (Int.ofNat a.toNat = Int.ofNat b.toNat))) = _
    simp [Int.ofNat_inj]

theorem evalBinOp_subWithOverflow_uint64 {w : IntWidth} (hw : w.bitWidth = 64)
    {a b : BitVec 128} (hA : truncateBits w a = a) (hB : truncateBits w b = b)
    (hLe : b.toNat ≤ a.toNat) :
    evalBinOp .subWithOverflow (.scalar ⟨w, false, a⟩) (.scalar ⟨w, false, b⟩) =
      .ok (.tuple [.scalar ⟨w, false, BitVec.ofNat 128 (a.toNat - b.toNat)⟩, Val.bool false]) := by
  have hALt : a.toNat < 2 ^ 64 := by
    have := toNat_lt_of_trunc hA; rw [hw] at this; exact this
  have hW : a.toNat - b.toNat < 2 ^ w.bitWidth := by rw [hw]; omega
  have hSub : Int.ofNat a.toNat - Int.ofNat b.toNat = Int.ofNat (a.toNat - b.toNat) :=
    (Int.ofNat_sub hLe).symm
  have hNotNeg : ¬ (Int.ofNat (a.toNat - b.toNat) < 0) := fun h => nomatch h
  have hNotGe : ¬ (Int.ofNat (a.toNat - b.toNat) ≥ HPow.hPow (2 : Int) 128) := by
    intro h
    have h' : Int.ofNat (2 ^ 128) ≤ Int.ofNat (a.toNat - b.toNat) := h
    have := Int.ofNat_le.mp h'
    omega
  unfold evalBinOp evalArithOp
  dsimp only
  rw [intWidth_beq_self, decode_uint hA, decode_uint hB, hSub]
  rw [truncateScalar_uint hW, decide_eq_false hNotNeg, decide_eq_false hNotGe]
  rfl

def checkedSubOneVal (n : Nat) : Val :=
  if n = 0 then .optionVal none
  else .optionVal (some (.scalar ⟨.isize, false, BitVec.ofNat 128 (n - 1)⟩))

theorem checkVal_checkedSubOneVal {n : Nat} (hLt : n < 2 ^ 64) :
    checkValV2 (checkedSubOneVal n) (.option (.int .isize false)) = true := by
  unfold checkedSubOneVal
  split
  · rfl
  · exact checkVal_opt_some_uint (trunc_ofNat_u64 (w := .isize) rfl (by omega))

theorem execCoreCall_checkedSub_one_isize {m : MemoryState}
    {a : BitVec 128} (hA : truncateBits .isize a = a) :
    execCoreCallWithMemOutcome m (.numCheckedSub .isize false)
      [(.int .isize false, .scalar ⟨.isize, false, a⟩),
       (.int .isize false, .scalar ⟨.isize, false, truncateBits .isize (BitVec.ofNat 128 1)⟩)]
      (.option (.int .isize false)) =
      .ok (checkedSubOneVal a.toNat) m := by
  have hALt : a.toNat < 2 ^ 64 := toNat_lt_of_trunc hA
  unfold execCoreCallWithMemOutcome execCoreContractOpOutcome CoreCallOutcome.ofExcept
    execCoreContractOpInfallible execCheckedArith
  dsimp only
  rw [decode_uint hA]
  have hOne : decodeScalar ⟨.isize, false, truncateBits .isize (BitVec.ofNat 128 1)⟩ = Int.ofNat 1 :=
    rfl
  rw [hOne]
  unfold checkedSubOneVal
  by_cases h0 : a.toNat = 0
  · rw [h0, ite_eq_left rfl]
    change CoreCallOutcome.ofExcept
      (match truncateScalarWithHostOverflow .isize false (-1) with
       | .error k => .error k
       | .ok (resSv, ovf) =>
         if ovf then .ok (.optionVal none, m) else .ok (.optionVal (some (.scalar resSv)), m)) = _
    unfold truncateScalarWithHostOverflow truncateScalar intHostOverflow
    dsimp only
    rfl
  · rw [ite_eq_right h0]
    have hGe1 : 1 ≤ a.toNat := by omega
    have hSub : Int.ofNat a.toNat - Int.ofNat 1 = Int.ofNat (a.toNat - 1) :=
      (Int.ofNat_sub hGe1).symm
    have hW : a.toNat - 1 < 2 ^ IntWidth.isize.bitWidth := by
      change a.toNat - 1 < 2 ^ 64; omega
    have hNotNeg : ¬ (Int.ofNat (a.toNat - 1) < 0) := fun h => nomatch h
    have hNotGe : ¬ (Int.ofNat (a.toNat - 1) ≥ HPow.hPow (2 : Int) 128) := by
      intro h
      have h' : Int.ofNat (2 ^ 128) ≤ Int.ofNat (a.toNat - 1) := h
      have := Int.ofNat_le.mp h'
      omega
    rw [hSub]
    unfold truncateScalarWithHostOverflow intHostOverflow
    rw [truncateScalar_uint hW, decide_eq_false hNotNeg, decide_eq_false hNotGe]
    rfl

/-! ## Entry argument inversion helpers -/

theorem inv_scalar {v : Val} {w : IntWidth} (h : checkValV2 v (.int w false) = true) :
    ∃ bits : BitVec 128, v = .scalar ⟨w, false, bits⟩ ∧ truncateBits w bits = bits := by
  cases v with
  | scalar sv =>
    unfold checkValV2 at h
    exact checkVal_int_iff.mp h
  | optionVal o => cases o <;> cases h
  | boxPtr _ o => cases o <;> cases h
  | _ => cases h

theorem inv_option_usize {v : Val}
    (h : checkValV2 v (.option (.int .isize false)) = true) :
    v = .optionVal none ∨
    ∃ bits : BitVec 128,
      v = .optionVal (some (.scalar ⟨.isize, false, bits⟩)) ∧
      truncateBits .isize bits = bits := by
  cases v with
  | optionVal o =>
    cases o with
    | none => exact Or.inl rfl
    | some iv =>
      unfold checkValV2 at h
      let ⟨bits, hiv, hT⟩ := inv_scalar h
      subst hiv
      exact Or.inr ⟨bits, rfl, hT⟩
  | boxPtr _ o => cases o <;> cases h
  | _ => cases h

private theorem checkArgs_cons_inv {v : Val} {vs : List Val} {t : MirTy} {ts : List MirTy}
    (h : checkArgsMatchV2 (v :: vs) (t :: ts) = true) :
    checkValV2 v t = true ∧ checkArgsMatchV2 vs ts = true := by
  change (checkValV2 v t && checkArgsMatchV2 vs ts) = true at h
  exact Bool.and_eq_true _ _ |>.mp h

theorem checkArgs1 {args : List Val} {t0 : MirTy}
    (h : checkArgsMatchV2 args [t0] = true) :
    ∃ v0, args = [v0] ∧ checkValV2 v0 t0 = true :=
  checkArgsMatchV2_singleton_inv h

theorem checkArgs2 {args : List Val} {t0 t1 : MirTy}
    (h : checkArgsMatchV2 args [t0, t1] = true) :
    ∃ v0 v1, args = [v0, v1] ∧
      checkValV2 v0 t0 = true ∧ checkValV2 v1 t1 = true := by
  cases args with
  | nil => cases h
  | cons v0 r0 =>
    let ⟨h0, hr0⟩ := checkArgs_cons_inv h
    let ⟨v1, hr, h1⟩ := checkArgs1 hr0
    subst hr
    exact ⟨v0, v1, rfl, h0, h1⟩

theorem checkArgs3 {args : List Val} {t0 t1 t2 : MirTy}
    (h : checkArgsMatchV2 args [t0, t1, t2] = true) :
    ∃ v0 v1 v2, args = [v0, v1, v2] ∧
      checkValV2 v0 t0 = true ∧ checkValV2 v1 t1 = true ∧ checkValV2 v2 t2 = true := by
  cases args with
  | nil => cases h
  | cons v0 r0 =>
    let ⟨h0, hr0⟩ := checkArgs_cons_inv h
    let ⟨v1, v2, hr, h1, h2⟩ := checkArgs2 hr0
    subst hr
    exact ⟨v0, v1, v2, rfl, h0, h1, h2⟩

theorem checkArgs4 {args : List Val} {t0 t1 t2 t3 : MirTy}
    (h : checkArgsMatchV2 args [t0, t1, t2, t3] = true) :
    ∃ v0 v1 v2 v3, args = [v0, v1, v2, v3] ∧
      checkValV2 v0 t0 = true ∧ checkValV2 v1 t1 = true ∧
      checkValV2 v2 t2 = true ∧ checkValV2 v3 t3 = true := by
  cases args with
  | nil => cases h
  | cons v0 r0 =>
    let ⟨h0, hr0⟩ := checkArgs_cons_inv h
    let ⟨v1, v2, v3, hr, h1, h2, h3⟩ := checkArgs3 hr0
    subst hr
    exact ⟨v0, v1, v2, v3, rfl, h0, h1, h2, h3⟩

theorem checkArgs5 {args : List Val} {t0 t1 t2 t3 t4 : MirTy}
    (h : checkArgsMatchV2 args [t0, t1, t2, t3, t4] = true) :
    ∃ v0 v1 v2 v3 v4, args = [v0, v1, v2, v3, v4] ∧
      checkValV2 v0 t0 = true ∧ checkValV2 v1 t1 = true ∧
      checkValV2 v2 t2 = true ∧ checkValV2 v3 t3 = true ∧
      checkValV2 v4 t4 = true := by
  cases args with
  | nil => cases h
  | cons v0 r0 =>
    let ⟨h0, hr0⟩ := checkArgs_cons_inv h
    let ⟨v1, v2, v3, v4, hr, h1, h2, h3, h4⟩ := checkArgs4 hr0
    subst hr
    exact ⟨v0, v1, v2, v3, v4, rfl, h0, h1, h2, h3, h4⟩

/-! ## Compact RunsV2 stepping helpers -/

theorem step_live {p : Program} {body : Body} {bb : BasicBlock}
    {d b i lid : Nat} {ty : MirTy} {old : LocalSlot} {l l' : List LocalSlot}
    {cm : CallerMemory} {m : MemoryState} {post : TerminalOut → Prop}
    (hNext : RunsV2 p post (st d b (i + 1) l' cm m))
    (hBody : Trusted.MirSemantics.getElem? p.bodies d = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks b = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements i = some (.storageLive lid) := by rfl)
    (hTy : Trusted.MirSemantics.getElem? body.locals lid = some ty := by rfl)
    (hOld : Trusted.MirSemantics.getElem? l lid = some old := by rfl)
    (hSet : setElem? l lid (liveUninitSlot ty) = some l' := by rfl)
    (hFree : deallocateLocal m old = .ok m := by rfl) :
    RunsV2 p post (st d b i l cm m) :=
  runsV2_step (evalStepV2_storageLive hBody hBB hStmt hTy hOld hSet hFree) hNext

theorem step_dead {p : Program} {body : Body} {bb : BasicBlock}
    {d b i lid : Nat} {old : LocalSlot} {l l' : List LocalSlot}
    {cm : CallerMemory} {m : MemoryState} {post : TerminalOut → Prop}
    (hNext : RunsV2 p post (st d b (i + 1) l' cm m))
    (hBody : Trusted.MirSemantics.getElem? p.bodies d = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks b = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements i = some (.storageDead lid) := by rfl)
    (hNotRet : Nat.beq lid 0 = false := by rfl)
    (hOld : Trusted.MirSemantics.getElem? l lid = some old := by rfl)
    (hSet : setElem? l lid .dead = some l' := by rfl)
    (hFree : deallocateLocal m old = .ok m := by rfl) :
    RunsV2 p post (st d b i l cm m) :=
  runsV2_step (evalStepV2_storageDead hBody hBB hStmt hNotRet hOld hSet hFree) hNext

theorem step_nop {p : Program} {body : Body} {bb : BasicBlock}
    {d b i : Nat} {l : List LocalSlot}
    {cm : CallerMemory} {m : MemoryState} {post : TerminalOut → Prop}
    (hNext : RunsV2 p post (st d b (i + 1) l cm m))
    (hBody : Trusted.MirSemantics.getElem? p.bodies d = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks b = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements i = some .nop := by rfl) :
    RunsV2 p post (st d b i l cm m) :=
  runsV2_step (evalStepV2_nop hBody hBB hStmt) hNext

theorem step_goto {p : Program} {body : Body} {bb : BasicBlock}
    {d b i tgt : Nat} {l : List LocalSlot}
    {cm : CallerMemory} {m : MemoryState} {post : TerminalOut → Prop}
    (hNext : RunsV2 p post (st d tgt 0 l cm m))
    (hBody : Trusted.MirSemantics.getElem? p.bodies d = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks b = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements i = none := by rfl)
    (hEnd : Nat.beq i bb.statements.length = true := by rfl)
    (hTerm : bb.terminator = .goto tgt := by rfl) :
    RunsV2 p post (st d b i l cm m) :=
  runsV2_step (evalStepV2_goto hBody hBB hStmt hEnd hTerm) hNext

theorem writePlaceDestV2_imm {l l' : List LocalSlot} {m : MemoryState}
    {lid : LocalId} {ty : MirTy} {v : Val} {old : Option Val}
    (hChk : checkValV2 v ty = true)
    (hOld : Trusted.MirSemantics.getElem? l lid = some (LocalSlot.immediate old))
    (hSet : setElem? l lid (LocalSlot.immediate (some v)) = some l') :
    writePlaceDestV2 l m (.local lid) ty v = .ok (l', m) := by
  unfold writePlaceDestV2
  rw [ite_bool_false (by rw [hChk]; rfl)]
  dsimp only
  rw [hOld]
  dsimp only
  rw [hSet]

theorem step_assign_rfl {p : Program} {body : Body} {bb : BasicBlock}
    {d b i lid : Nat} {rv : Rvalue} {ty : MirTy} {v : Val}
    {l l1 l2 : List LocalSlot} {old : Option Val}
    {cm : CallerMemory} {m : MemoryState} {post : TerminalOut → Prop}
    (hChk : checkValV2 v ty = true)
    (hNext : RunsV2 p post (st d b (i + 1) l2 cm m))
    (hBody : Trusted.MirSemantics.getElem? p.bodies d = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks b = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements i = some (.assign ⟨lid, []⟩ rv) := by rfl)
    (hTy : placeStaticTyV2 body.locals ⟨lid, []⟩ = some ty := by rfl)
    (hRv : evalRvalueV2 body.locals l m ty rv = .ok (v, l1, m) := by rfl)
    (hOld : Trusted.MirSemantics.getElem? l1 lid = some (LocalSlot.immediate old) := by rfl)
    (hSet : setElem? l1 lid (LocalSlot.immediate (some v)) = some l2 := by rfl)
    (hHaz : checkAssignCopyHazardV2 body.locals l m (.local lid) ty rv = .ok () := by rfl) :
    RunsV2 p post (st d b i l cm m) :=
  runsV2_step
    (evalStepV2_assign_local hBody hBB hStmt hTy hRv
      (writePlaceDestV2_imm hChk hOld hSet) hHaz)
    hNext

theorem step_assign_binop {p : Program} {body : Body} {bb : BasicBlock}
    {d b i lid : Nat} {op : BinOp} {opL opR : Operand} {ty : MirTy}
    {vL vR res : Val} {l l1 l2 l3 : List LocalSlot} {old : Option Val}
    {cm : CallerMemory} {m : MemoryState} {post : TerminalOut → Prop}
    (hOp : evalBinOp op vL vR = .ok res)
    (hChk : checkValV2 res ty = true)
    (hNext : RunsV2 p post (st d b (i + 1) l3 cm m))
    (hBody : Trusted.MirSemantics.getElem? p.bodies d = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks b = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements i =
      some (.assign ⟨lid, []⟩ (.binaryOp op opL opR)) := by rfl)
    (hTy : placeStaticTyV2 body.locals ⟨lid, []⟩ = some ty := by rfl)
    (hNotOff : op ≠ .offset := by intro h; cases h)
    (hL : evalPrimitiveOperandV2 body.locals l m opL = .ok (vL, l1, m) := by rfl)
    (hR : evalPrimitiveOperandV2 body.locals l1 m opR = .ok (vR, l2, m) := by rfl)
    (hOld : Trusted.MirSemantics.getElem? l2 lid = some (LocalSlot.immediate old) := by rfl)
    (hSet : setElem? l2 lid (LocalSlot.immediate (some res)) = some l3 := by rfl)
    (hHaz : checkAssignCopyHazardV2 body.locals l m (.local lid) ty (.binaryOp op opL opR) =
      .ok () := by rfl) :
    RunsV2 p post (st d b i l cm m) := by
  have hRv : evalRvalueV2 body.locals l m ty (.binaryOp op opL opR) = .ok (res, l2, m) := by
    cases op with
    | offset => exact False.elim (hNotOff rfl)
    | _ =>
      unfold evalRvalueV2; dsimp only; rw [hL]; dsimp only; rw [hR]; dsimp only; rw [hOp]
  exact runsV2_step
    (evalStepV2_assign_local hBody hBB hStmt hTy hRv
      (writePlaceDestV2_imm hChk hOld hSet) hHaz)
    hNext

theorem step_assign_struct {p : Program} {body : Body} {bb : BasicBlock}
    {d b i lid : Nat} {lay : StructLayout} {fieldTys : List MirTy}
    {fields : List Operand} {typedVals : List (MirTy × Val)} {vals : List Val}
    {l l1 l2 : List LocalSlot} {old : Option Val}
    {cm : CallerMemory} {m : MemoryState} {post : TerminalOut → Prop}
    (hChkFields : checkValV2List vals fieldTys = true)
    (hNext : RunsV2 p post (st d b (i + 1) l2 cm m))
    (hBody : Trusted.MirSemantics.getElem? p.bodies d = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks b = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements i =
      some (.assign ⟨lid, []⟩ (.aggregateStruct (.struct_ lay fieldTys) fields)) := by rfl)
    (hTy : placeStaticTyV2 body.locals ⟨lid, []⟩ = some (.struct_ lay fieldTys) := by rfl)
    (hDstEq : MirTy.beq (.struct_ lay fieldTys) (.struct_ lay fieldTys) = true := by rfl)
    (hArgs : evalArgOperandsV2 body.locals l m fields = .ok (typedVals, l1, m) := by rfl)
    (hVals : argValues typedVals = vals := by rfl)
    (hMatch : typedArgsMatchV2 typedVals fieldTys = true := by rfl)
    (hOld : Trusted.MirSemantics.getElem? l1 lid = some (LocalSlot.immediate old) := by rfl)
    (hSet : setElem? l1 lid (LocalSlot.immediate (some (.tuple vals))) =
      some l2 := by rfl)
    (hHaz : checkAssignCopyHazardV2 body.locals l m (.local lid) (.struct_ lay fieldTys)
      (.aggregateStruct (.struct_ lay fieldTys) fields) = .ok () := by rfl) :
    RunsV2 p post (st d b i l cm m) := by
  subst hVals
  have hRv : evalRvalueV2 body.locals l m (.struct_ lay fieldTys)
      (.aggregateStruct (.struct_ lay fieldTys) fields) =
      .ok (.tuple (argValues typedVals), l1, m) := by
    unfold evalRvalueV2; dsimp only
    rw [ite_bool_false (by rw [hDstEq]; rfl), hArgs]
    dsimp only
    rw [ite_bool_false (by rw [hMatch, hChkFields]; rfl)]
  have hChk : checkValV2 (.tuple (argValues typedVals)) (.struct_ lay fieldTys) = true := by
    unfold checkValV2; exact hChkFields
  exact runsV2_step
    (evalStepV2_assign_local hBody hBB hStmt hTy hRv
      (writePlaceDestV2_imm hChk hOld hSet) hHaz)
    hNext

theorem step_switch_bool {p : Program} {body : Body} {bb : BasicBlock}
    {d b i discrLid tFalse tTrue : Nat} {cond : Bool} {l l1 : List LocalSlot}
    {cm : CallerMemory} {m : MemoryState} {post : TerminalOut → Prop}
    (hF : cond = false → RunsV2 p post (st d tFalse 0 l1 cm m))
    (hT : cond = true → RunsV2 p post (st d tTrue 0 l1 cm m))
    (hBody : Trusted.MirSemantics.getElem? p.bodies d = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks b = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements i = none := by rfl)
    (hEnd : Nat.beq i bb.statements.length = true := by rfl)
    (hTerm : bb.terminator = .switchInt (.move ⟨discrLid, []⟩)
      (.mk [(BitVec.ofNat 128 0, tFalse)] tTrue) := by rfl)
    (hTy : Trusted.MirSemantics.getElem? body.locals discrLid = some MirTy.bool := by rfl)
    (hSlot : Trusted.MirSemantics.getElem? l discrLid =
      some (LocalSlot.immediate (some (Val.bool cond))) := by rfl)
    (hSet : setElem? l discrLid (LocalSlot.immediate none) = some l1 := by rfl) :
    RunsV2 p post (st d b i l cm m) := by
  cases hC : cond with
  | false =>
    subst hC
    exact runsV2_step (evalStepV2_switchInt_bool hBody hBB hStmt hEnd hTerm
      (by unfold evalPrimitiveOperandV2 evalOperandToSlotV2 readPlaceV2; dsimp only; rw [hTy, hSlot]; dsimp only [liveUninitSlot]; rw [hSet]; rfl)
      rfl) (hF rfl)
  | true =>
    subst hC
    exact runsV2_step (evalStepV2_switchInt_bool hBody hBB hStmt hEnd hTerm
      (by unfold evalPrimitiveOperandV2 evalOperandToSlotV2 readPlaceV2; dsimp only; rw [hTy, hSlot]; dsimp only [liveUninitSlot]; rw [hSet]; rfl)
      rfl) (hT rfl)

theorem evalSwitchBranches_opt_none (tNone tSome tDef : BasicBlockId) :
    evalSwitchBranches .isize (BitVec.ofNat 128 0) tDef
      [(BitVec.ofNat 128 0, tNone), (BitVec.ofNat 128 1, tSome)] = .ok tNone := by
  have h0 : truncateBits .isize (BitVec.ofNat 128 0) = BitVec.ofNat 128 0 :=
    truncateBits_ofNat_of_lt .isize (by rw [intWidthModulus_eq_pow]; decide)
  unfold evalSwitchBranches
  rw [h0, bne_self_eq_false, beq_self_eq_true]
  rfl

theorem evalSwitchBranches_opt_some (tNone tSome tDef : BasicBlockId) :
    evalSwitchBranches .isize (BitVec.ofNat 128 1) tDef
      [(BitVec.ofNat 128 0, tNone), (BitVec.ofNat 128 1, tSome)] = .ok tSome := by
  have h0 : truncateBits .isize (BitVec.ofNat 128 0) = BitVec.ofNat 128 0 :=
    truncateBits_ofNat_of_lt .isize (by rw [intWidthModulus_eq_pow]; decide)
  have h1 : truncateBits .isize (BitVec.ofNat 128 1) = BitVec.ofNat 128 1 :=
    truncateBits_ofNat_of_lt .isize (by rw [intWidthModulus_eq_pow]; decide)
  have hNe : (BitVec.ofNat 128 1 == BitVec.ofNat 128 0) = false := by decide
  unfold evalSwitchBranches
  rw [h0, h1, bne_self_eq_false, hNe, ite_bool_false rfl, ite_bool_false rfl]
  unfold evalSwitchBranches
  rw [h1, bne_self_eq_false, beq_self_eq_true]
  rfl

theorem step_switch_opt_none {p : Program} {body : Body} {bb : BasicBlock}
    {d b i tNone tSome tDef : Nat} {discr : Operand}
    {l l1 : List LocalSlot}
    {cm : CallerMemory} {m : MemoryState} {post : TerminalOut → Prop}
    (hNext : RunsV2 p post (st d tNone 0 l1 cm m))
    (hBody : Trusted.MirSemantics.getElem? p.bodies d = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks b = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements i = none := by rfl)
    (hEnd : Nat.beq i bb.statements.length = true := by rfl)
    (hTerm : bb.terminator = .switchInt discr
      (.mk [(BitVec.ofNat 128 0, tNone), (BitVec.ofNat 128 1, tSome)] tDef) := by rfl)
    (hEval : evalPrimitiveOperandV2 body.locals l m discr =
      .ok (.scalar ⟨.isize, true, BitVec.ofNat 128 0⟩, l1, m) := by rfl) :
    RunsV2 p post (st d b i l cm m) := by
  have hStep : evalStepV2 p (st d b i l cm m) = .step (st d tNone 0 l1 cm m) := by
    rw [evalStepV2_term hBody hBB hStmt hEnd (by rw [hTerm]; rfl)]
    unfold evalTerminatorV2
    rw [hTerm]; dsimp only; rw [hEval]; dsimp only
    rw [evalSwitchBranches_opt_none]
    rfl
  exact runsV2_step hStep hNext

theorem step_switch_opt_some {p : Program} {body : Body} {bb : BasicBlock}
    {d b i tNone tSome tDef : Nat} {discr : Operand}
    {l l1 : List LocalSlot}
    {cm : CallerMemory} {m : MemoryState} {post : TerminalOut → Prop}
    (hNext : RunsV2 p post (st d tSome 0 l1 cm m))
    (hBody : Trusted.MirSemantics.getElem? p.bodies d = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks b = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements i = none := by rfl)
    (hEnd : Nat.beq i bb.statements.length = true := by rfl)
    (hTerm : bb.terminator = .switchInt discr
      (.mk [(BitVec.ofNat 128 0, tNone), (BitVec.ofNat 128 1, tSome)] tDef) := by rfl)
    (hEval : evalPrimitiveOperandV2 body.locals l m discr =
      .ok (.scalar ⟨.isize, true, BitVec.ofNat 128 1⟩, l1, m) := by rfl) :
    RunsV2 p post (st d b i l cm m) := by
  have hStep : evalStepV2 p (st d b i l cm m) = .step (st d tSome 0 l1 cm m) := by
    rw [evalStepV2_term hBody hBB hStmt hEnd (by rw [hTerm]; rfl)]
    unfold evalTerminatorV2
    rw [hTerm]; dsimp only; rw [hEval]; dsimp only
    rw [evalSwitchBranches_opt_some]
    rfl
  exact runsV2_step hStep hNext

theorem step_assert_ok {p : Program} {body : Body} {bb : BasicBlock}
    {d b i lid tgt : Nat} {ak : AssertKind} {uw : UnwindAction}
    {l l1 : List LocalSlot} {cm : CallerMemory} {m : MemoryState}
    {post : TerminalOut → Prop}
    (hNext : RunsV2 p post (st d tgt 0 l1 cm m))
    (hBody : Trusted.MirSemantics.getElem? p.bodies d = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks b = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements i = none := by rfl)
    (hEnd : Nat.beq i bb.statements.length = true := by rfl)
    (hTerm : bb.terminator = .assert (.move ⟨lid, [.field 1 MirTy.bool]⟩) false ak tgt uw := by rfl)
    (hEval : evalPrimitiveOperandV2 body.locals l m (.move ⟨lid, [.field 1 MirTy.bool]⟩) =
      .ok (Val.bool false, l1, m) := by rfl) :
    RunsV2 p post (st d b i l cm m) :=
  runsV2_step (evalStepV2_assert_bool_ok hBody hBB hStmt hEnd hTerm hEval) hNext

theorem step_checkedSub_one_isize {p : Program} {body : Body} {bb : BasicBlock}
    {d b i dst tgt aLid : Nat} {uw : UnwindAction} {aBits : BitVec 128}
    {l l1 l2 : List LocalSlot} {old : Option Val}
    {cm : CallerMemory} {m : MemoryState} {post : TerminalOut → Prop}
    (hA : truncateBits .isize aBits = aBits)
    (hNext : RunsV2 p post (st d tgt 0 l2 cm m))
    (hBody : Trusted.MirSemantics.getElem? p.bodies d = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks b = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements i = none := by rfl)
    (hEnd : Nat.beq i bb.statements.length = true := by rfl)
    (hTerm : bb.terminator = .coreCall (.numCheckedSub .isize false)
      [.move ⟨aLid, []⟩,
       .constant (.mk (.int .isize false) (.scalar (BitVec.ofNat 128 1)))]
      ⟨dst, []⟩ (some tgt) uw := by rfl)
    (hDstTy : Trusted.MirSemantics.getElem? body.locals dst =
      some (.option (.int .isize false)) := by rfl)
    (hArgs : evalArgOperandsV2 body.locals l m
      [.move ⟨aLid, []⟩,
       .constant (.mk (.int .isize false) (.scalar (BitVec.ofNat 128 1)))] =
      .ok ([(.int .isize false, .scalar ⟨.isize, false, aBits⟩),
            (.int .isize false, .scalar ⟨.isize, false,
              truncateBits .isize (BitVec.ofNat 128 1)⟩)], l1, m) := by rfl)
    (hOld : Trusted.MirSemantics.getElem? l1 dst = some (LocalSlot.immediate old) := by rfl)
    (hSet : setElem? l1 dst (LocalSlot.immediate (some (checkedSubOneVal aBits.toNat))) =
      some l2 := by rfl) :
    RunsV2 p post (st d b i l cm m) := by
  have hALt : aBits.toNat < 2 ^ 64 := toNat_lt_of_trunc hA
  have hWr : writePlaceV2 body.locals l1 m ⟨dst, []⟩ (.option (.int .isize false))
      (checkedSubOneVal aBits.toNat) = .ok (l2, m) := by
    unfold writePlaceV2 resolvePlaceDestV2
    exact writePlaceDestV2_imm (checkVal_checkedSubOneVal hALt) hOld hSet
  have hStep := evalStepV2_coreCall_contract_ok (callers := [])
    (f := frameV2 d b i l) (cm := cm)
    (by unfold activeFrameBody; exact hBody)
    hBB hStmt hEnd hTerm rfl hDstTy hArgs
    (execCoreCall_checkedSub_one_isize hA)
    hWr
    (by rfl)
  exact runsV2_step hStep hNext

theorem step_ret_entry {p : Program} {body : Body} {bb : BasicBlock}
    {d b i : Nat} {l : List LocalSlot} {cm : CallerMemory}
    {retTy : MirTy} {retVal : Val} {post : TerminalOut → Prop}
    (hCM : validCallerMemory cm = true)
    (hPost : post (.returned ⟨retVal, cm⟩))
    (hBody : Trusted.MirSemantics.getElem? p.bodies d = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks b = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements i = none := by rfl)
    (hEnd : Nat.beq i bb.statements.length = true := by rfl)
    (hTerm : bb.terminator = .return_ := by rfl)
    (hCleanup : bb.cleanup = false := by rfl)
    (hRetTy : Trusted.MirSemantics.getElem? body.locals 0 = some retTy := by rfl)
    (hRetSlot : Trusted.MirSemantics.getElem? l 0 =
      some (LocalSlot.immediate (some retVal)) := by rfl)
    (hStay : refsStayInCallerMem cm retTy retVal = true := by rfl)
    (hValid : refsValidInMem (entryMemoryWithCaller cm) retTy retVal = true := by rfl)
    (hDisj : spansPairwiseDisjoint
      (valueAccessSpans (entryMemoryWithCaller cm) retTy retVal) = true := by rfl)
    (hNoRaw : tyHasRawPtrV2 retTy = false := by rfl) :
    RunsV2 p post (st d b i l cm (entryMemoryWithCaller cm)) :=
  runsV2_done
    (evalStepV2_return_entry_ok hCM hBody hBB hStmt hEnd hTerm hCleanup
      hRetTy hRetSlot hStay hValid hDisj hNoRaw)
    hPost

theorem wf_ndiv_beh_of_runsV2 {p : Program} {q : Query} {s₀ : State}
    {post : TerminalOut → Prop}
    (hInit : initStateV2 p q = .ok s₀)
    (hRuns : RunsV2 p post s₀) :
    WellFormedV2 p q ∧ ¬ DivergesV2 p q ∧ ∃ o : TerminalOut, BehaviorV2 p q o ∧ post o := by
  let ⟨fuel, hExec⟩ := hRuns
  have hNDiv : ¬ DivergesV2 p q := by
    intro hDiv
    let ⟨s₀', hInit', trace, hTr0, hSteps⟩ := hDiv
    rw [hInit] at hInit'
    cases hInit'
    rw [← hTr0] at hExec
    exact not_infinite_trace_of_execOutcomeStateV2 trace hExec hSteps
  have hWf : WellFormedV2 p q := by
    refine ⟨⟨s₀, hInit, fun _ _ => ⟨0, rfl⟩⟩, ?_⟩
    intro k hFault
    unfold ReachesResultV2 at hFault
    rw [hInit] at hFault
    let ⟨s, hReach, c, hc, hEval⟩ := hFault
    let ⟨fuel', hE'⟩ := execOutcomeStateV2_of_reaches hExec hReach
    cases fuel' with
    | zero => exact False.elim hE'
    | succ f' =>
      have hEval' : evalStepV2 p s = .fault k := hEval
      change (match evalStepV2 p s with
        | .step st' => execOutcomeStateV2 p post (fun _ => False) f' st'
        | .done o => post o
        | .fault _ => False) at hE'
      rw [hEval'] at hE'
      exact hE'
  let ⟨sEnd, res, hReach, hTerm, hRes⟩ := exists_terminal_of_execOutcomeStateV2 hExec
  cases res with
  | step _ => exact False.elim hRes
  | fault _ => exact False.elim hRes
  | done o =>
    refine ⟨hWf, hNDiv, o, ?_, hRes⟩
    unfold BehaviorV2 ReachesResultV2
    rw [hInit]
    exact ⟨sEnd, hReach, hTerm⟩

/-! ## Caller-polymorphic stepping helpers (for executing intra-crate callee `body_0`) -/

theorem step_live_c {p : Program} {body : Body} {bb : BasicBlock}
    {f : FrameState} {callers : List FrameState}
    {lid : Nat} {ty : MirTy} {old : LocalSlot} {l' : List LocalSlot}
    {cm : CallerMemory} {m : MemoryState} {post : TerminalOut → Prop}
    (hNext : RunsV2 p post
      (stackStateV2 ({ f with stmtIdx := f.stmtIdx + 1, locals := l' } :: callers) cm m))
    (hBody : activeFrameBody p f = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks f.blockIdx = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements f.stmtIdx = some (.storageLive lid) := by rfl)
    (hTy : Trusted.MirSemantics.getElem? body.locals lid = some ty := by rfl)
    (hOld : Trusted.MirSemantics.getElem? f.locals lid = some old := by rfl)
    (hSet : setElem? f.locals lid (liveUninitSlot ty) = some l' := by rfl)
    (hFree : deallocateLocal m old = .ok m := by rfl) :
    RunsV2 p post (stackStateV2 (f :: callers) cm m) := by
  have hEv : evalStatementV2 body f m cm (.storageLive lid) =
      .step (stateV2 { f with stmtIdx := f.stmtIdx + 1, locals := l' } cm m) := by
    unfold evalStatementV2; dsimp only; rw [hTy, hOld]; dsimp only; rw [hFree]; dsimp only; rw [hSet]
  exact runsV2_step (evalStepV2_stmt_callers hBody hBB hStmt hEv) hNext

theorem step_dead_c {p : Program} {body : Body} {bb : BasicBlock}
    {f : FrameState} {callers : List FrameState}
    {lid : Nat} {old : LocalSlot} {l' : List LocalSlot}
    {cm : CallerMemory} {m : MemoryState} {post : TerminalOut → Prop}
    (hNext : RunsV2 p post
      (stackStateV2 ({ f with stmtIdx := f.stmtIdx + 1, locals := l' } :: callers) cm m))
    (hBody : activeFrameBody p f = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks f.blockIdx = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements f.stmtIdx = some (.storageDead lid) := by rfl)
    (hNotRet : Nat.beq lid 0 = false := by rfl)
    (hOld : Trusted.MirSemantics.getElem? f.locals lid = some old := by rfl)
    (hSet : setElem? f.locals lid .dead = some l' := by rfl)
    (hFree : deallocateLocal m old = .ok m := by rfl) :
    RunsV2 p post (stackStateV2 (f :: callers) cm m) := by
  have hEv : evalStatementV2 body f m cm (.storageDead lid) =
      .step (stateV2 { f with stmtIdx := f.stmtIdx + 1, locals := l' } cm m) := by
    unfold evalStatementV2; dsimp only; rw [ite_bool_false hNotRet, hOld]; dsimp only; rw [hFree]; dsimp only; rw [hSet]
  exact runsV2_step (evalStepV2_stmt_callers hBody hBB hStmt hEv) hNext

theorem step_assign_rfl_c {p : Program} {body : Body} {bb : BasicBlock}
    {f : FrameState} {callers : List FrameState}
    {lid : Nat} {rv : Rvalue} {ty : MirTy} {v : Val}
    {l1 l2 : List LocalSlot} {old : Option Val}
    {cm : CallerMemory} {m : MemoryState} {post : TerminalOut → Prop}
    (hChk : checkValV2 v ty = true)
    (hNext : RunsV2 p post
      (stackStateV2 ({ f with stmtIdx := f.stmtIdx + 1, locals := l2 } :: callers) cm m))
    (hBody : activeFrameBody p f = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks f.blockIdx = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements f.stmtIdx = some (.assign ⟨lid, []⟩ rv) := by rfl)
    (hTy : placeStaticTyV2 body.locals ⟨lid, []⟩ = some ty := by rfl)
    (hRv : evalRvalueV2 body.locals f.locals m ty rv = .ok (v, l1, m) := by rfl)
    (hOld : Trusted.MirSemantics.getElem? l1 lid = some (LocalSlot.immediate old) := by rfl)
    (hSet : setElem? l1 lid (LocalSlot.immediate (some v)) = some l2 := by rfl)
    (hHaz : checkAssignCopyHazardV2 body.locals f.locals m (.local lid) ty rv = .ok () := by rfl) :
    RunsV2 p post (stackStateV2 (f :: callers) cm m) :=
  runsV2_step
    (evalStepV2_assign_local_callers hBody hBB hStmt hTy hRv
      (writePlaceDestV2_imm hChk hOld hSet) hHaz)
    hNext

theorem step_assign_binop_c {p : Program} {body : Body} {bb : BasicBlock}
    {f : FrameState} {callers : List FrameState}
    {lid : Nat} {op : BinOp} {opL opR : Operand} {ty : MirTy}
    {vL vR res : Val} {l1 l2 l3 : List LocalSlot} {old : Option Val}
    {cm : CallerMemory} {m : MemoryState} {post : TerminalOut → Prop}
    (hOp : evalBinOp op vL vR = .ok res)
    (hChk : checkValV2 res ty = true)
    (hNext : RunsV2 p post
      (stackStateV2 ({ f with stmtIdx := f.stmtIdx + 1, locals := l3 } :: callers) cm m))
    (hBody : activeFrameBody p f = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks f.blockIdx = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements f.stmtIdx =
      some (.assign ⟨lid, []⟩ (.binaryOp op opL opR)) := by rfl)
    (hTy : placeStaticTyV2 body.locals ⟨lid, []⟩ = some ty := by rfl)
    (hNotOff : op ≠ .offset := by intro h; cases h)
    (hL : evalPrimitiveOperandV2 body.locals f.locals m opL = .ok (vL, l1, m) := by rfl)
    (hR : evalPrimitiveOperandV2 body.locals l1 m opR = .ok (vR, l2, m) := by rfl)
    (hOld : Trusted.MirSemantics.getElem? l2 lid = some (LocalSlot.immediate old) := by rfl)
    (hSet : setElem? l2 lid (LocalSlot.immediate (some res)) = some l3 := by rfl)
    (hHaz : checkAssignCopyHazardV2 body.locals f.locals m (.local lid) ty (.binaryOp op opL opR) =
      .ok () := by rfl) :
    RunsV2 p post (stackStateV2 (f :: callers) cm m) := by
  have hRv : evalRvalueV2 body.locals f.locals m ty (.binaryOp op opL opR) = .ok (res, l2, m) := by
    cases op with
    | offset => exact False.elim (hNotOff rfl)
    | _ =>
      unfold evalRvalueV2; dsimp only; rw [hL]; dsimp only; rw [hR]; dsimp only; rw [hOp]
  exact runsV2_step
    (evalStepV2_assign_local_callers hBody hBB hStmt hTy hRv
      (writePlaceDestV2_imm hChk hOld hSet) hHaz)
    hNext

theorem step_goto_c {p : Program} {body : Body} {bb : BasicBlock}
    {f : FrameState} {callers : List FrameState} {tgt : Nat}
    {cm : CallerMemory} {m : MemoryState} {post : TerminalOut → Prop}
    (hNext : RunsV2 p post
      (stackStateV2 ({ f with blockIdx := tgt, stmtIdx := 0 } :: callers) cm m))
    (hBody : activeFrameBody p f = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks f.blockIdx = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements f.stmtIdx = none := by rfl)
    (hEnd : Nat.beq f.stmtIdx bb.statements.length = true := by rfl)
    (hTerm : bb.terminator = .goto tgt := by rfl) :
    RunsV2 p post (stackStateV2 (f :: callers) cm m) := by
  have hEv : evalTerminatorV2 body bb f m cm p.panicStrategy p.hasLocalPanicHandler p.overflowChecks =
      .step (stateV2 { f with blockIdx := tgt, stmtIdx := 0 } cm m) := by
    unfold evalTerminatorV2; rw [hTerm]; rfl
  exact runsV2_step (evalStepV2_term_callers hBody hBB hStmt hEnd (.inl ⟨tgt, hTerm⟩) hEv) hNext

theorem step_switch_bool_c {p : Program} {body : Body} {bb : BasicBlock}
    {f : FrameState} {callers : List FrameState}
    {discrLid tFalse tTrue : Nat} {cond : Bool} {l1 : List LocalSlot}
    {cm : CallerMemory} {m : MemoryState} {post : TerminalOut → Prop}
    (hF : cond = false → RunsV2 p post
      (stackStateV2 ({ f with blockIdx := tFalse, stmtIdx := 0, locals := l1 } :: callers) cm m))
    (hT : cond = true → RunsV2 p post
      (stackStateV2 ({ f with blockIdx := tTrue, stmtIdx := 0, locals := l1 } :: callers) cm m))
    (hBody : activeFrameBody p f = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks f.blockIdx = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements f.stmtIdx = none := by rfl)
    (hEnd : Nat.beq f.stmtIdx bb.statements.length = true := by rfl)
    (hTerm : bb.terminator = .switchInt (.move ⟨discrLid, []⟩)
      (.mk [(BitVec.ofNat 128 0, tFalse)] tTrue) := by rfl)
    (hTy : Trusted.MirSemantics.getElem? body.locals discrLid = some MirTy.bool := by rfl)
    (hSlot : Trusted.MirSemantics.getElem? f.locals discrLid =
      some (LocalSlot.immediate (some (Val.bool cond))) := by rfl)
    (hSet : setElem? f.locals discrLid (LocalSlot.immediate none) = some l1 := by rfl) :
    RunsV2 p post (stackStateV2 (f :: callers) cm m) := by
  have hPrim : evalPrimitiveOperandV2 body.locals f.locals m (.move ⟨discrLid, []⟩) =
      .ok (.bool cond, l1, m) := by
    unfold evalPrimitiveOperandV2 evalOperandToSlotV2 readPlaceV2
    dsimp only; rw [hTy, hSlot]; dsimp only [liveUninitSlot]; rw [hSet]; rfl
  cases hC : cond with
  | false =>
    subst hC
    have hEv : evalTerminatorV2 body bb f m cm p.panicStrategy p.hasLocalPanicHandler p.overflowChecks =
        .step (stateV2 { f with blockIdx := tFalse, stmtIdx := 0, locals := l1 } cm m) := by
      unfold evalTerminatorV2; rw [hTerm]; dsimp only; rw [hPrim]; rfl
    exact runsV2_step (evalStepV2_term_callers hBody hBB hStmt hEnd (.inr ⟨_, _, hTerm⟩) hEv) (hF rfl)
  | true =>
    subst hC
    have hEv : evalTerminatorV2 body bb f m cm p.panicStrategy p.hasLocalPanicHandler p.overflowChecks =
        .step (stateV2 { f with blockIdx := tTrue, stmtIdx := 0, locals := l1 } cm m) := by
      unfold evalTerminatorV2; rw [hTerm]; dsimp only; rw [hPrim]; rfl
    exact runsV2_step (evalStepV2_term_callers hBody hBB hStmt hEnd (.inr ⟨_, _, hTerm⟩) hEv) (hT rfl)

end StepLemmas
