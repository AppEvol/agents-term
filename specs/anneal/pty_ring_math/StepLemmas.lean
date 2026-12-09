prelude
import Init.Data.BitVec.Lemmas
import Init.Data.Nat.Lemmas
import Init.Data.List.Lemmas
import Init.Omega
import Anneal.MirWp
import Anneal.MirWp.V2StepShield
import Anneal.MirSymExec.V2

/-! Reusable Profile v2 stepping and unsigned scalar arithmetic lemmas for
`daemon/src/pty/ring_math.rs`. -/

namespace StepLemmas

open Trusted.MirAst Trusted.MirSemantics Anneal.MirWp Anneal.MirSymExec.V2

abbrev u16 (bits : BitVec 128) : Val := .scalar ⟨.i16, false, bits⟩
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

def u64MaxNat : Nat := 18446744073709551615

/-! ## Scalar validity and arithmetic -/

theorem intWidth_beq_self (w : IntWidth) : IntWidth.beq w w = true := by
  cases w <;> rfl

theorem intWidthModulus_eq_pow (w : IntWidth) : intWidthModulus w = 2 ^ w.bitWidth := by
  cases w <;> rfl

theorem checkVal_uint {w : IntWidth} {bits : BitVec 128}
    (hT : truncateBits w bits = bits) :
    checkValV2 (.scalar ⟨w, false, bits⟩) (.int w false) = true :=
  checkVal_int_iff.mpr ⟨bits, rfl, hT⟩

theorem checkVal_bool (b : Bool) : checkValV2 (.bool b) .bool = true := rfl

theorem checkVal_list_nil : checkValV2List [] [] = true := rfl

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

theorem checkVal_ofNat_u64 {w : IntWidth} (hw : w.bitWidth = 64) {n : Nat}
    (h : n < 2 ^ 64) :
    checkValV2 (.scalar ⟨w, false, BitVec.ofNat 128 n⟩) (.int w false) = true :=
  checkVal_uint (trunc_ofNat_u64 hw h)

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

theorem evalBinOp_addWithOverflow_uint64 {w : IntWidth} (hw : w.bitWidth = 64)
    {a b : BitVec 128} (hA : truncateBits w a = a) (hB : truncateBits w b = b)
    (hLt : a.toNat + b.toNat < 2 ^ 64) :
    evalBinOp .addWithOverflow (.scalar ⟨w, false, a⟩) (.scalar ⟨w, false, b⟩) =
      .ok (.tuple [.scalar ⟨w, false, BitVec.ofNat 128 (a.toNat + b.toNat)⟩, Val.bool false]) := by
  have hW : a.toNat + b.toNat < 2 ^ w.bitWidth := by rw [hw]; exact hLt
  have hNotNeg : ¬ (Int.ofNat (a.toNat + b.toNat) < 0) := fun h => nomatch h
  have hNotGe : ¬ (Int.ofNat (a.toNat + b.toNat) ≥ HPow.hPow (2 : Int) 128) := by
    intro h
    have h' : Int.ofNat (2 ^ 128) ≤ Int.ofNat (a.toNat + b.toNat) := h
    have := Int.ofNat_le.mp h'
    omega
  have hAdd : Int.ofNat a.toNat + Int.ofNat b.toNat = Int.ofNat (a.toNat + b.toNat) := rfl
  unfold evalBinOp evalArithOp
  dsimp only
  rw [intWidth_beq_self, decode_uint hA, decode_uint hB, hAdd]
  rw [truncateScalar_uint hW, decide_eq_false hNotNeg, decide_eq_false hNotGe]
  rfl

theorem evalBinOp_subWithOverflow_uint64 {w : IntWidth} (hw : w.bitWidth = 64)
    {a b : BitVec 128} (hA : truncateBits w a = a) (hB : truncateBits w b = b)
    (hLe : b.toNat ≤ a.toNat) :
    evalBinOp .subWithOverflow (.scalar ⟨w, false, a⟩) (.scalar ⟨w, false, b⟩) =
      .ok (.tuple [.scalar ⟨w, false, BitVec.ofNat 128 (a.toNat - b.toNat)⟩, Val.bool false]) := by
  have hALt : a.toNat < 2 ^ 64 := by
    have := toNat_lt_of_trunc hA; rw [hw] at this; exact this
  have hW : a.toNat - b.toNat < 2 ^ w.bitWidth := by rw [hw]; omega
  have hSub : Int.ofNat a.toNat - Int.ofNat b.toNat = Int.ofNat (a.toNat - b.toNat) := by
    exact (Int.ofNat_sub hLe).symm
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

theorem evalIntToIntCast_u64_pair {w1 w2 : IntWidth} (h1 : w1.bitWidth = 64)
    (h2 : w2.bitWidth = 64) {bits : BitVec 128} (hT : truncateBits w1 bits = bits) :
    evalIntToIntCast (.scalar ⟨w1, false, bits⟩) (.int w2 false) =
      .ok (.scalar ⟨w2, false, bits⟩) := by
  have hLt : bits.toNat < 2 ^ 64 := by
    have := toNat_lt_of_trunc hT; rw [h1] at this; exact this
  have hT2 : truncateBits w2 bits = bits := by
    apply bitVec_eq_of_toNat_eq
    rw [toNat_truncateBits, intWidthModulus_eq_pow, h2]
    exact Nat.mod_eq_of_lt hLt
  unfold evalIntToIntCast intLikeBits
  dsimp only
  rw [ite_bool_false rfl]
  dsimp only
  have hEq : BitVec.ofNat 128 (truncateBits w1 bits).toNat = bits := by
    rw [hT]
    apply bitVec_eq_of_toNat_eq
    exact Nat.mod_eq_of_lt (Nat.lt_trans hLt (by decide))
  rw [hEq, hT2]

theorem truncateScalar_uint64_ovf {w : IntWidth} (hw : w.bitWidth = 64)
    {k : Nat} (hGe : 2 ^ 64 ≤ k) (hLt128 : k < 2 ^ 128) :
    ∃ sv, truncateScalar w false (Int.ofNat k) = .ok (sv, true) := by
  have hMod : intWidthModulus w = 2 ^ 64 := by rw [intWidthModulus_eq_pow, hw]
  unfold truncateScalar
  rw [ite_bool_false rfl]
  dsimp only
  rw [bvOfInt_ofNat]
  refine ⟨⟨w, false, truncateBits w (BitVec.ofNat 128 k)⟩, ?_⟩
  have hNe : truncateBits w (BitVec.ofNat 128 k) ≠ BitVec.ofNat 128 k := by
    intro hEq
    have h1 : (truncateBits w (BitVec.ofNat 128 k)).toNat = (BitVec.ofNat 128 k).toNat :=
      congrArg BitVec.toNat hEq
    rw [toNat_truncateBits, hMod] at h1
    have h2 : (BitVec.ofNat 128 k).toNat = k := Nat.mod_eq_of_lt hLt128
    rw [h2] at h1
    have h3 : k % 2 ^ 64 < 2 ^ 64 := Nat.mod_lt k (by decide)
    change k % 2 ^ 64 = k at h1
    omega
  have hBne : (truncateBits w (BitVec.ofNat 128 k) != BitVec.ofNat 128 k) = true := by
    cases hB : (truncateBits w (BitVec.ofNat 128 k) == BitVec.ofNat 128 k) with
    | false => simp [bne, hB]
    | true => exact False.elim (hNe (eq_of_beq hB))
  rw [hBne]

theorem saturateScalar_uint64 {w : IntWidth} (hw : w.bitWidth = 64)
    {a b : BitVec 128} (hA : truncateBits w a = a) (hB : truncateBits w b = b) :
    saturateScalar w false (decodeScalar ⟨w, false, a⟩ + decodeScalar ⟨w, false, b⟩) =
      .ok ⟨w, false, BitVec.ofNat 128
        (if a.toNat + b.toNat ≤ u64MaxNat then a.toNat + b.toNat else u64MaxNat)⟩ := by
  have hALt : a.toNat < 2 ^ 64 := by have := toNat_lt_of_trunc hA; rw [hw] at this; exact this
  have hBLt : b.toNat < 2 ^ 64 := by have := toNat_lt_of_trunc hB; rw [hw] at this; exact this
  rw [decode_uint hA, decode_uint hB]
  change saturateScalar w false (Int.ofNat (a.toNat + b.toNat)) = _
  unfold saturateScalar truncateScalarWithHostOverflow intHostOverflow
  have hNotNeg : ¬ (Int.ofNat (a.toNat + b.toNat) < 0) := fun h => nomatch h
  have hNotGe : ¬ (Int.ofNat (a.toNat + b.toNat) ≥ HPow.hPow (2 : Int) 128) := by
    intro h
    have h' : Int.ofNat (2 ^ 128) ≤ Int.ofNat (a.toNat + b.toNat) := h
    have := Int.ofNat_le.mp h'
    omega
  by_cases hLe : a.toNat + b.toNat ≤ u64MaxNat
  · have hW : a.toNat + b.toNat < 2 ^ w.bitWidth := by
      rw [hw]; unfold u64MaxNat at hLe; omega
    rw [truncateScalar_uint hW, ite_eq_left hLe]
    dsimp only
    rw [decide_eq_false hNotNeg, decide_eq_false hNotGe]
    rfl
  · have hGe64 : 2 ^ 64 ≤ a.toNat + b.toNat := by unfold u64MaxNat at hLe; omega
    have hLt128 : a.toNat + b.toNat < 2 ^ 128 := by omega
    let ⟨sv, hTrunc⟩ := truncateScalar_uint64_ovf hw hGe64 hLt128
    rw [hTrunc, ite_eq_right hLe]
    dsimp only
    rw [Bool.or_true, decide_eq_false hNotNeg]
    have hMax : truncateBits w (bvOfInt 128 (unsignedMaxInt w)) =
        BitVec.ofNat 128 u64MaxNat := by
      cases w with
      | i64 => decide
      | isize => decide
      | _ => cases hw
    change Except.ok (ScalarVal.mk w false (truncateBits w (bvOfInt 128 (unsignedMaxInt w)))) = _
    rw [hMax]

theorem execCoreCall_satAdd_uint64 {m : MemoryState} {w : IntWidth} (hw : w.bitWidth = 64)
    {a b : BitVec 128} (hA : truncateBits w a = a) (hB : truncateBits w b = b) :
    execCoreCallWithMemOutcome m (.numSaturatingAdd w false)
      [(.int w false, .scalar ⟨w, false, a⟩), (.int w false, .scalar ⟨w, false, b⟩)]
      (.int w false) =
      .ok (.scalar ⟨w, false, BitVec.ofNat 128
        (if a.toNat + b.toNat ≤ u64MaxNat then a.toNat + b.toNat else u64MaxNat)⟩) m := by
  unfold execCoreCallWithMemOutcome execCoreContractOpOutcome CoreCallOutcome.ofExcept
    execCoreContractOpInfallible
  dsimp only
  have hW : IntWidth.beq w w = true := intWidth_beq_self w
  have hTy : MirTy.beq (.int w false) (.int w false) = true := by
    cases w <;> rfl
  rw [hW, hTy]
  rw [saturateScalar_uint64 hw hA hB]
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

theorem inv_bool {v : Val} (h : checkValV2 v .bool = true) :
    ∃ b : Bool, v = .bool b := by
  cases v with
  | bool b => exact ⟨b, rfl⟩
  | optionVal o => cases o <;> cases h
  | boxPtr _ o => cases o <;> cases h
  | _ => cases h

theorem checkArgs1 {args : List Val} {t0 : MirTy}
    (h : checkArgsMatchV2 args [t0] = true) :
    ∃ v0, args = [v0] ∧ checkValV2 v0 t0 = true :=
  checkArgsMatchV2_singleton_inv h

private theorem checkArgs_cons_inv {v : Val} {vs : List Val} {t : MirTy} {ts : List MirTy}
    (h : checkArgsMatchV2 (v :: vs) (t :: ts) = true) :
    checkValV2 v t = true ∧ checkArgsMatchV2 vs ts = true := by
  change (checkValV2 v t && checkArgsMatchV2 vs ts) = true at h
  exact Bool.and_eq_true _ _ |>.mp h

theorem checkArgs4 {args : List Val} {t0 t1 t2 t3 : MirTy}
    (h : checkArgsMatchV2 args [t0, t1, t2, t3] = true) :
    ∃ v0 v1 v2 v3, args = [v0, v1, v2, v3] ∧
      checkValV2 v0 t0 = true ∧ checkValV2 v1 t1 = true ∧
      checkValV2 v2 t2 = true ∧ checkValV2 v3 t3 = true := by
  cases args with
  | nil => cases h
  | cons v0 r0 =>
    let ⟨h0, hr0⟩ := checkArgs_cons_inv h
    cases r0 with
    | nil => cases hr0
    | cons v1 r1 =>
      let ⟨h1, hr1⟩ := checkArgs_cons_inv hr0
      cases r1 with
      | nil => cases hr1
      | cons v2 r2 =>
        let ⟨h2, hr2⟩ := checkArgs_cons_inv hr1
        cases r2 with
        | nil => cases hr2
        | cons v3 r3 =>
          let ⟨h3, hr3⟩ := checkArgs_cons_inv hr2
          cases r3 with
          | cons _ _ => cases hr3
          | nil => exact ⟨v0, v1, v2, v3, rfl, h0, h1, h2, h3⟩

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

/-! ## Compact RunsV2 stepping helpers (automatically compute next locals via `rfl`) -/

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

theorem step_assign_cast {p : Program} {body : Body} {bb : BasicBlock}
    {d b i lid : Nat} {opnd : Operand} {srcTy dstTy : MirTy}
    {v res : Val} {l l1 l2 : List LocalSlot} {old : Option Val}
    {cm : CallerMemory} {m : MemoryState} {post : TerminalOut → Prop}
    (hCast : evalIntToIntCast v dstTy = .ok res)
    (hChk : checkValV2 res dstTy = true)
    (hNext : RunsV2 p post (st d b (i + 1) l2 cm m))
    (hBody : Trusted.MirSemantics.getElem? p.bodies d = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks b = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements i =
      some (.assign ⟨lid, []⟩ (.cast .intToInt opnd dstTy)) := by rfl)
    (hTy : placeStaticTyV2 body.locals ⟨lid, []⟩ = some dstTy := by rfl)
    (hOp : evalOperandToSlotV2 body.locals l m opnd = .ok (srcTy, some v, l1, m) := by rfl)
    (hInt : isIntLikeTy srcTy = true := by rfl)
    (hDst : MirTy.beq dstTy dstTy = true := by rfl)
    (hOld : Trusted.MirSemantics.getElem? l1 lid = some (LocalSlot.immediate old) := by rfl)
    (hSet : setElem? l1 lid (LocalSlot.immediate (some res)) = some l2 := by rfl)
    (hHaz : checkAssignCopyHazardV2 body.locals l m (.local lid) dstTy (.cast .intToInt opnd dstTy) =
      .ok () := by rfl) :
    RunsV2 p post (st d b i l cm m) := by
  have hRv : evalRvalueV2 body.locals l m dstTy (.cast .intToInt opnd dstTy) = .ok (res, l1, m) := by
    unfold evalRvalueV2; dsimp only; rw [hOp]; dsimp only
    rw [ite_bool_false (by rw [hInt, hDst]; rfl), hCast]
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

theorem step_assign_tuple {p : Program} {body : Body} {bb : BasicBlock}
    {d b i lid : Nat} {elemTys : List MirTy}
    {elems : List Operand} {typedVals : List (MirTy × Val)} {vals : List Val}
    {l l1 l2 : List LocalSlot} {old : Option Val}
    {cm : CallerMemory} {m : MemoryState} {post : TerminalOut → Prop}
    (hChkElems : checkValV2List vals elemTys = true)
    (hNext : RunsV2 p post (st d b (i + 1) l2 cm m))
    (hBody : Trusted.MirSemantics.getElem? p.bodies d = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks b = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements i =
      some (.assign ⟨lid, []⟩ (.aggregateTuple elems)) := by rfl)
    (hTy : placeStaticTyV2 body.locals ⟨lid, []⟩ = some (.tuple elemTys) := by rfl)
    (hArgs : evalArgOperandsV2 body.locals l m elems = .ok (typedVals, l1, m) := by rfl)
    (hVals : argValues typedVals = vals := by rfl)
    (hOld : Trusted.MirSemantics.getElem? l1 lid = some (LocalSlot.immediate old) := by rfl)
    (hSet : setElem? l1 lid (LocalSlot.immediate (some (.tuple vals))) =
      some l2 := by rfl)
    (hHaz : checkAssignCopyHazardV2 body.locals l m (.local lid) (.tuple elemTys)
      (.aggregateTuple elems) = .ok () := by rfl) :
    RunsV2 p post (st d b i l cm m) := by
  subst hVals
  have hRv : evalRvalueV2 body.locals l m (.tuple elemTys) (.aggregateTuple elems) =
      .ok (.tuple (argValues typedVals), l1, m) := by
    unfold evalRvalueV2; dsimp only
    rw [hArgs]; dsimp only
    rw [ite_bool_false (by rw [hChkElems]; rfl)]
  have hChk : checkValV2 (.tuple (argValues typedVals)) (.tuple elemTys) = true := by
    unfold checkValV2; exact hChkElems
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

theorem step_satAdd_u64 {p : Program} {body : Body} {bb : BasicBlock}
    {d b i dst tgt : Nat} {w : IntWidth} (hw : w.bitWidth = 64)
    {aLid bLid : Nat} {uw : UnwindAction}
    {aBits bBits : BitVec 128}
    {l l1 l2 : List LocalSlot} {old : Option Val}
    {cm : CallerMemory} {m : MemoryState} {post : TerminalOut → Prop}
    (hA : truncateBits w aBits = aBits)
    (hB : truncateBits w bBits = bBits)
    (hNext : RunsV2 p post (st d tgt 0 l2 cm m))
    (hBody : Trusted.MirSemantics.getElem? p.bodies d = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks b = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements i = none := by rfl)
    (hEnd : Nat.beq i bb.statements.length = true := by rfl)
    (hTerm : bb.terminator = .coreCall (.numSaturatingAdd w false)
      [.move ⟨aLid, []⟩, .move ⟨bLid, []⟩] ⟨dst, []⟩ (some tgt) uw := by rfl)
    (hDstTy : Trusted.MirSemantics.getElem? body.locals dst = some (MirTy.int w false) := by rfl)
    (hArgs : evalArgOperandsV2 body.locals l m [.move ⟨aLid, []⟩, .move ⟨bLid, []⟩] =
      .ok ([(MirTy.int w false, .scalar ⟨w, false, aBits⟩),
            (MirTy.int w false, .scalar ⟨w, false, bBits⟩)], l1, m) := by rfl)
    (hOld : Trusted.MirSemantics.getElem? l1 dst = some (LocalSlot.immediate old) := by rfl)
    (hSet : setElem? l1 dst (LocalSlot.immediate (some (.scalar ⟨w, false, BitVec.ofNat 128
        (if aBits.toNat + bBits.toNat ≤ u64MaxNat
         then aBits.toNat + bBits.toNat else u64MaxNat)⟩))) = some l2 := by rfl) :
    RunsV2 p post (st d b i l cm m) := by
  have hResLt : (if aBits.toNat + bBits.toNat ≤ u64MaxNat
      then aBits.toNat + bBits.toNat else u64MaxNat) < 2 ^ 64 := by
    unfold u64MaxNat; split <;> omega
  have hWr : writePlaceV2 body.locals l1 m ⟨dst, []⟩ (.int w false)
      (.scalar ⟨w, false, BitVec.ofNat 128
        (if aBits.toNat + bBits.toNat ≤ u64MaxNat
         then aBits.toNat + bBits.toNat else u64MaxNat)⟩) = .ok (l2, m) := by
    unfold writePlaceV2 resolvePlaceDestV2
    exact writePlaceDestV2_imm (checkVal_ofNat_u64 hw hResLt) hOld hSet
  have hStep := evalStepV2_coreCall_contract_ok (callers := [])
    (f := frameV2 d b i l) (cm := cm)
    (by unfold activeFrameBody; exact hBody)
    hBB hStmt hEnd hTerm rfl hDstTy hArgs
    (execCoreCall_satAdd_uint64 hw hA hB)
    hWr
    (by rfl)
  exact runsV2_step hStep hNext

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

end StepLemmas
