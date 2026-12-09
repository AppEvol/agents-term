prelude
import Init.Data.BitVec.Lemmas
import Init.Data.Nat.Lemmas
import Init.Data.Nat.Bitwise.Lemmas
import Init.Data.List.Lemmas
import Init.Omega
import Anneal.MirWp
import Anneal.MirWp.V2Memory
import Anneal.MirWp.V2StepShield
import Anneal.MirSymExec.V2
import Spec

/-! Reusable Profile v2 stepping, `&[u8; 32]` array indexing, `&[u8]` slice indexing,
bitwise `u8` arithmetic, and opaque-local-list stepping lemmas for
`daemon/src/sys/security_checks.rs`. -/

namespace StepLemmas

open Trusted.MirAst Trusted.MirSemantics Anneal.MirWp Anneal.MirSymExec.V2

abbrev u8 (bits : BitVec 128) : Val := .scalar ⟨.i8, false, bits⟩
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

/-! ## Scalar & bitwise `u8` arithmetic -/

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

theorem trunc_ofNat_u8 {n : Nat} (h : n < 256) :
    truncateBits .i8 (BitVec.ofNat 128 n) = BitVec.ofNat 128 n := by
  apply truncateBits_ofNat_of_lt
  rw [intWidthModulus_eq_pow]
  exact h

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

theorem evalBinOp_bitXor_u8 {a b : BitVec 128}
    (hA : truncateBits .i8 a = a) (hB : truncateBits .i8 b = b) :
    evalBinOp .bitXor (u8 a) (u8 b) =
      .ok (u8 (BitVec.ofNat 128 (Nat.xor a.toNat b.toNat))) := by
  have hALt : a.toNat < 2 ^ 8 := toNat_lt_of_trunc hA
  have hBLt : b.toNat < 2 ^ 8 := toNat_lt_of_trunc hB
  have hXLt : Nat.xor a.toNat b.toNat < 2 ^ 8 := Nat.xor_lt_two_pow hALt hBLt
  unfold evalBinOp bvXor; dsimp only
  rw [hA, hB, trunc_ofNat_u8 hXLt]
  rfl

theorem evalBinOp_bitOr_u8 {a b : BitVec 128}
    (hA : truncateBits .i8 a = a) (hB : truncateBits .i8 b = b) :
    evalBinOp .bitOr (u8 a) (u8 b) =
      .ok (u8 (BitVec.ofNat 128 (Nat.lor a.toNat b.toNat))) := by
  have hALt : a.toNat < 2 ^ 8 := toNat_lt_of_trunc hA
  have hBLt : b.toNat < 2 ^ 8 := toNat_lt_of_trunc hB
  have hOLt : Nat.lor a.toNat b.toNat < 2 ^ 8 := Nat.or_lt_two_pow hALt hBLt
  unfold evalBinOp bvOr; dsimp only
  rw [hA, hB, trunc_ofNat_u8 hOLt]
  rfl

/-! ## Memory & list helpers for `&[u8; 32]` and `&[u8]` -/

theorem getElem?_drop {α : Type} : ∀ (xs : List α) (n i : Nat),
    Trusted.MirSemantics.getElem? (xs.drop n) i =
      Trusted.MirSemantics.getElem? xs (n + i)
  | [], _, _ => by simp [Trusted.MirSemantics.getElem?]
  | _ :: _, 0, _ => by simp [List.drop]
  | _ :: xs, n + 1, i => by
    rw [List.drop_succ_cons, Nat.add_right_comm]
    exact getElem?_drop xs n i

theorem getElem?_take {α : Type} : ∀ (xs : List α) (n i : Nat),
    i < n →
    Trusted.MirSemantics.getElem? (xs.take n) i =
      Trusted.MirSemantics.getElem? xs i
  | [], _, _, _ => by simp [Trusted.MirSemantics.getElem?]
  | _ :: _, 0, _, h => by omega
  | _ :: _, _ + 1, 0, _ => rfl
  | _ :: xs, n + 1, i + 1, h => by
    change Trusted.MirSemantics.getElem? (xs.take n) i =
      Trusted.MirSemantics.getElem? xs i
    exact getElem?_take xs n i (by omega)

theorem list_take1_of_getElem? {α : Type} : ∀ (xs : List α) (i : Nat) (x : α),
    Trusted.MirSemantics.getElem? xs i = some x →
    (xs.drop i).take 1 = [x]
  | [], _, _, h => by cases h
  | x' :: xs, 0, x, h => by cases h; rfl
  | _ :: xs, i + 1, x, h => list_take1_of_getElem? xs i x h

theorem isSliceAllInit_getElem? : ∀ (bs : List AllocByte) (i : Nat),
    isSliceAllInit bs = true →
    i < bs.length →
    ∃ (b : UInt8) (prov : Option AllocId),
      Trusted.MirSemantics.getElem? bs i = some (.init b prov)
  | [], _, _, h => by cases h
  | .init b prov :: _, 0, _, _ => ⟨b, prov, rfl⟩
  | .uninit :: _, _, h, _ => by unfold isSliceAllInit at h; cases h
  | .init _ _ :: bs, i + 1, h, hLt => by
    unfold isSliceAllInit at h
    exact isSliceAllInit_getElem? bs i h (by simp at hLt; omega)

theorem decodeFixedChunks_u8_init : ∀ (n : Nat) (bs : List AllocByte) (vs : List Val),
    decodeFixedChunks 1 (decodeValV2 profileV2TargetEndian (.int .i8 false)) n bs = .ok (some vs) →
    ∀ i, i < n →
      ∃ (b : UInt8) (prov : Option AllocId),
        Trusted.MirSemantics.getElem? bs i = some (.init b prov)
  | 0, _, _, _, _, h => by omega
  | n + 1, [], _, h, _, _ => by
    unfold decodeFixedChunks decodeValV2 decodeVal at h
    cases h
  | n + 1, x :: xs, vs, h, i, hLt => by
    unfold decodeFixedChunks at h
    have hTake : (x :: xs).take 1 = [x] := rfl
    have hDrop : (x :: xs).drop 1 = xs := rfl
    rw [hTake, hDrop] at h
    cases hHead : decodeValV2 profileV2TargetEndian (.int .i8 false) [x] with
    | error k => rw [hHead] at h; cases h
    | ok ov =>
      cases hTail : decodeFixedChunks 1 (decodeValV2 profileV2TargetEndian (.int .i8 false)) n xs with
      | error k => rw [hHead, hTail] at h; cases h
      | ok ovs =>
        rw [hHead, hTail] at h
        cases ov with
        | none => cases h
        | some v =>
          cases ovs with
          | none => cases h
          | some vs' =>
            cases i with
            | zero =>
              cases x with
              | init b prov => exact ⟨b, prov, rfl⟩
              | uninit => unfold decodeValV2 decodeVal initBytes? at hHead; cases hHead
            | succ j =>
              exact decodeFixedChunks_u8_init n xs vs' hTail j (by omega)

theorem isAligned_zero (a : Allocation) (off : Nat) :
    isAligned a off 0 = true := by
  unfold isAligned
  rw [Nat.ble_eq_true_of_le (Nat.zero_le _)]
  change (true && (off % 1).beq 0) = true
  rw [Nat.mod_one]
  rfl

theorem loadIndirectV2_u8 {m : MemoryState} {aid off : Nat} {a : Allocation}
    {b : UInt8} {prov : Option AllocId}
    (hFind : findAllocation aid m.allocations = some a)
    (hLive : a.live = true)
    (hInB : off + 1 ≤ a.bytes.length)
    (hByte : Trusted.MirSemantics.getElem? a.bytes off = some (.init b prov)) :
    loadIndirectV2 m (.int .i8 false) ⟨aid, off⟩ =
      .ok (some (u8 (BitVec.ofNat 128 b.toNat))) := by
  have hRead : readBytes m ⟨aid, off⟩ 1 0 = .ok [.init b prov] := by
    unfold readBytes
    rw [hFind]
    dsimp only
    have hBnd : isInBounds a off 1 = true := by
      unfold isInBounds
      exact Nat.ble_eq_true_of_le hInB
    have hAl : isAligned a off 0 = true := isAligned_zero a off
    rw [ite_bool_false (by rfl)]
    rw [ite_bool_false (by rw [hLive, hBnd, hAl]; rfl)]
    rw [list_take1_of_getElem? a.bytes off (.init b prov) hByte]
  unfold loadIndirectV2
  change (match readBytes m ⟨aid, off⟩ 1 0 with
    | Except.error k => Except.error k
    | Except.ok bytes => decodeValV2 profileV2TargetEndian (.int .i8 false) bytes) = _
  rw [hRead]
  dsimp only
  have hLay : layoutOfTy (.int .i8 false) = some ⟨1, 0⟩ := rfl
  have hInit : initBytes? [.init b prov] = some [b] := rfl
  have hLe : natOfLeBytes [b] = b.toNat := by unfold natOfLeBytes; unfold natOfLeBytes; omega
  have hLt : b.toNat < 256 := b.toFin.isLt
  unfold decodeValV2 decodeVal profileV2TargetEndian decodeUInt evalConstLit
  dsimp only
  rw [hLay, hInit]
  dsimp only
  rw [hLe, trunc_ofNat_u8 hLt, bne_self_eq_false]
  rfl

/-- Validated `&[u8; 32]` pointer in `entryMemoryWithCaller cm`. -/
structure Array32Valid (cm : CallerMemory) (p : PtrVal) : Prop where
  hWidth : p.width = .isize
  hAlloc : ∃ (aid : AllocId) (alloc : Allocation),
    p.allocId = some aid ∧
    findAllocation aid (entryMemoryWithCaller cm).allocations = some alloc ∧
    alloc.live = true ∧
    p.offsetBytes.toNat + 32 ≤ alloc.bytes.length ∧
    alloc.bytes.length < 2 ^ 64 ∧
    ∀ i, i < 32 → ∃ (b : UInt8) (prov : Option AllocId),
      Trusted.MirSemantics.getElem? alloc.bytes (p.offsetBytes.toNat + i) = some (.init b prov)

theorem Array32Valid.byteAt_eq {cm : CallerMemory} {p : PtrVal}
    (hv : Array32Valid cm p) {i : Nat} (hi : i < 32) :
    ∃ (aid : AllocId) (alloc : Allocation) (b : UInt8) (prov : Option AllocId),
      p.allocId = some aid ∧
      findAllocation aid (entryMemoryWithCaller cm).allocations = some alloc ∧
      alloc.live = true ∧
      p.offsetBytes.toNat + 32 ≤ alloc.bytes.length ∧
      alloc.bytes.length < 2 ^ 64 ∧
      Trusted.MirSemantics.getElem? alloc.bytes (p.offsetBytes.toNat + i) = some (.init b prov) ∧
      Spec.byteAt cm p i = b.toNat ∧
      Spec.byteAt cm p i < 256 := by
  let ⟨aid, alloc, hAid, hFind, hLive, hBnd, hBLt, hInit⟩ := hv.hAlloc
  let ⟨b, prov, hb⟩ := hInit i hi
  refine ⟨aid, alloc, b, prov, hAid, hFind, hLive, hBnd, hBLt, hb, ?_, ?_⟩
  · unfold Spec.byteAt Spec.readByteAt
    rw [hAid]; dsimp only; rw [hFind]; dsimp only; rw [hb]; rfl
  · unfold Spec.byteAt Spec.readByteAt
    rw [hAid]; dsimp only; rw [hFind]; dsimp only; rw [hb]; exact b.toFin.isLt

theorem array32Valid_of_refValid {cm : CallerMemory} {v : Val}
    (hCM : validCallerMemory cm = true)
    (hChk : checkValV2 v (.ref .shared (.array (.int .i8 false) 32)) = true)
    (hRef : refValidInMem (entryMemoryWithCaller cm) .shared
      (.array (.int .i8 false) 32) v = .ok ()) :
    ∃ p : PtrVal, v = .ptr p ∧ Array32Valid cm p := by
  cases v with
  | ptr p =>
    have hW : p.width = .isize := by
      unfold checkValV2 at hChk
      cases hp : p.width <;> rw [hp] at hChk <;> cases hChk <;> rfl
    unfold refValidInMem at hRef
    dsimp only at hRef
    have hLay : layoutOfTyV2 (.array (.int .i8 false) 32) = some ⟨32, 0⟩ := rfl
    have hSupp : isSupportedV2PointeeTy (.array (.int .i8 false) 32) = true := rfl
    cases hAid : p.allocId with
    | none =>
      rw [hAid, hSupp, hLay] at hRef
      dsimp only at hRef
      have hNotOk : (p.offsetBytes.toNat.beq 0 || Nat.blt 0 32) = true := by
        have : Nat.blt 0 32 = true := rfl
        rw [this, Bool.or_true]
      rw [hNotOk] at hRef
      cases hRef
    | some aid =>
      rw [hAid] at hRef
      dsimp only at hRef
      cases hFind : findAllocation aid (entryMemoryWithCaller cm).allocations with
      | none => rw [hFind] at hRef; cases hRef
      | some a =>
        rw [hFind] at hRef
        dsimp only at hRef
        cases hLive : a.live with
        | false =>
          rw [hLive, hSupp, hLay] at hRef
          cases hRef
        | true =>
          rw [hLive, hSupp, hLay] at hRef
          dsimp only at hRef
          cases hInB : isInBounds a p.offsetBytes.toNat 32 with
          | false => rw [hInB] at hRef; cases hRef
          | true =>
            rw [hInB] at hRef
            have hBounds : p.offsetBytes.toNat + 32 ≤ a.bytes.length := by
              unfold isInBounds at hInB; exact Nat.le_of_ble_eq_true hInB
            have hAl : isAligned a p.offsetBytes.toNat 0 = true :=
              isAligned_zero a p.offsetBytes.toNat
            rw [hAl] at hRef
            cases hDec : decodeValV2 profileV2TargetEndian (.array (.int .i8 false) 32)
                ((a.bytes.drop p.offsetBytes.toNat).take 32) with
            | error k => rw [hDec] at hRef; cases hRef
            | ok ov =>
              rw [hDec] at hRef
              cases ov with
              | none => cases hRef
              | some decV =>
                unfold decodeValV2 at hDec
                have hLayU8 : layoutOfTyV2 (.int .i8 false) = some ⟨1, 0⟩ := rfl
                rw [hLayU8] at hDec
                dsimp only at hDec
                have hSliceLen : ((a.bytes.drop p.offsetBytes.toNat).take 32).length = 32 := by
                  simp [List.length_take, List.length_drop]; omega
                rw [ite_bool_false (by rw [hSliceLen]; rfl)] at hDec
                cases hCh : decodeFixedChunks 1
                    (decodeValV2 profileV2TargetEndian (.int .i8 false)) 32
                    ((a.bytes.drop p.offsetBytes.toNat).take 32) with
                | error k => rw [hCh] at hDec; cases hDec
                | ok ovs =>
                  rw [hCh] at hDec
                  cases ovs with
                  | none => cases hDec
                  | some vs =>
                    have hBytesLt : a.bytes.length < 2 ^ 64 :=
                      entryMemoryWithCaller_bytes_lt cm hCM hFind
                    refine ⟨p, rfl, hW, aid, a, hAid, hFind, hLive, hBounds, hBytesLt, ?_⟩
                    intro i hi
                    let ⟨b, prov, hb⟩ := decodeFixedChunks_u8_init 32 _ vs hCh i hi
                    rw [getElem?_take _ _ _ hi, getElem?_drop] at hb
                    exact ⟨b, prov, hb⟩
  | optionVal o => cases o <;> cases hChk
  | boxPtr _ o => cases o <;> cases hChk
  | _ => cases hChk

/-- Validated `&[u8]` slice in `entryMemoryWithCaller cm`. -/
structure SliceU8Valid (cm : CallerMemory) (p : PtrVal) (len : UInt64) : Prop where
  hWidth : p.width = .isize
  hLenLt : len.toNat < isizeMaxBytes
  hRef : refValidInMem (entryMemoryWithCaller cm) .shared
    (.slice (.int .i8 false)) (.slicePtr p len) = .ok ()
  hRead : ∀ i, i < len.toNat →
    ∃ (aid : AllocId) (a : Allocation) (b : UInt8) (prov : Option AllocId),
      p.allocId = some aid ∧
      findAllocation aid (entryMemoryWithCaller cm).allocations = some a ∧
      a.live = true ∧
      p.offsetBytes.toNat + len.toNat ≤ a.bytes.length ∧
      a.bytes.length < 2 ^ 64 ∧
      Trusted.MirSemantics.getElem? a.bytes (p.offsetBytes.toNat + i) = some (.init b prov)

theorem SliceU8Valid.byteAt_eq {cm : CallerMemory} {p : PtrVal} {len : UInt64}
    (hv : SliceU8Valid cm p len) {i : Nat} (hi : i < len.toNat) :
    ∃ (aid : AllocId) (a : Allocation) (b : UInt8) (prov : Option AllocId),
      p.allocId = some aid ∧
      findAllocation aid (entryMemoryWithCaller cm).allocations = some a ∧
      a.live = true ∧
      p.offsetBytes.toNat + len.toNat ≤ a.bytes.length ∧
      a.bytes.length < 2 ^ 64 ∧
      Trusted.MirSemantics.getElem? a.bytes (p.offsetBytes.toNat + i) = some (.init b prov) ∧
      Spec.byteAt cm p i = b.toNat ∧
      Spec.byteAt cm p i < 256 := by
  let ⟨aid, a, b, prov, hAid, hFind, hLive, hBnd, hBLt, hb⟩ := hv.hRead i hi
  refine ⟨aid, a, b, prov, hAid, hFind, hLive, hBnd, hBLt, hb, ?_, ?_⟩
  · unfold Spec.byteAt Spec.readByteAt
    rw [hAid]; dsimp only; rw [hFind]; dsimp only; rw [hb]; rfl
  · unfold Spec.byteAt Spec.readByteAt
    rw [hAid]; dsimp only; rw [hFind]; dsimp only; rw [hb]; exact b.toFin.isLt

theorem sliceU8Valid_of_entry {body : Body} {q : Query}
    (hParams : (body.locals.drop 1).take body.argumentCount =
      [.ref .shared (.slice (.int .i8 false))])
    (hValid : ValidEntryArgsV2 body q) :
    ∃ (p : PtrVal) (len : UInt64),
      q.args = [.slicePtr p len] ∧
      validCallerMemory q.callerMem = true ∧
      SliceU8Valid q.callerMem p len := by
  let ⟨aid?, off, len, hArgs, hCM, hRef⟩ := validEntryArgsV2_slice_u8_inv hParams hValid
  let p : PtrVal := ⟨aid?, off, .isize⟩
  have hCheck := sliceCheck_of_refValidInMem hRef
  let ⟨_, hLenLt, hNone, hSome⟩ := sliceFromRawPartsCheck_u8_inv hCheck
  refine ⟨p, len, hArgs, hCM, rfl, hLenLt, hRef, ?_⟩
  intro i hi
  cases hAid : aid? with
  | none =>
    have h0 := (hNone hAid).2
    omega
  | some aid =>
    let ⟨a, hFind, hLive, hBnd, _, hAllInit⟩ := hSome aid hAid
    have hBnd' : off.toNat + len.toNat ≤ a.bytes.length := hBnd
    have hSliceLen : ((a.bytes.drop off.toNat).take len.toNat).length = len.toNat := by
      simp [List.length_take, List.length_drop]; omega
    let ⟨b, prov, hb⟩ := isSliceAllInit_getElem? _ i hAllInit (by rw [hSliceLen]; exact hi)
    rw [getElem?_take _ _ _ hi, getElem?_drop] at hb
    have hBLt : a.bytes.length < 2 ^ 64 :=
      entryMemoryWithCaller_bytes_lt q.callerMem hCM hFind
    exact ⟨aid, a, b, prov, hAid, hFind, hLive, hBnd', hBLt, hb⟩

theorem isizeMaxBytes_lt_pow64 : isizeMaxBytes < 2 ^ 64 := by decide

theorem readPlaceV2_array32_index {bl : List MirTy} {l : List LocalSlot}
    {cm : CallerMemory} {arrLid idxLid : Nat} {p : PtrVal} {i : Nat}
    (hv : Array32Valid cm p) (hi : i < 32)
    (hArrTy : Trusted.MirSemantics.getElem? bl arrLid =
      some (.ref .shared (.array (.int .i8 false) 32)))
    (hArrSlot : Trusted.MirSemantics.getElem? l arrLid = some (im (.ptr p)))
    (hIdxTy : Trusted.MirSemantics.getElem? bl idxLid = some (.int .isize false))
    (hIdxSlot : Trusted.MirSemantics.getElem? l idxLid =
      some (im (usz (BitVec.ofNat 128 i)))) :
    readPlaceV2 bl l (entryMemoryWithCaller cm) false
      ⟨arrLid, [.deref, .index idxLid]⟩ =
      .ok (.int .i8 false, some (u8 (BitVec.ofNat 128 (Spec.byteAt cm p i))),
        l, entryMemoryWithCaller cm) := by
  let ⟨aid, alloc, b, prov, hAid, hFind, hLive, hBnd, hBLt, hb, hByteEq, _⟩ := hv.byteAt_eq hi
  have hILt64 : i < 2 ^ 64 := by omega
  have hRes : resolveIndexProjsV2 bl l (entryMemoryWithCaller cm) [.index idxLid] =
      .ok [.constantIndex i (i + 1) false] := by
    unfold resolveIndexProjsV2 readIndexLocalV2
    rw [hIdxTy, hIdxSlot]
    dsimp only
    rw [toNat_ofNat_lt128 hILt64]
    rfl
  unfold readPlaceV2
  rw [hArrTy, hArrSlot]
  dsimp only
  rw [hRes]
  dsimp only
  unfold readDerefProjectedV2
  have hUns : isUnsizedTy (.array (.int .i8 false) 32) = false := rfl
  have hLayArr : layoutOfTyV2 (.array (.int .i8 false) 32) = some ⟨32, 0⟩ := rfl
  have hLayU8 : layoutOfTyV2 (.int .i8 false) = some ⟨1, 0⟩ := rfl
  have hProj : projectMemoryLayoutV2 (.array (.int .i8 false) 32)
      [.constantIndex i (i + 1) false] = .ok (.int .i8 false, i) := by
    unfold projectMemoryLayoutV2 constantIndexOffset
    rw [ite_bool_false (by rw [Nat.ble_eq_true_of_le (by omega)]; rfl)]
    rw [ite_bool_false rfl]
    rw [ite_bool_false (by rw [blt_true_of_lt hi]; rfl)]
    dsimp only
    rw [hLayU8]
    dsimp only
    rw [Nat.mul_one]
    unfold projectMemoryLayoutV2
    dsimp only
    rw [Nat.add_zero]
  rw [ite_bool_false rfl, ite_bool_true (by rfl), hUns, ite_bool_false rfl, hLayArr, hProj]
  dsimp only
  rw [hLayU8, hAid]
  dsimp only
  rw [hFind]
  dsimp only
  have hAl : isAligned alloc p.offsetBytes.toNat 0 = true :=
    isAligned_zero alloc p.offsetBytes.toNat
  have hInB32 : isInBounds alloc p.offsetBytes.toNat 32 = true := by
    unfold isInBounds; exact Nat.ble_eq_true_of_le hBnd
  have hOffLt : p.offsetBytes.toNat + i < 2 ^ 64 := by omega
  have hOffBlt : Nat.blt (p.offsetBytes.toNat + i) (Nat.pow 2 64) = true :=
    blt_true_of_lt hOffLt
  rw [ite_bool_false (by rw [hAl, hLive, hInB32, hOffBlt]; rfl)]
  have hLoad := loadIndirectV2_u8 hFind hLive (by omega) hb
  rw [hLoad, hByteEq]

theorem readPlaceV2_slice_index {bl : List MirTy} {l : List LocalSlot}
    {cm : CallerMemory} {arrLid idxLid : Nat} {p : PtrVal} {len : UInt64} {i : Nat}
    (hv : SliceU8Valid cm p len) (hi : i < len.toNat)
    (hArrTy : Trusted.MirSemantics.getElem? bl arrLid =
      some (.ref .shared (.slice (.int .i8 false))))
    (hArrSlot : Trusted.MirSemantics.getElem? l arrLid = some (im (.slicePtr p len)))
    (hIdxTy : Trusted.MirSemantics.getElem? bl idxLid = some (.int .isize false))
    (hIdxSlot : Trusted.MirSemantics.getElem? l idxLid =
      some (im (usz (BitVec.ofNat 128 i)))) :
    readPlaceV2 bl l (entryMemoryWithCaller cm) false
      ⟨arrLid, [.deref, .index idxLid]⟩ =
      .ok (.int .i8 false, some (u8 (BitVec.ofNat 128 (Spec.byteAt cm p i))),
        l, entryMemoryWithCaller cm) := by
  let ⟨aid, a, b, prov, hAid, hFind, hLive, hBnd, hBLt, hb, hByteEq, _⟩ := hv.byteAt_eq hi
  have hILt64 : i < 2 ^ 64 := by
    have := hv.hLenLt; have := isizeMaxBytes_lt_pow64; omega
  have hRes : resolveIndexProjsV2 bl l (entryMemoryWithCaller cm) [.index idxLid] =
      .ok [.constantIndex i (i + 1) false] := by
    unfold resolveIndexProjsV2 readIndexLocalV2
    rw [hIdxTy, hIdxSlot]
    dsimp only
    rw [toNat_ofNat_lt128 hILt64]
    rfl
  unfold readPlaceV2
  rw [hArrTy, hArrSlot]
  dsimp only
  rw [hRes]
  dsimp only
  unfold readDerefProjectedV2 readDerefSliceV2 sliceElemAddrV2 constantIndexOffset
  have hUns : isUnsizedTy (.slice (.int .i8 false)) = true := rfl
  have hLayU8 : layoutOfTyV2 (.int .i8 false) = some ⟨1, 0⟩ := rfl
  rw [ite_bool_false rfl, ite_bool_true (by rfl), hUns, ite_bool_true rfl]
  dsimp only
  rw [hLayU8]
  dsimp only
  rw [ite_bool_false (by rw [Nat.ble_eq_true_of_le (by omega)]; rfl)]
  rw [ite_bool_false rfl]
  rw [ite_bool_false (by rw [blt_true_of_lt hi]; rfl)]
  dsimp only [projectMemoryLayoutV2]
  rw [hAid]
  dsimp only
  rw [hFind]
  dsimp only
  rw [Nat.mul_one]
  have hInB1 : isInBounds a (p.offsetBytes.toNat + i) 1 = true := by
    unfold isInBounds; exact Nat.ble_eq_true_of_le (by omega)
  have hAl : isAligned a (p.offsetBytes.toNat + i) 0 = true :=
    isAligned_zero a (p.offsetBytes.toNat + i)
  rw [ite_bool_false (by rw [hLive, hInB1, hAl]; rfl)]
  rw [Nat.add_zero]
  dsimp only
  have hLoad := loadIndirectV2_u8 hFind hLive (by omega) hb
  rw [hLoad, hByteEq]

/-! ## Compact RunsV2 stepping helpers (concrete `l` for `body_0` and `body_1`) -/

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

theorem step_reborrow_slice {p : Program} {body : Body} {bb : BasicBlock}
    {d b i srcLid dstLid : Nat} {ptr : PtrVal} {len : UInt64}
    {l l' : List LocalSlot} {old : Option Val}
    {cm : CallerMemory} {post : TerminalOut → Prop}
    (hv : SliceU8Valid cm ptr len)
    (hNext : RunsV2 p post (st d b (i + 1) l' cm (entryMemoryWithCaller cm)))
    (hBody : Trusted.MirSemantics.getElem? p.bodies d = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks b = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements i =
      some (.assign ⟨dstLid, []⟩ (.ref .shared ⟨srcLid, [.deref]⟩)) := by rfl)
    (hTy : placeStaticTyV2 body.locals ⟨dstLid, []⟩ =
      some (.ref .shared (.slice (.int .i8 false))) := by rfl)
    (hSrcTy : Trusted.MirSemantics.getElem? body.locals srcLid =
      some (.ref .shared (.slice (.int .i8 false))) := by rfl)
    (hSrcSlot : Trusted.MirSemantics.getElem? l srcLid =
      some (im (.slicePtr ptr len)) := by rfl)
    (hOld : Trusted.MirSemantics.getElem? l dstLid = some (.immediate old) := by rfl)
    (hSet : setElem? l dstLid (im (.slicePtr ptr len)) = some l' := by rfl) :
    RunsV2 p post (st d b i l cm (entryMemoryWithCaller cm)) := by
  have hRv : evalRvalueV2 body.locals l (entryMemoryWithCaller cm)
      (.ref .shared (.slice (.int .i8 false))) (.ref .shared ⟨srcLid, [.deref]⟩) =
      .ok (.slicePtr ptr len, l, entryMemoryWithCaller cm) := by
    unfold evalRvalueV2 evalRefRvalueV2
    dsimp only
    rw [hSrcTy, hSrcSlot]
    dsimp only
    rw [hv.hRef]
    rfl
  have hChk : checkValV2 (.slicePtr ptr len) (.ref .shared (.slice (.int .i8 false))) = true := by
    unfold checkValV2; rw [hv.hWidth]; rfl
  exact runsV2_step
    (evalStepV2_assign_local hBody hBB hStmt hTy hRv
      (writePlaceDestV2_imm hChk hOld hSet) rfl)
    hNext

theorem step_sliceLen {p : Program} {body : Body} {bb : BasicBlock}
    {d b i argLid dstLid tgt : Nat} {uw : UnwindAction} {ptr : PtrVal} {len : UInt64}
    {l l1 l2 : List LocalSlot} {old : Option Val}
    {cm : CallerMemory} {post : TerminalOut → Prop}
    (hv : SliceU8Valid cm ptr len)
    (hNext : RunsV2 p post (st d tgt 0 l2 cm (entryMemoryWithCaller cm)))
    (hBody : Trusted.MirSemantics.getElem? p.bodies d = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks b = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements i = none := by rfl)
    (hEnd : Nat.beq i bb.statements.length = true := by rfl)
    (hTerm : bb.terminator = .coreCall .sliceLen
      [.move ⟨argLid, []⟩] ⟨dstLid, []⟩ (some tgt) uw := by rfl)
    (hDstTy : Trusted.MirSemantics.getElem? body.locals dstLid =
      some (.int .isize false) := by rfl)
    (hArgs : evalArgOperandsV2 body.locals l (entryMemoryWithCaller cm) [.move ⟨argLid, []⟩] =
      .ok ([(.ref .shared (.slice (.int .i8 false)), .slicePtr ptr len)], l1,
        entryMemoryWithCaller cm) := by rfl)
    (hOld : Trusted.MirSemantics.getElem? l1 dstLid = some (.immediate old) := by rfl)
    (hSet : setElem? l1 dstLid (im (usz (BitVec.ofNat 128 len.toNat))) = some l2 := by rfl) :
    RunsV2 p post (st d b i l cm (entryMemoryWithCaller cm)) := by
  have hLenLt64 : len.toNat < 2 ^ 64 := Nat.lt_trans hv.hLenLt isizeMaxBytes_lt_pow64
  have hLenT := trunc_ofNat_u64 (w := .isize) rfl hLenLt64
  have hExec : execCoreCallWithMemOutcome (entryMemoryWithCaller cm) .sliceLen
      [(.ref .shared (.slice (.int .i8 false)), .slicePtr ptr len)] (.int .isize false) =
      .ok (usz (BitVec.ofNat 128 len.toNat)) (entryMemoryWithCaller cm) := by
    unfold execCoreCallWithMemOutcome execCoreCallOp
    dsimp only
    rw [hv.hRef, hLenT]
    rfl
  have hWr : writePlaceV2 body.locals l1 (entryMemoryWithCaller cm) ⟨dstLid, []⟩
      (.int .isize false) (usz (BitVec.ofNat 128 len.toNat)) =
      .ok (l2, entryMemoryWithCaller cm) := by
    unfold writePlaceV2 resolvePlaceDestV2
    exact writePlaceDestV2_imm (checkVal_uint hLenT) hOld hSet
  have hStep := evalStepV2_coreCall_contract_ok (callers := [])
    (f := frameV2 d b i l) (cm := cm)
    (by unfold activeFrameBody; exact hBody)
    hBB hStmt hEnd hTerm rfl hDstTy hArgs hExec hWr (by rfl)
  exact runsV2_step hStep hNext

theorem step_ptrMetadata {p : Program} {body : Body} {bb : BasicBlock}
    {d b i srcLid dstLid : Nat} {ptr : PtrVal} {len : UInt64}
    {l l' : List LocalSlot} {old : Option Val}
    {cm : CallerMemory} {post : TerminalOut → Prop}
    (hv : SliceU8Valid cm ptr len)
    (hNext : RunsV2 p post (st d b (i + 1) l' cm (entryMemoryWithCaller cm)))
    (hBody : Trusted.MirSemantics.getElem? p.bodies d = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks b = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements i =
      some (.assign ⟨dstLid, []⟩ (.unaryOp .ptrMetadata (.copy ⟨srcLid, []⟩))) := by rfl)
    (hTy : placeStaticTyV2 body.locals ⟨dstLid, []⟩ = some (.int .isize false) := by rfl)
    (hOp : evalOperandToSlotV2 body.locals l (entryMemoryWithCaller cm) (.copy ⟨srcLid, []⟩) =
      .ok (.ref .shared (.slice (.int .i8 false)), some (.slicePtr ptr len),
        l, entryMemoryWithCaller cm) := by rfl)
    (hOld : Trusted.MirSemantics.getElem? l dstLid = some (.immediate old) := by rfl)
    (hSet : setElem? l dstLid (im (usz (BitVec.ofNat 128 len.toNat))) = some l' := by rfl) :
    RunsV2 p post (st d b i l cm (entryMemoryWithCaller cm)) := by
  have hLenLt64 : len.toNat < 2 ^ 64 := Nat.lt_trans hv.hLenLt isizeMaxBytes_lt_pow64
  have hLenT := trunc_ofNat_u64 (w := .isize) rfl hLenLt64
  have hRv : evalRvalueV2 body.locals l (entryMemoryWithCaller cm) (.int .isize false)
      (.unaryOp .ptrMetadata (.copy ⟨srcLid, []⟩)) =
      .ok (usz (BitVec.ofNat 128 len.toNat), l, entryMemoryWithCaller cm) := by
    unfold evalRvalueV2; dsimp only; rw [hOp]; dsimp only; rw [hv.hRef, hLenT]; rfl
  exact runsV2_step
    (evalStepV2_assign_local hBody hBB hStmt hTy hRv
      (writePlaceDestV2_imm (checkVal_uint hLenT) hOld hSet) rfl)
    hNext

theorem step_read_array32_byte {p : Program} {body : Body} {bb : BasicBlock}
    {d b i dstLid arrLid idxLid idx : Nat} {ptr : PtrVal}
    {l l' : List LocalSlot} {old : Option Val}
    {cm : CallerMemory} {post : TerminalOut → Prop}
    (hv : Array32Valid cm ptr) (hi : idx < 32)
    (hNext : RunsV2 p post (st d b (i + 1) l' cm (entryMemoryWithCaller cm)))
    (hBody : Trusted.MirSemantics.getElem? p.bodies d = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks b = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements i =
      some (.assign ⟨dstLid, []⟩ (.use (.copy ⟨arrLid, [.deref, .index idxLid]⟩))) := by rfl)
    (hTy : placeStaticTyV2 body.locals ⟨dstLid, []⟩ = some (.int .i8 false) := by rfl)
    (hArrTy : Trusted.MirSemantics.getElem? body.locals arrLid =
      some (.ref .shared (.array (.int .i8 false) 32)) := by rfl)
    (hArrSlot : Trusted.MirSemantics.getElem? l arrLid = some (im (.ptr ptr)) := by rfl)
    (hIdxTy : Trusted.MirSemantics.getElem? body.locals idxLid =
      some (.int .isize false) := by rfl)
    (hIdxSlot : Trusted.MirSemantics.getElem? l idxLid =
      some (im (usz (BitVec.ofNat 128 idx))) := by rfl)
    (hOld : Trusted.MirSemantics.getElem? l dstLid = some (.immediate old) := by rfl)
    (hSet : setElem? l dstLid (im (u8 (BitVec.ofNat 128 (Spec.byteAt cm ptr idx)))) =
      some l' := by rfl) :
    RunsV2 p post (st d b i l cm (entryMemoryWithCaller cm)) := by
  let ⟨_, _, _, _, _, _, _, _, _, _, _, hLt⟩ := hv.byteAt_eq hi
  have hRead := readPlaceV2_array32_index hv hi hArrTy hArrSlot hIdxTy hIdxSlot
  have hRv : evalRvalueV2 body.locals l (entryMemoryWithCaller cm) (.int .i8 false)
      (.use (.copy ⟨arrLid, [.deref, .index idxLid]⟩)) =
      .ok (u8 (BitVec.ofNat 128 (Spec.byteAt cm ptr idx)), l, entryMemoryWithCaller cm) := by
    unfold evalRvalueV2 evalOperandToSlotV2; dsimp only; rw [hRead]; rfl
  have hHaz : checkAssignCopyHazardV2 body.locals l (entryMemoryWithCaller cm)
      (.local dstLid) (.int .i8 false)
      (.use (.copy ⟨arrLid, [.deref, .index idxLid]⟩)) = .ok () := by
    unfold checkAssignCopyHazardV2 copyReprOfTyV2; rfl
  exact runsV2_step
    (evalStepV2_assign_local hBody hBB hStmt hTy hRv
      (writePlaceDestV2_imm (checkVal_uint (trunc_ofNat_u8 hLt)) hOld hSet) hHaz)
    hNext

theorem step_read_slice_byte {p : Program} {body : Body} {bb : BasicBlock}
    {d b i dstLid arrLid idxLid idx : Nat} {ptr : PtrVal} {len : UInt64}
    {l l' : List LocalSlot} {old : Option Val}
    {cm : CallerMemory} {post : TerminalOut → Prop}
    (hv : SliceU8Valid cm ptr len) (hi : idx < len.toNat)
    (hNext : RunsV2 p post (st d b (i + 1) l' cm (entryMemoryWithCaller cm)))
    (hBody : Trusted.MirSemantics.getElem? p.bodies d = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks b = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements i =
      some (.assign ⟨dstLid, []⟩ (.use (.copy ⟨arrLid, [.deref, .index idxLid]⟩))) := by rfl)
    (hTy : placeStaticTyV2 body.locals ⟨dstLid, []⟩ = some (.int .i8 false) := by rfl)
    (hArrTy : Trusted.MirSemantics.getElem? body.locals arrLid =
      some (.ref .shared (.slice (.int .i8 false))) := by rfl)
    (hArrSlot : Trusted.MirSemantics.getElem? l arrLid = some (im (.slicePtr ptr len)) := by rfl)
    (hIdxTy : Trusted.MirSemantics.getElem? body.locals idxLid =
      some (.int .isize false) := by rfl)
    (hIdxSlot : Trusted.MirSemantics.getElem? l idxLid =
      some (im (usz (BitVec.ofNat 128 idx))) := by rfl)
    (hOld : Trusted.MirSemantics.getElem? l dstLid = some (.immediate old) := by rfl)
    (hSet : setElem? l dstLid (im (u8 (BitVec.ofNat 128 (Spec.byteAt cm ptr idx)))) =
      some l' := by rfl) :
    RunsV2 p post (st d b i l cm (entryMemoryWithCaller cm)) := by
  let ⟨_, _, _, _, _, _, _, _, _, _, _, hLt⟩ := hv.byteAt_eq hi
  have hRead := readPlaceV2_slice_index hv hi hArrTy hArrSlot hIdxTy hIdxSlot
  have hRv : evalRvalueV2 body.locals l (entryMemoryWithCaller cm) (.int .i8 false)
      (.use (.copy ⟨arrLid, [.deref, .index idxLid]⟩)) =
      .ok (u8 (BitVec.ofNat 128 (Spec.byteAt cm ptr idx)), l, entryMemoryWithCaller cm) := by
    unfold evalRvalueV2 evalOperandToSlotV2; dsimp only; rw [hRead]; rfl
  have hHaz : checkAssignCopyHazardV2 body.locals l (entryMemoryWithCaller cm)
      (.local dstLid) (.int .i8 false)
      (.use (.copy ⟨arrLid, [.deref, .index idxLid]⟩)) = .ok () := by
    unfold checkAssignCopyHazardV2 copyReprOfTyV2; rfl
  exact runsV2_step
    (evalStepV2_assign_local hBody hBB hStmt hTy hRv
      (writePlaceDestV2_imm (checkVal_uint (trunc_ofNat_u8 hLt)) hOld hSet) hHaz)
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

theorem step_switch_u8_punct {p : Program} {body : Body} {bb : BasicBlock}
    {d b i discrLid tMatch tOther : Nat} {bv : BitVec 128} {l : List LocalSlot}
    {cm : CallerMemory} {m : MemoryState} {post : TerminalOut → Prop}
    (hT : truncateBits .i8 bv = bv)
    (hMatch : (bv.toNat = 95 ∨ bv.toNat = 45 ∨ bv.toNat = 46) →
      RunsV2 p post (st d tMatch 0 l cm m))
    (hOther : (bv.toNat ≠ 95 ∧ bv.toNat ≠ 45 ∧ bv.toNat ≠ 46) →
      RunsV2 p post (st d tOther 0 l cm m))
    (hBody : Trusted.MirSemantics.getElem? p.bodies d = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks b = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements i = none := by rfl)
    (hEnd : Nat.beq i bb.statements.length = true := by rfl)
    (hTerm : bb.terminator = .switchInt (.copy ⟨discrLid, []⟩)
      (.mk [(BitVec.ofNat 128 95, tMatch), (BitVec.ofNat 128 45, tMatch),
            (BitVec.ofNat 128 46, tMatch)] tOther) := by rfl)
    (hTy : Trusted.MirSemantics.getElem? body.locals discrLid = some (.int .i8 false) := by rfl)
    (hSlot : Trusted.MirSemantics.getElem? l discrLid = some (im (u8 bv)) := by rfl) :
    RunsV2 p post (st d b i l cm m) := by
  have hLt : bv.toNat < 256 := toNat_lt_of_trunc hT
  have hPrim : evalPrimitiveOperandV2 body.locals l m (.copy ⟨discrLid, []⟩) =
      .ok (u8 bv, l, m) := by
    unfold evalPrimitiveOperandV2 evalOperandToSlotV2 readPlaceV2
    dsimp only; rw [hTy, hSlot]; rfl
  have h95 : truncateBits .i8 (BitVec.ofNat 128 95) = BitVec.ofNat 128 95 :=
    trunc_ofNat_u8 (by decide)
  have h45 : truncateBits .i8 (BitVec.ofNat 128 45) = BitVec.ofNat 128 45 :=
    trunc_ofNat_u8 (by decide)
  have h46 : truncateBits .i8 (BitVec.ofNat 128 46) = BitVec.ofNat 128 46 :=
    trunc_ofNat_u8 (by decide)
  have bv_eq_iff : ∀ k, k < 256 → ((bv == BitVec.ofNat 128 k) = true ↔ bv.toNat = k) := by
    intro k hk
    constructor
    · intro hEq
      have := congrArg BitVec.toNat (eq_of_beq hEq)
      rw [toNat_ofNat_lt128 (by omega)] at this
      exact this
    · intro hNat
      have hBv : bv = BitVec.ofNat 128 k := by
        apply bitVec_eq_of_toNat_eq
        rw [toNat_ofNat_lt128 (by omega)]; exact hNat
      rw [hBv]; exact beq_self_eq_true _
  have go : ∀ tgt,
      evalSwitchBranches .i8 bv tOther
        [(BitVec.ofNat 128 95, tMatch), (BitVec.ofNat 128 45, tMatch),
         (BitVec.ofNat 128 46, tMatch)] = .ok tgt →
      RunsV2 p post (st d tgt 0 l cm m) →
      RunsV2 p post (st d b i l cm m) := by
    intro tgt hBr hN
    have hStep : evalStepV2 p (st d b i l cm m) = .step (st d tgt 0 l cm m) := by
      rw [evalStepV2_term hBody hBB hStmt hEnd (by rw [hTerm]; rfl)]
      unfold evalTerminatorV2; rw [hTerm]; dsimp only; rw [hPrim]; dsimp only; rw [hBr]; rfl
    exact runsV2_step hStep hN
  cases h1 : (bv == BitVec.ofNat 128 95) with
  | true =>
    refine go tMatch ?_ (hMatch (Or.inl ((bv_eq_iff 95 (by decide)).mp h1)))
    unfold evalSwitchBranches; rw [h95, bne_self_eq_false, hT, h1]; rfl
  | false =>
    have hNe95 : bv.toNat ≠ 95 := fun h => by rw [(bv_eq_iff 95 (by decide)).mpr h] at h1; cases h1
    cases h2 : (bv == BitVec.ofNat 128 45) with
    | true =>
      refine go tMatch ?_ (hMatch (Or.inr (Or.inl ((bv_eq_iff 45 (by decide)).mp h2))))
      unfold evalSwitchBranches
      rw [h95, bne_self_eq_false, hT, h1, ite_bool_false rfl, ite_bool_false rfl]
      unfold evalSwitchBranches; rw [h45, bne_self_eq_false, hT, h2]; rfl
    | false =>
      have hNe45 : bv.toNat ≠ 45 := fun h => by rw [(bv_eq_iff 45 (by decide)).mpr h] at h2; cases h2
      cases h3 : (bv == BitVec.ofNat 128 46) with
      | true =>
        refine go tMatch ?_ (hMatch (Or.inr (Or.inr ((bv_eq_iff 46 (by decide)).mp h3))))
        unfold evalSwitchBranches
        rw [h95, bne_self_eq_false, hT, h1, ite_bool_false rfl, ite_bool_false rfl]
        unfold evalSwitchBranches
        rw [h45, bne_self_eq_false, hT, h2, ite_bool_false rfl, ite_bool_false rfl]
        unfold evalSwitchBranches; rw [h46, bne_self_eq_false, hT, h3]; rfl
      | false =>
        have hNe46 : bv.toNat ≠ 46 := fun h => by rw [(bv_eq_iff 46 (by decide)).mpr h] at h3; cases h3
        refine go tOther ?_ (hOther ⟨hNe95, hNe45, hNe46⟩)
        unfold evalSwitchBranches
        rw [h95, bne_self_eq_false, hT, h1, ite_bool_false rfl, ite_bool_false rfl]
        unfold evalSwitchBranches
        rw [h45, bne_self_eq_false, hT, h2, ite_bool_false rfl, ite_bool_false rfl]
        unfold evalSwitchBranches
        rw [h46, bne_self_eq_false, hT, h3, ite_bool_false rfl, ite_bool_false rfl]
        rfl

theorem step_assert_ovf_ok {p : Program} {body : Body} {bb : BasicBlock}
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

theorem step_assert_bounds_ok {p : Program} {body : Body} {bb : BasicBlock}
    {d b i lid tgt : Nat} {uw : UnwindAction}
    {l l1 : List LocalSlot} {cm : CallerMemory} {m : MemoryState}
    {post : TerminalOut → Prop}
    (hNext : RunsV2 p post (st d tgt 0 l1 cm m))
    (hBody : Trusted.MirSemantics.getElem? p.bodies d = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks b = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements i = none := by rfl)
    (hEnd : Nat.beq i bb.statements.length = true := by rfl)
    (hTerm : bb.terminator = .assert (.move ⟨lid, []⟩) true .boundsCheck tgt uw := by rfl)
    (hEval : evalPrimitiveOperandV2 body.locals l m (.move ⟨lid, []⟩) =
      .ok (Val.bool true, l1, m) := by rfl) :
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

/-! ## Opaque-local-list stepping helpers (for 169-local `body_2`: `sniff_image_kind`) -/

def SlotNonIndirect : LocalSlot → Prop
  | .dead => True
  | .immediate _ => True
  | _ => False

def AllNonIndirect (l : List LocalSlot) : Prop :=
  ∀ k s, Trusted.MirSemantics.getElem? l k = some s → SlotNonIndirect s

theorem dealloc_of_nonIndirect {m : MemoryState} {s : LocalSlot}
    (h : SlotNonIndirect s) : deallocateLocal m s = .ok m := by
  cases s with
  | dead => rfl
  | immediate _ => rfl
  | partialTuple _ => cases h
  | indirect _ => cases h

theorem getElem?_exists_of_lt {α : Type} : ∀ (xs : List α) (k : Nat),
    k < xs.length → ∃ x, Trusted.MirSemantics.getElem? xs k = some x
  | [], _, h => by cases h
  | x :: _, 0, _ => ⟨x, rfl⟩
  | _ :: xs, k + 1, h => getElem?_exists_of_lt xs k (by simp at h; omega)

theorem setElem?_exists_of_lt {α : Type} : ∀ (xs : List α) (k : Nat) (v : α),
    k < xs.length →
    ∃ xs', setElem? xs k v = some xs' ∧
      xs'.length = xs.length ∧
      Trusted.MirSemantics.getElem? xs' k = some v ∧
      (∀ j, j ≠ k → Trusted.MirSemantics.getElem? xs' j = Trusted.MirSemantics.getElem? xs j)
  | [], _, _, h => by cases h
  | _ :: xs, 0, v, _ =>
    ⟨v :: xs, rfl, rfl, rfl, fun j hj => by cases j with | zero => exact False.elim (hj rfl) | succ _ => rfl⟩
  | x :: xs, k + 1, v, h => by
    let ⟨xs', hSet, hLen, hEq, hNe⟩ := setElem?_exists_of_lt xs k v (by simp at h; omega)
    refine ⟨x :: xs', by unfold setElem?; rw [hSet], by simp [hLen], hEq, ?_⟩
    intro j hj
    cases j with
    | zero => rfl
    | succ j' => exact hNe j' (fun h' => hj (congrArg Nat.succ h'))

theorem allNonIndirect_set {l l' : List LocalSlot} {k : Nat} {v : LocalSlot}
    (hAll : AllNonIndirect l) (hV : SlotNonIndirect v)
    (hEq : Trusted.MirSemantics.getElem? l' k = some v)
    (hNe : ∀ j, j ≠ k → Trusted.MirSemantics.getElem? l' j = Trusted.MirSemantics.getElem? l j) :
    AllNonIndirect l' := by
  intro j s hj
  by_cases hjk : j = k
  · subst hjk; rw [hEq] at hj; cases hj; exact hV
  · rw [hNe j hjk] at hj; exact hAll j s hj

theorem liveUninitSlot_nonIndirect (ty : MirTy) : SlotNonIndirect (liveUninitSlot ty) := by
  unfold liveUninitSlot
  cases ty with
  | enum ety => dsimp only; split <;> trivial
  | _ => trivial

/-- Predicate carried through `body_2` (`sniff_image_kind`): all 169 locals are non-indirect,
return slot `0` is initialized-ready, `_1` holds `bytes`, `_2` holds `len`, and every local
without a `storageLive` (bounds/metadata/never temps) stays live immediate. -/
structure Body2Inv (l : List LocalSlot) (ptr : PtrVal) (len : UInt64)
    (livePred : Nat → Prop) : Prop where
  hLen : l.length = 169
  hAll : AllNonIndirect l
  h0 : Trusted.MirSemantics.getElem? l 0 = some (.immediate none)
  h1 : Trusted.MirSemantics.getElem? l 1 = some (im (.slicePtr ptr len))
  h2 : Trusted.MirSemantics.getElem? l 2 = some (im (usz (BitVec.ofNat 128 len.toNat)))
  hLive : ∀ k, livePred k → ∃ o, Trusted.MirSemantics.getElem? l k = some (.immediate o)

theorem step_live_b2 {p : Program} {body : Body} {bb : BasicBlock}
    {d b i lid : Nat} {ty : MirTy} {l : List LocalSlot} {ptr : PtrVal} {len : UInt64}
    {livePred : Nat → Prop} {cm : CallerMemory} {m : MemoryState} {post : TerminalOut → Prop}
    (hInv : Body2Inv l ptr len livePred)
    (hNext : ∀ l',
      Body2Inv l' ptr len (fun k => livePred k ∨ k = lid) →
      (∀ j, j ≠ lid → Trusted.MirSemantics.getElem? l' j = Trusted.MirSemantics.getElem? l j) →
      RunsV2 p post (st d b (i + 1) l' cm m))
    (hBody : Trusted.MirSemantics.getElem? p.bodies d = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks b = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements i = some (.storageLive lid) := by rfl)
    (hTy : Trusted.MirSemantics.getElem? body.locals lid = some ty := by rfl)
    (hGt2 : lid ≥ 3 := by decide)
    (hLt : lid < 169 := by decide) :
    RunsV2 p post (st d b i l cm m) := by
  let ⟨old, hOld⟩ := getElem?_exists_of_lt l lid (by rw [hInv.hLen]; exact hLt)
  let ⟨l', hSet, hLen', hEq', hNe'⟩ :=
    setElem?_exists_of_lt l lid (liveUninitSlot ty) (by rw [hInv.hLen]; exact hLt)
  have hFree := dealloc_of_nonIndirect (m := m) (hInv.hAll lid old hOld)
  have hLiveTy : ∃ o, liveUninitSlot ty = .immediate o := by
    unfold liveUninitSlot
    cases ty with
    | enum ety => dsimp only; split; exact ⟨_, rfl⟩; exact ⟨_, rfl⟩
    | _ => exact ⟨_, rfl⟩
  refine runsV2_step (evalStepV2_storageLive hBody hBB hStmt hTy hOld hSet hFree) ?_
  refine hNext l' ⟨by rw [hLen', hInv.hLen],
    allNonIndirect_set hInv.hAll (liveUninitSlot_nonIndirect ty) hEq' hNe',
    by rw [hNe' 0 (by omega)]; exact hInv.h0,
    by rw [hNe' 1 (by omega)]; exact hInv.h1,
    by rw [hNe' 2 (by omega)]; exact hInv.h2, ?_⟩ hNe'
  intro k hk
  cases hk with
  | inl hk1 =>
    by_cases hkl : k = lid
    · subst hkl; let ⟨o, ho⟩ := hLiveTy; rw [ho] at hEq'; exact ⟨o, hEq'⟩
    · rw [hNe' k hkl]; exact hInv.hLive k hk1
  | inr hkl =>
    subst hkl; let ⟨o, ho⟩ := hLiveTy; rw [ho] at hEq'; exact ⟨o, hEq'⟩

theorem step_dead_b2 {p : Program} {body : Body} {bb : BasicBlock}
    {d b i lid : Nat} {l : List LocalSlot} {ptr : PtrVal} {len : UInt64}
    {livePred : Nat → Prop} {cm : CallerMemory} {m : MemoryState} {post : TerminalOut → Prop}
    (hInv : Body2Inv l ptr len livePred)
    (hNext : ∀ l',
      Body2Inv l' ptr len livePred →
      (∀ j, j ≠ lid → Trusted.MirSemantics.getElem? l' j = Trusted.MirSemantics.getElem? l j) →
      RunsV2 p post (st d b (i + 1) l' cm m))
    (hBody : Trusted.MirSemantics.getElem? p.bodies d = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks b = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements i = some (.storageDead lid) := by rfl)
    (hNotRet : Nat.beq lid 0 = false := by rfl)
    (hNotLive : ¬ livePred lid := by decide)
    (hGt2 : lid ≥ 3 := by decide)
    (hLt : lid < 169 := by decide) :
    RunsV2 p post (st d b i l cm m) := by
  let ⟨old, hOld⟩ := getElem?_exists_of_lt l lid (by rw [hInv.hLen]; exact hLt)
  let ⟨l', hSet, hLen', hEq', hNe'⟩ :=
    setElem?_exists_of_lt l lid .dead (by rw [hInv.hLen]; exact hLt)
  have hFree := dealloc_of_nonIndirect (m := m) (hInv.hAll lid old hOld)
  refine runsV2_step (evalStepV2_storageDead hBody hBB hStmt hNotRet hOld hSet hFree) ?_
  refine hNext l' ⟨by rw [hLen', hInv.hLen],
    allNonIndirect_set (v := .dead) hInv.hAll trivial hEq' hNe',
    by rw [hNe' 0 (by omega)]; exact hInv.h0,
    by rw [hNe' 1 (by omega)]; exact hInv.h1,
    by rw [hNe' 2 (by omega)]; exact hInv.h2, ?_⟩ hNe'
  intro k hk
  have hkl : k ≠ lid := fun h => hNotLive (h ▸ hk)
  rw [hNe' k hkl]
  exact hInv.hLive k hk

theorem step_assign_b2 {p : Program} {body : Body} {bb : BasicBlock}
    {d b i lid : Nat} {rv : Rvalue} {ty : MirTy} {v : Val}
    {l l1 : List LocalSlot} {ptr : PtrVal} {len : UInt64}
    {livePred : Nat → Prop} {cm : CallerMemory} {m : MemoryState} {post : TerminalOut → Prop}
    (hInv1 : Body2Inv l1 ptr len livePred)
    (hLiveDst : ∃ o, Trusted.MirSemantics.getElem? l1 lid = some (.immediate o))
    (hRv : evalRvalueV2 body.locals l m ty rv = .ok (v, l1, m))
    (hChk : checkValV2 v ty = true)
    (hHaz : checkAssignCopyHazardV2 body.locals l m (.local lid) ty rv = .ok ())
    (hNext : ∀ l2,
      Body2Inv l2 ptr len livePred →
      Trusted.MirSemantics.getElem? l2 lid = some (im v) →
      (∀ j, j ≠ lid → Trusted.MirSemantics.getElem? l2 j = Trusted.MirSemantics.getElem? l1 j) →
      RunsV2 p post (st d b (i + 1) l2 cm m))
    (hBody : Trusted.MirSemantics.getElem? p.bodies d = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks b = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements i = some (.assign ⟨lid, []⟩ rv) := by rfl)
    (hTy : placeStaticTyV2 body.locals ⟨lid, []⟩ = some ty := by rfl)
    (hGt2 : lid ≥ 3 := by decide)
    (hLt : lid < 169 := by decide) :
    RunsV2 p post (st d b i l cm m) := by
  let ⟨old, hOld⟩ := hLiveDst
  let ⟨l2, hSet, hLen2, hEq2, hNe2⟩ :=
    setElem?_exists_of_lt l1 lid (im v) (by rw [hInv1.hLen]; exact hLt)
  refine runsV2_step
    (evalStepV2_assign_local hBody hBB hStmt hTy hRv
      (writePlaceDestV2_imm hChk hOld hSet) hHaz) ?_
  refine hNext l2 ⟨by rw [hLen2, hInv1.hLen],
    allNonIndirect_set (v := im v) hInv1.hAll trivial hEq2 hNe2,
    by rw [hNe2 0 (by omega)]; exact hInv1.h0,
    by rw [hNe2 1 (by omega)]; exact hInv1.h1,
    by rw [hNe2 2 (by omega)]; exact hInv1.h2, ?_⟩ hEq2 hNe2
  intro k hk
  by_cases hkl : k = lid
  · subst hkl; exact ⟨some v, hEq2⟩
  · rw [hNe2 k hkl]; exact hInv1.hLive k hk

theorem step_switch_bool_b2 {p : Program} {body : Body} {bb : BasicBlock}
    {d b i discrLid tFalse tTrue : Nat} {cond : Bool}
    {l : List LocalSlot} {ptr : PtrVal} {len : UInt64}
    {livePred : Nat → Prop} {cm : CallerMemory} {m : MemoryState} {post : TerminalOut → Prop}
    (hInv : Body2Inv l ptr len livePred)
    (hSlot : Trusted.MirSemantics.getElem? l discrLid = some (im (.bool cond)))
    (hF : ∀ l1, Body2Inv l1 ptr len livePred →
      (∀ j, j ≠ discrLid → Trusted.MirSemantics.getElem? l1 j = Trusted.MirSemantics.getElem? l j) →
      cond = false → RunsV2 p post (st d tFalse 0 l1 cm m))
    (hT : ∀ l1, Body2Inv l1 ptr len livePred →
      (∀ j, j ≠ discrLid → Trusted.MirSemantics.getElem? l1 j = Trusted.MirSemantics.getElem? l j) →
      cond = true → RunsV2 p post (st d tTrue 0 l1 cm m))
    (hBody : Trusted.MirSemantics.getElem? p.bodies d = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks b = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements i = none := by rfl)
    (hEnd : Nat.beq i bb.statements.length = true := by rfl)
    (hTerm : bb.terminator = .switchInt (.move ⟨discrLid, []⟩)
      (.mk [(BitVec.ofNat 128 0, tFalse)] tTrue) := by rfl)
    (hTy : Trusted.MirSemantics.getElem? body.locals discrLid = some MirTy.bool := by rfl)
    (hGt2 : discrLid ≥ 3 := by decide)
    (hLt : discrLid < 169 := by decide) :
    RunsV2 p post (st d b i l cm m) := by
  let ⟨l1, hSet, hLen1, hEq1, hNe1⟩ :=
    setElem?_exists_of_lt l discrLid (.immediate none) (by rw [hInv.hLen]; exact hLt)
  have hInv1 : Body2Inv l1 ptr len livePred :=
    ⟨by rw [hLen1, hInv.hLen],
     allNonIndirect_set (v := .immediate none) hInv.hAll trivial hEq1 hNe1,
     by rw [hNe1 0 (by omega)]; exact hInv.h0,
     by rw [hNe1 1 (by omega)]; exact hInv.h1,
     by rw [hNe1 2 (by omega)]; exact hInv.h2,
     fun k hk => by
       by_cases hkl : k = discrLid
       · subst hkl; exact ⟨none, hEq1⟩
       · rw [hNe1 k hkl]; exact hInv.hLive k hk⟩
  have hPrim : evalPrimitiveOperandV2 body.locals l m (.move ⟨discrLid, []⟩) =
      .ok (.bool cond, l1, m) := by
    unfold evalPrimitiveOperandV2 evalOperandToSlotV2 readPlaceV2
    dsimp only; rw [hTy, hSlot]; dsimp only [liveUninitSlot]; rw [hSet]; rfl
  cases hC : cond with
  | false =>
    subst hC
    exact runsV2_step (evalStepV2_switchInt_bool hBody hBB hStmt hEnd hTerm hPrim rfl)
      (hF l1 hInv1 hNe1 rfl)
  | true =>
    subst hC
    exact runsV2_step (evalStepV2_switchInt_bool hBody hBB hStmt hEnd hTerm hPrim rfl)
      (hT l1 hInv1 hNe1 rfl)

theorem step_assert_bounds_b2 {p : Program} {body : Body} {bb : BasicBlock}
    {d b i condLid tgt : Nat} {uw : UnwindAction}
    {l : List LocalSlot} {ptr : PtrVal} {len : UInt64}
    {livePred : Nat → Prop} {cm : CallerMemory} {m : MemoryState} {post : TerminalOut → Prop}
    (hInv : Body2Inv l ptr len livePred)
    (hSlot : Trusted.MirSemantics.getElem? l condLid = some (im (.bool true)))
    (hNext : ∀ l1, Body2Inv l1 ptr len livePred →
      (∀ j, j ≠ condLid → Trusted.MirSemantics.getElem? l1 j = Trusted.MirSemantics.getElem? l j) →
      RunsV2 p post (st d tgt 0 l1 cm m))
    (hBody : Trusted.MirSemantics.getElem? p.bodies d = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks b = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements i = none := by rfl)
    (hEnd : Nat.beq i bb.statements.length = true := by rfl)
    (hTerm : bb.terminator = .assert (.move ⟨condLid, []⟩) true .boundsCheck tgt uw := by rfl)
    (hTy : Trusted.MirSemantics.getElem? body.locals condLid = some MirTy.bool := by rfl)
    (hGt2 : condLid ≥ 3 := by decide)
    (hLt : condLid < 169 := by decide) :
    RunsV2 p post (st d b i l cm m) := by
  let ⟨l1, hSet, hLen1, hEq1, hNe1⟩ :=
    setElem?_exists_of_lt l condLid (.immediate none) (by rw [hInv.hLen]; exact hLt)
  have hInv1 : Body2Inv l1 ptr len livePred :=
    ⟨by rw [hLen1, hInv.hLen],
     allNonIndirect_set (v := .immediate none) hInv.hAll trivial hEq1 hNe1,
     by rw [hNe1 0 (by omega)]; exact hInv.h0,
     by rw [hNe1 1 (by omega)]; exact hInv.h1,
     by rw [hNe1 2 (by omega)]; exact hInv.h2,
     fun k hk => by
       by_cases hkl : k = condLid
       · subst hkl; exact ⟨none, hEq1⟩
       · rw [hNe1 k hkl]; exact hInv.hLive k hk⟩
  have hPrim : evalPrimitiveOperandV2 body.locals l m (.move ⟨condLid, []⟩) =
      .ok (.bool true, l1, m) := by
    unfold evalPrimitiveOperandV2 evalOperandToSlotV2 readPlaceV2
    dsimp only; rw [hTy, hSlot]; dsimp only [liveUninitSlot]; rw [hSet]; rfl
  exact runsV2_step (evalStepV2_assert_bool_ok hBody hBB hStmt hEnd hTerm hPrim)
    (hNext l1 hInv1 hNe1)

theorem nat_xor_eq_zero_iff {x y : Nat} : Nat.xor x y = 0 ↔ x = y := by
  constructor
  · intro h
    apply Nat.eq_of_testBit_eq
    intro i
    have hi : (x ^^^ y).testBit i = false := by
      change (Nat.xor x y).testBit i = false
      rw [h]; exact Nat.zero_testBit i
    rw [Nat.testBit_xor] at hi
    cases hx : x.testBit i <;> cases hy : y.testBit i <;> simp [hx, hy] at hi ⊢
  · intro h; subst h
    apply Nat.eq_of_testBit_eq
    intro i; simp

theorem writePlaceDestV2_live {l l' : List LocalSlot} {m : MemoryState}
    {lid : LocalId} {ty : MirTy} {v : Val} {old : LocalSlot}
    (hChk : checkValV2 v ty = true)
    (hOld : Trusted.MirSemantics.getElem? l lid = some old)
    (hLive : (∃ o, old = .immediate o) ∨ (∃ fs, old = .partialTuple fs))
    (hSet : setElem? l lid (LocalSlot.immediate (some v)) = some l') :
    writePlaceDestV2 l m (.local lid) ty v = .ok (l', m) := by
  unfold writePlaceDestV2
  rw [ite_bool_false (by rw [hChk]; rfl)]
  dsimp only
  rw [hOld]
  rcases hLive with ⟨o, rfl⟩ | ⟨fs, rfl⟩
  · dsimp only; rw [hSet]
  · dsimp only; rw [hSet]

theorem step_assign_binop_live {p : Program} {body : Body} {bb : BasicBlock}
    {d b i lid : Nat} {op : BinOp} {opL opR : Operand} {ty : MirTy}
    {vL vR res : Val} {l l1 l2 l3 : List LocalSlot} {old : LocalSlot}
    {cm : CallerMemory} {m : MemoryState} {post : TerminalOut → Prop}
    (hOp : evalBinOp op vL vR = .ok res)
    (hChk : checkValV2 res ty = true)
    (hLive : (∃ o, old = .immediate o) ∨ (∃ fs, old = .partialTuple fs))
    (hNext : RunsV2 p post (st d b (i + 1) l3 cm m))
    (hBody : Trusted.MirSemantics.getElem? p.bodies d = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks b = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements i =
      some (.assign ⟨lid, []⟩ (.binaryOp op opL opR)) := by rfl)
    (hTy : placeStaticTyV2 body.locals ⟨lid, []⟩ = some ty := by rfl)
    (hNotOff : op ≠ .offset := by intro h; cases h)
    (hL : evalPrimitiveOperandV2 body.locals l m opL = .ok (vL, l1, m) := by rfl)
    (hR : evalPrimitiveOperandV2 body.locals l1 m opR = .ok (vR, l2, m) := by rfl)
    (hOld : Trusted.MirSemantics.getElem? l2 lid = some old := by rfl)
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
      (writePlaceDestV2_live hChk hOld hLive hSet) hHaz)
    hNext

/-! ## High-level `body_2` (`sniff_image_kind`) macro-step lemmas -/

def optionImageKindTy : MirTy :=
  .adtEnum {
    id := 44302123,
    size := 1,
    alignLog2 := 0,
    discrWidth := .isize,
    discrSigned := true,
    discriminants := [0, 1],
    tagOffset := 0,
    tagWidth := .i8,
    tagSigned := false,
    tagValidStart := 255,
    tagValidEnd := 4,
    encoding := .niche 1 0 0 255
  } [
    .struct_ ⟨2922510900, 1, 0, []⟩ [],
    .struct_ ⟨3690362380, 1, 0, [0]⟩ [.enum Spec.imageKindEnumTy]
  ]

def slotNonIndirectBool : LocalSlot → Bool
  | .dead => true
  | .immediate _ => true
  | _ => false

theorem allNonIndirect_of_all : ∀ {l : List LocalSlot},
    l.all slotNonIndirectBool = true → AllNonIndirect l
  | [], _, k, _, h => by cases k <;> cases h
  | s :: ls, hAll, k, s', hk => by
    change (slotNonIndirectBool s && ls.all slotNonIndirectBool) = true at hAll
    cases hs : slotNonIndirectBool s with
    | false => rw [hs] at hAll; cases hAll
    | true =>
      rw [hs] at hAll
      cases k with
      | zero =>
        cases hk
        cases s with
        | dead => trivial
        | immediate _ => trivial
        | partialTuple _ => cases hs
        | indirect _ => cases hs
      | succ k' => exact allNonIndirect_of_all hAll k' s' hk

theorem body2Inv_mono {l : List LocalSlot} {ptr : PtrVal} {len : UInt64}
    {P Q : Nat → Prop} (hInv : Body2Inv l ptr len P) (hImp : ∀ k, Q k → P k) :
    Body2Inv l ptr len Q :=
  ⟨hInv.hLen, hInv.hAll, hInv.h0, hInv.h1, hInv.h2, fun k hk => hInv.hLive k (hImp k hk)⟩

theorem step_assign_unit_b2 {p : Program} {body : Body} {bb : BasicBlock}
    {d b i lid : Nat} {l : List LocalSlot} {ptr : PtrVal} {len : UInt64}
    {livePred : Nat → Prop} {cm : CallerMemory} {m : MemoryState} {post : TerminalOut → Prop}
    (hInv : Body2Inv l ptr len livePred)
    (hNext : ∀ l', Body2Inv l' ptr len livePred →
      RunsV2 p post (st d b (i + 1) l' cm m))
    (hBody : Trusted.MirSemantics.getElem? p.bodies d = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks b = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements i =
      some (.assign ⟨lid, []⟩ (.use (.constant ⟨.unit, .zeroSized⟩))) := by rfl)
    (hTy : placeStaticTyV2 body.locals ⟨lid, []⟩ = some .unit := by rfl)
    (hLive : livePred lid := by decide)
    (hGt2 : lid ≥ 3 := by decide)
    (hLt : lid < 169 := by decide) :
    RunsV2 p post (st d b i l cm m) := by
  exact step_assign_b2 hInv (hInv.hLive lid hLive) rfl rfl rfl
    (fun l' hInv' _ _ => hNext l' hInv') hBody hBB hStmt hTy hGt2 hLt

/-- Step the 6-statement section length check (`storageLive g; storageLive cond;
storageLive tmp; tmp = copy _2; cond = (move tmp >= K); switchInt`). -/
theorem step_len_ge_b2 {p : Program} {body : Body} {bb : BasicBlock}
    {d b i gLid condLid tmpLid k tFail tPass : Nat}
    {l : List LocalSlot} {ptr : PtrVal} {len : UInt64}
    {livePred : Nat → Prop} {cm : CallerMemory} {post : TerminalOut → Prop}
    (hv : SliceU8Valid cm ptr len)
    (hInv : Body2Inv l ptr len livePred)
    (hFail : ∀ l', Body2Inv l' ptr len (fun x => livePred x ∨ x = gLid) →
      len.toNat < k → RunsV2 p post (st d tFail 0 l' cm (entryMemoryWithCaller cm)))
    (hPass : ∀ l', Body2Inv l' ptr len (fun x => livePred x ∨ x = gLid) →
      k ≤ len.toNat → RunsV2 p post (st d tPass 0 l' cm (entryMemoryWithCaller cm)))
    (hBody : Trusted.MirSemantics.getElem? p.bodies d = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks b = some bb := by rfl)
    (hS0 : Trusted.MirSemantics.getElem? bb.statements i = some (.storageLive gLid) := by rfl)
    (hS1 : Trusted.MirSemantics.getElem? bb.statements (i + 1) = some (.storageLive condLid) := by rfl)
    (hS2 : Trusted.MirSemantics.getElem? bb.statements (i + 2) = some (.storageLive tmpLid) := by rfl)
    (hS3 : Trusted.MirSemantics.getElem? bb.statements (i + 3) =
      some (.assign ⟨tmpLid, []⟩ (.use (.copy ⟨2, []⟩))) := by rfl)
    (hS4 : Trusted.MirSemantics.getElem? bb.statements (i + 4) =
      some (.assign ⟨condLid, []⟩
        (.binaryOp .ge (.move ⟨tmpLid, []⟩)
          (.constant ⟨.int .isize false, .scalar (BitVec.ofNat 128 k)⟩))) := by rfl)
    (hS5 : Trusted.MirSemantics.getElem? bb.statements (i + 5) = none := by rfl)
    (hEnd : Nat.beq (i + 5) bb.statements.length = true := by rfl)
    (hTerm : bb.terminator = .switchInt (.move ⟨condLid, []⟩)
      (.mk [(BitVec.ofNat 128 0, tFail)] tPass) := by rfl)
    (hTy2 : Trusted.MirSemantics.getElem? body.locals 2 = some (.int .isize false) := by rfl)
    (hTyG : Trusted.MirSemantics.getElem? body.locals gLid = some .unit := by rfl)
    (hTyC : Trusted.MirSemantics.getElem? body.locals condLid = some .bool := by rfl)
    (hTyT : Trusted.MirSemantics.getElem? body.locals tmpLid = some (.int .isize false) := by rfl)
    (hK : k < 2 ^ 64 := by decide)
    (hG : gLid ≥ 3 ∧ gLid < 169 := by decide)
    (hCond : condLid ≥ 3 ∧ condLid < 169 ∧ condLid ≠ gLid := by decide)
    (hTmp : tmpLid ≥ 3 ∧ tmpLid < 169 ∧ tmpLid ≠ gLid ∧ tmpLid ≠ condLid := by decide) :
    RunsV2 p post (st d b i l cm (entryMemoryWithCaller cm)) := by
  have hLenLt64 : len.toNat < 2 ^ 64 := Nat.lt_trans hv.hLenLt isizeMaxBytes_lt_pow64
  have hLenT := trunc_ofNat_u64 (w := .isize) rfl hLenLt64
  have hKT := trunc_ofNat_u64 (w := .isize) rfl hK
  refine step_live_b2 hInv (fun l1 hInv1 _ => ?_) hBody hBB hS0 hTyG hG.1 hG.2
  refine step_live_b2 hInv1 (fun l2 hInv2 _ => ?_) hBody hBB hS1 hTyC hCond.1 hCond.2.1
  refine step_live_b2 hInv2 (fun l3 hInv3 _ => ?_) hBody hBB hS2 hTyT hTmp.1 hTmp.2.1
  have hRv3 : evalRvalueV2 body.locals l3 (entryMemoryWithCaller cm) (.int .isize false)
      (.use (.copy ⟨2, []⟩)) =
      .ok (usz (BitVec.ofNat 128 len.toNat), l3, entryMemoryWithCaller cm) := by
    unfold evalRvalueV2 evalOperandToSlotV2 readPlaceV2
    dsimp only; rw [hTy2, hInv3.h2]; rfl
  have hHaz3 : checkAssignCopyHazardV2 body.locals l3 (entryMemoryWithCaller cm)
      (.local tmpLid) (.int .isize false) (.use (.copy ⟨2, []⟩)) = .ok () := rfl
  refine step_assign_b2 hInv3 (hInv3.hLive tmpLid (Or.inr rfl)) hRv3
    (checkVal_uint hLenT) hHaz3 (fun l4 hInv4 hTmpVal _ => ?_)
    hBody hBB hS3 (by unfold placeStaticTyV2; rw [hTyT]) hTmp.1 hTmp.2.1
  let ⟨l5, hSet5, hLen5, hEq5, hNe5⟩ :=
    setElem?_exists_of_lt l4 tmpLid (.immediate none) (by rw [hInv4.hLen]; exact hTmp.2.1)
  have hInv5 : Body2Inv l5 ptr len (fun x => livePred x ∨ x = gLid) :=
    ⟨by rw [hLen5, hInv4.hLen],
     allNonIndirect_set (v := .immediate none) hInv4.hAll trivial hEq5 hNe5,
     by rw [hNe5 0 (by omega)]; exact hInv4.h0,
     by rw [hNe5 1 (by omega)]; exact hInv4.h1,
     by rw [hNe5 2 (by omega)]; exact hInv4.h2,
     fun x hx => by
       by_cases hxt' : x = tmpLid
       · subst hxt'; exact ⟨none, hEq5⟩
       · rw [hNe5 x hxt']; exact hInv4.hLive x (Or.inl (Or.inl hx))⟩
  have hCondLive5 : ∃ o, Trusted.MirSemantics.getElem? l5 condLid = some (.immediate o) := by
    rw [hNe5 condLid (fun h => hTmp.2.2.2 h.symm)]
    exact hInv4.hLive condLid (Or.inl (Or.inr rfl))
  have hOpL : evalPrimitiveOperandV2 body.locals l4 (entryMemoryWithCaller cm)
      (.move ⟨tmpLid, []⟩) =
      .ok (usz (BitVec.ofNat 128 len.toNat), l5, entryMemoryWithCaller cm) := by
    unfold evalPrimitiveOperandV2 evalOperandToSlotV2 readPlaceV2
    dsimp only; rw [hTyT, hTmpVal]; dsimp only [liveUninitSlot]; rw [hSet5]; rfl
  have hOpR : evalPrimitiveOperandV2 body.locals l5 (entryMemoryWithCaller cm)
      (.constant ⟨.int .isize false, .scalar (BitVec.ofNat 128 k)⟩) =
      .ok (usz (BitVec.ofNat 128 k), l5, entryMemoryWithCaller cm) := by
    unfold evalPrimitiveOperandV2 evalOperandToSlotV2 evalConstLit
    dsimp only; rw [hKT, bne_self_eq_false]; rfl
  have hGe := (evalBinOp_cmp_uint hLenT hKT).2.2.2.1
  have hRv4 : evalRvalueV2 body.locals l4 (entryMemoryWithCaller cm) .bool
      (.binaryOp .ge (.move ⟨tmpLid, []⟩)
        (.constant ⟨.int .isize false, .scalar (BitVec.ofNat 128 k)⟩)) =
      .ok (.bool (decide ((BitVec.ofNat 128 len.toNat).toNat ≥ (BitVec.ofNat 128 k).toNat)),
        l5, entryMemoryWithCaller cm) := by
    unfold evalRvalueV2; dsimp only; rw [hOpL]; dsimp only; rw [hOpR]; dsimp only; rw [hGe]
  refine step_assign_b2 hInv5 hCondLive5 hRv4 rfl rfl
    (fun l6 hInv6 hCondVal _ => ?_) hBody hBB hS4
    (by unfold placeStaticTyV2; rw [hTyC]) hCond.1 hCond.2.1
  refine step_switch_bool_b2 hInv6 hCondVal
    (fun l7 hInv7 _ hF => hFail l7 hInv7 (by
      rw [toNat_ofNat_lt128 hLenLt64, toNat_ofNat_lt128 hK] at hF
      have : ¬ (len.toNat ≥ k) := of_decide_eq_false hF
      omega))
    (fun l7 hInv7 _ hT => hPass l7 hInv7 (by
      rw [toNat_ofNat_lt128 hLenLt64, toNat_ofNat_lt128 hK] at hT
      exact of_decide_eq_true hT))
    hBody hBB hS5 hEnd hTerm hTyC hCond.1 hCond.2.1

theorem readPlaceV2_local_copy {bl : List MirTy} {l : List LocalSlot} {m : MemoryState}
    {lid : Nat} {ty : MirTy} {v : Val}
    (hTy : Trusted.MirSemantics.getElem? bl lid = some ty)
    (hSlot : Trusted.MirSemantics.getElem? l lid = some (im v))
    (hSupp : isSupportedV2LocalTy ty = true) :
    readPlaceV2 bl l m false ⟨lid, []⟩ = .ok (ty, some v, l, m) := by
  unfold readPlaceV2
  rw [hTy, hSlot]
  dsimp only
  rw [hSupp]
  rfl

theorem readPlaceV2_local_move {bl : List MirTy} {l l' : List LocalSlot} {m : MemoryState}
    {lid : Nat} {ty : MirTy} {v : Val}
    (hTy : Trusted.MirSemantics.getElem? bl lid = some ty)
    (hSlot : Trusted.MirSemantics.getElem? l lid = some (im v))
    (hSupp : isSupportedV2LocalTy ty = true)
    (hSet : setElem? l lid (liveUninitSlot ty) = some l') :
    readPlaceV2 bl l m true ⟨lid, []⟩ = .ok (ty, some v, l', m) := by
  unfold readPlaceV2
  rw [hTy, hSlot]
  dsimp only
  rw [hSupp]
  rw [ite_bool_false (by rfl), ite_bool_true rfl, hSet]

/-- Step one 2-block `bytes[idxVal] == byteVal` check in `body_2` starting at statement `i`
of `bCheck` (`storageLive eqLid; storageLive bLid; storageLive idxLid; idxLid = idxVal;
metaLid = ptrMetadata(_1); bndLid = idxLid < metaLid; assert bounds -> bCmp;
bLid = (*_1)[idxLid]; eqLid = bLid == byteVal; switchInt`). -/
theorem step_byte_eq_b2 {p : Program} {body : Body} {bb1 bb2 : BasicBlock}
    {d bCheck bCmp i eqLid bLid idxLid metaLid bndLid idxVal byteVal tFalse tTrue : Nat}
    {l : List LocalSlot} {ptr : PtrVal} {len : UInt64}
    {livePred : Nat → Prop} {cm : CallerMemory} {post : TerminalOut → Prop}
    (hv : SliceU8Valid cm ptr len)
    (hInv : Body2Inv l ptr len livePred)
    (hIdxLt : idxVal < len.toNat)
    (hFalse : ∀ l', Body2Inv l' ptr len livePred →
      Spec.byteAt cm ptr idxVal ≠ byteVal →
      RunsV2 p post (st d tFalse 0 l' cm (entryMemoryWithCaller cm)))
    (hTrue : ∀ l', Body2Inv l' ptr len livePred →
      Spec.byteAt cm ptr idxVal = byteVal →
      RunsV2 p post (st d tTrue 0 l' cm (entryMemoryWithCaller cm)))
    (hBody : Trusted.MirSemantics.getElem? p.bodies d = some body := by rfl)
    (hBB1 : Trusted.MirSemantics.getElem? body.basicBlocks bCheck = some bb1 := by rfl)
    (hBB2 : Trusted.MirSemantics.getElem? body.basicBlocks bCmp = some bb2 := by rfl)
    (hS0 : Trusted.MirSemantics.getElem? bb1.statements i = some (.storageLive eqLid) := by rfl)
    (hS1 : Trusted.MirSemantics.getElem? bb1.statements (i + 1) = some (.storageLive bLid) := by rfl)
    (hS2 : Trusted.MirSemantics.getElem? bb1.statements (i + 2) = some (.storageLive idxLid) := by rfl)
    (hS3 : Trusted.MirSemantics.getElem? bb1.statements (i + 3) =
      some (.assign ⟨idxLid, []⟩
        (.use (.constant ⟨.int .isize false, .scalar (BitVec.ofNat 128 idxVal)⟩))) := by rfl)
    (hS4 : Trusted.MirSemantics.getElem? bb1.statements (i + 4) =
      some (.assign ⟨metaLid, []⟩ (.unaryOp .ptrMetadata (.copy ⟨1, []⟩))) := by rfl)
    (hS5 : Trusted.MirSemantics.getElem? bb1.statements (i + 5) =
      some (.assign ⟨bndLid, []⟩
        (.binaryOp .lt (.copy ⟨idxLid, []⟩) (.copy ⟨metaLid, []⟩))) := by rfl)
    (hS6 : Trusted.MirSemantics.getElem? bb1.statements (i + 6) = none := by rfl)
    (hEnd1 : Nat.beq (i + 6) bb1.statements.length = true := by rfl)
    (hTerm1 : bb1.terminator =
      .assert (.move ⟨bndLid, []⟩) true .boundsCheck bCmp .continue_ := by rfl)
    (hC0 : Trusted.MirSemantics.getElem? bb2.statements 0 =
      some (.assign ⟨bLid, []⟩ (.use (.copy ⟨1, [.deref, .index idxLid]⟩))) := by rfl)
    (hC1 : Trusted.MirSemantics.getElem? bb2.statements 1 =
      some (.assign ⟨eqLid, []⟩
        (.binaryOp .eq (.move ⟨bLid, []⟩)
          (.constant ⟨.int .i8 false, .scalar (BitVec.ofNat 128 byteVal)⟩))) := by rfl)
    (hC2 : Trusted.MirSemantics.getElem? bb2.statements 2 = none := by rfl)
    (hEnd2 : Nat.beq 2 bb2.statements.length = true := by rfl)
    (hTerm2 : bb2.terminator = .switchInt (.move ⟨eqLid, []⟩)
      (.mk [(BitVec.ofNat 128 0, tFalse)] tTrue) := by rfl)
    (hTy1 : Trusted.MirSemantics.getElem? body.locals 1 =
      some (.ref .shared (.slice (.int .i8 false))) := by rfl)
    (hTyEq : Trusted.MirSemantics.getElem? body.locals eqLid = some .bool := by rfl)
    (hTyB : Trusted.MirSemantics.getElem? body.locals bLid = some (.int .i8 false) := by rfl)
    (hTyIdx : Trusted.MirSemantics.getElem? body.locals idxLid = some (.int .isize false) := by rfl)
    (hTyMeta : Trusted.MirSemantics.getElem? body.locals metaLid = some (.int .isize false) := by rfl)
    (hTyBnd : Trusted.MirSemantics.getElem? body.locals bndLid = some .bool := by rfl)
    (hByteLt : byteVal < 256 := by decide)
    (hMetaLive : livePred metaLid := by decide)
    (hBndLive : livePred bndLid := by decide)
    (hIds : eqLid ≥ 3 ∧ eqLid < 169 ∧ bLid ≥ 3 ∧ bLid < 169 ∧
            idxLid ≥ 3 ∧ idxLid < 169 ∧ metaLid ≥ 3 ∧ metaLid < 169 ∧
            bndLid ≥ 3 ∧ bndLid < 169 ∧
            bLid ≠ eqLid ∧ idxLid ≠ eqLid ∧ idxLid ≠ bLid ∧
            metaLid ≠ idxLid ∧ metaLid ≠ bLid ∧ metaLid ≠ eqLid ∧
            bndLid ≠ idxLid ∧ bndLid ≠ bLid ∧ bndLid ≠ eqLid ∧ bndLid ≠ metaLid := by decide) :
    RunsV2 p post (st d bCheck i l cm (entryMemoryWithCaller cm)) := by
  have hLenLt64 : len.toNat < 2 ^ 64 := Nat.lt_trans hv.hLenLt isizeMaxBytes_lt_pow64
  have hIdxLt64 : idxVal < 2 ^ 64 := Nat.lt_trans hIdxLt hLenLt64
  have hLenT := trunc_ofNat_u64 (w := .isize) rfl hLenLt64
  have hIdxT := trunc_ofNat_u64 (w := .isize) rfl hIdxLt64
  have hByteT := trunc_ofNat_u8 hByteLt
  let ⟨_, _, _, _, _, _, _, _, _, _, _, hActualLt⟩ := hv.byteAt_eq hIdxLt
  have hActualT := trunc_ofNat_u8 hActualLt
  refine step_live_b2 hInv (fun l1 hInv1 _ => ?_) hBody hBB1 hS0 hTyEq hIds.1 hIds.2.1
  refine step_live_b2 hInv1 (fun l2 hInv2 _ => ?_) hBody hBB1 hS1 hTyB hIds.2.2.1 hIds.2.2.2.1
  refine step_live_b2 hInv2 (fun l3 hInv3 _ => ?_) hBody hBB1 hS2 hTyIdx hIds.2.2.2.2.1 hIds.2.2.2.2.2.1
  have hRv3 : evalRvalueV2 body.locals l3 (entryMemoryWithCaller cm) (.int .isize false)
      (.use (.constant ⟨.int .isize false, .scalar (BitVec.ofNat 128 idxVal)⟩)) =
      .ok (usz (BitVec.ofNat 128 idxVal), l3, entryMemoryWithCaller cm) := by
    unfold evalRvalueV2 evalOperandToSlotV2 evalConstLit
    dsimp only; rw [hIdxT, bne_self_eq_false]; rfl
  refine step_assign_b2 hInv3 (hInv3.hLive idxLid (Or.inr rfl)) hRv3
    (checkVal_uint hIdxT) rfl
    (fun l4 hInv4 hIdxVal _ => ?_) hBody hBB1 hS3 (by unfold placeStaticTyV2; rw [hTyIdx])
    hIds.2.2.2.2.1 hIds.2.2.2.2.2.1
  have hRv4 : evalRvalueV2 body.locals l4 (entryMemoryWithCaller cm) (.int .isize false)
      (.unaryOp .ptrMetadata (.copy ⟨1, []⟩)) =
      .ok (usz (BitVec.ofNat 128 len.toNat), l4, entryMemoryWithCaller cm) := by
    have hRd := readPlaceV2_local_copy (m := entryMemoryWithCaller cm) hTy1 hInv4.h1 rfl
    unfold evalRvalueV2 evalOperandToSlotV2
    dsimp only; rw [hRd]; dsimp only; rw [hv.hRef, hLenT]; rfl
  refine step_assign_b2 hInv4 (hInv4.hLive metaLid (Or.inl (Or.inl (Or.inl hMetaLive)))) hRv4
    (checkVal_uint hLenT) rfl
    (fun l5 hInv5 hMetaVal hNe5 => ?_) hBody hBB1 hS4 (by unfold placeStaticTyV2; rw [hTyMeta])
    hIds.2.2.2.2.2.2.1 hIds.2.2.2.2.2.2.2.1
  have hIdxVal5 : Trusted.MirSemantics.getElem? l5 idxLid = some (im (usz (BitVec.ofNat 128 idxVal))) := by
    rw [hNe5 idxLid (fun h => hIds.2.2.2.2.2.2.2.2.2.2.2.2.2.1 h.symm)]; exact hIdxVal
  have hLtOk : evalBinOp .lt (usz (BitVec.ofNat 128 idxVal)) (usz (BitVec.ofNat 128 len.toNat)) =
      .ok (.bool true) := by
    rw [(evalBinOp_cmp_uint hIdxT hLenT).1, toNat_ofNat_lt128 hIdxLt64, toNat_ofNat_lt128 hLenLt64,
      decide_eq_true hIdxLt]
  have hRv5 : evalRvalueV2 body.locals l5 (entryMemoryWithCaller cm) .bool
      (.binaryOp .lt (.copy ⟨idxLid, []⟩) (.copy ⟨metaLid, []⟩)) =
      .ok (.bool true, l5, entryMemoryWithCaller cm) := by
    have hRd1 := readPlaceV2_local_copy (m := entryMemoryWithCaller cm) hTyIdx hIdxVal5 rfl
    have hRd2 := readPlaceV2_local_copy (m := entryMemoryWithCaller cm) hTyMeta hMetaVal rfl
    have hPrim : isPrimitiveReadableTy (.int .isize false) = true := rfl
    unfold evalRvalueV2 evalPrimitiveOperandV2 evalOperandToSlotV2
    dsimp only; rw [hRd1]; dsimp only; rw [hPrim, ite_bool_false (by rfl)]
    dsimp only; rw [hRd2]; dsimp only; rw [hPrim, ite_bool_false (by rfl)]
    dsimp only; rw [hLtOk]
  refine step_assign_b2 hInv5 (hInv5.hLive bndLid (Or.inl (Or.inl (Or.inl hBndLive)))) hRv5
    rfl rfl
    (fun l6 hInv6 hBndVal hNe6 => ?_) hBody hBB1 hS5 (by unfold placeStaticTyV2; rw [hTyBnd])
    hIds.2.2.2.2.2.2.2.2.1 hIds.2.2.2.2.2.2.2.2.2.1
  have hIdxVal6 : Trusted.MirSemantics.getElem? l6 idxLid = some (im (usz (BitVec.ofNat 128 idxVal))) := by
    rw [hNe6 idxLid (fun h => hIds.2.2.2.2.2.2.2.2.2.2.2.2.2.2.2.2.1 h.symm)]; exact hIdxVal5
  refine step_assert_bounds_b2 hInv6 hBndVal
    (fun l7 hInv7 hNe7 => ?_) hBody hBB1 hS6 hEnd1 hTerm1 hTyBnd
    hIds.2.2.2.2.2.2.2.2.1 hIds.2.2.2.2.2.2.2.2.2.1
  have hIdxVal7 : Trusted.MirSemantics.getElem? l7 idxLid = some (im (usz (BitVec.ofNat 128 idxVal))) := by
    rw [hNe7 idxLid (fun h => hIds.2.2.2.2.2.2.2.2.2.2.2.2.2.2.2.2.1 h.symm)]; exact hIdxVal6
  have hRead := readPlaceV2_slice_index hv hIdxLt hTy1 hInv7.h1 hTyIdx hIdxVal7
  have hRvC0 : evalRvalueV2 body.locals l7 (entryMemoryWithCaller cm) (.int .i8 false)
      (.use (.copy ⟨1, [.deref, .index idxLid]⟩)) =
      .ok (u8 (BitVec.ofNat 128 (Spec.byteAt cm ptr idxVal)), l7, entryMemoryWithCaller cm) := by
    unfold evalRvalueV2 evalOperandToSlotV2; dsimp only; rw [hRead]; rfl
  have hHazC0 : checkAssignCopyHazardV2 body.locals l7 (entryMemoryWithCaller cm)
      (.local bLid) (.int .i8 false) (.use (.copy ⟨1, [.deref, .index idxLid]⟩)) = .ok () := by
    unfold checkAssignCopyHazardV2 copyReprOfTyV2; rfl
  refine step_assign_b2 hInv7 (hInv7.hLive bLid (Or.inl (Or.inr rfl))) hRvC0
    (checkVal_uint hActualT) hHazC0
    (fun l8 hInv8 hBVal _ => ?_) hBody hBB2 hC0 (by unfold placeStaticTyV2; rw [hTyB])
    hIds.2.2.1 hIds.2.2.2.1
  let ⟨l9, hSet9, hLen9, hEq9, hNe9⟩ :=
    setElem?_exists_of_lt l8 bLid (.immediate none) (by rw [hInv8.hLen]; exact hIds.2.2.2.1)
  have hInv9 : Body2Inv l9 ptr len livePred :=
    ⟨by rw [hLen9, hInv8.hLen],
     allNonIndirect_set (v := .immediate none) hInv8.hAll trivial hEq9 hNe9,
     by rw [hNe9 0 (by omega)]; exact hInv8.h0,
     by rw [hNe9 1 (by omega)]; exact hInv8.h1,
     by rw [hNe9 2 (by omega)]; exact hInv8.h2,
     fun x hx => by
       by_cases hxb : x = bLid
       · subst hxb; exact ⟨none, hEq9⟩
       · rw [hNe9 x hxb]; exact hInv8.hLive x (Or.inl (Or.inl (Or.inl hx)))⟩
  have hEqLive9 : ∃ o, Trusted.MirSemantics.getElem? l9 eqLid = some (.immediate o) := by
    rw [hNe9 eqLid (fun h => hIds.2.2.2.2.2.2.2.2.2.2.1 h.symm)]
    exact hInv8.hLive eqLid (Or.inl (Or.inl (Or.inr rfl)))
  have hOpL1 : evalPrimitiveOperandV2 body.locals l8 (entryMemoryWithCaller cm) (.move ⟨bLid, []⟩) =
      .ok (u8 (BitVec.ofNat 128 (Spec.byteAt cm ptr idxVal)), l9, entryMemoryWithCaller cm) := by
    unfold evalPrimitiveOperandV2 evalOperandToSlotV2 readPlaceV2
    dsimp only; rw [hTyB, hBVal]; dsimp only [liveUninitSlot]; rw [hSet9]; rfl
  have hOpR1 : evalPrimitiveOperandV2 body.locals l9 (entryMemoryWithCaller cm)
      (.constant ⟨.int .i8 false, .scalar (BitVec.ofNat 128 byteVal)⟩) =
      .ok (u8 (BitVec.ofNat 128 byteVal), l9, entryMemoryWithCaller cm) := by
    unfold evalPrimitiveOperandV2 evalOperandToSlotV2 evalConstLit
    dsimp only; rw [hByteT, bne_self_eq_false]; rfl
  have hEqOp := (evalBinOp_cmp_uint hActualT hByteT).2.2.2.2
  have hRvC1 : evalRvalueV2 body.locals l8 (entryMemoryWithCaller cm) .bool
      (.binaryOp .eq (.move ⟨bLid, []⟩)
        (.constant ⟨.int .i8 false, .scalar (BitVec.ofNat 128 byteVal)⟩)) =
      .ok (.bool (decide ((BitVec.ofNat 128 (Spec.byteAt cm ptr idxVal)).toNat =
        (BitVec.ofNat 128 byteVal).toNat)), l9, entryMemoryWithCaller cm) := by
    unfold evalRvalueV2; dsimp only; rw [hOpL1]; dsimp only; rw [hOpR1]; dsimp only; rw [hEqOp]
  refine step_assign_b2 hInv9 hEqLive9 hRvC1 rfl rfl
    (fun l10 hInv10 hEqVal _ => ?_) hBody hBB2 hC1 (by unfold placeStaticTyV2; rw [hTyEq])
    hIds.1 hIds.2.1
  refine step_switch_bool_b2 hInv10 hEqVal
    (fun l11 hInv11 _ hF => hFalse l11 hInv11 (by
      rw [toNat_ofNat_lt128 (by omega), toNat_ofNat_lt128 (by omega)] at hF
      exact of_decide_eq_false hF))
    (fun l11 hInv11 _ hT => hTrue l11 hInv11 (by
      rw [toNat_ofNat_lt128 (by omega), toNat_ofNat_lt128 (by omega)] at hT
      exact of_decide_eq_true hT))
    hBody hBB2 hC2 hEnd2 hTerm2 hTyEq hIds.1 hIds.2.1

/-- Post-return-write invariant for `body_2`: only `_0 = retVal` and non-indirect slots matter. -/
structure Ret2Inv (l : List LocalSlot) (retVal : Val) : Prop where
  hLen : l.length = 169
  hAll : AllNonIndirect l
  h0 : Trusted.MirSemantics.getElem? l 0 = some (im retVal)

theorem step_dead_ret2 {p : Program} {body : Body} {bb : BasicBlock}
    {d b i lid : Nat} {l : List LocalSlot} {retVal : Val}
    {cm : CallerMemory} {m : MemoryState} {post : TerminalOut → Prop}
    (hInv : Ret2Inv l retVal)
    (hNext : ∀ l', Ret2Inv l' retVal → RunsV2 p post (st d b (i + 1) l' cm m))
    (hBody : Trusted.MirSemantics.getElem? p.bodies d = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks b = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements i = some (.storageDead lid) := by rfl)
    (hNotRet : Nat.beq lid 0 = false := by rfl)
    (hNe0 : lid ≠ 0 := by decide)
    (hLt : lid < 169 := by decide) :
    RunsV2 p post (st d b i l cm m) := by
  let ⟨old, hOld⟩ := getElem?_exists_of_lt l lid (by rw [hInv.hLen]; exact hLt)
  let ⟨l', hSet, hLen', hEq', hNe'⟩ :=
    setElem?_exists_of_lt l lid .dead (by rw [hInv.hLen]; exact hLt)
  have hFree := dealloc_of_nonIndirect (m := m) (hInv.hAll lid old hOld)
  refine runsV2_step (evalStepV2_storageDead hBody hBB hStmt hNotRet hOld hSet hFree) ?_
  exact hNext l' ⟨by rw [hLen', hInv.hLen],
    allNonIndirect_set (v := .dead) hInv.hAll trivial hEq' hNe',
    by rw [hNe' 0 (fun h => hNe0 h.symm)]; exact hInv.h0⟩

theorem step_assign_some_image_kind_b2 {p : Program} {body : Body} {bb : BasicBlock}
    {d b i enumLid vi : Nat} {l : List LocalSlot} {ptr : PtrVal} {len : UInt64}
    {livePred : Nat → Prop} {cm : CallerMemory} {m : MemoryState} {post : TerminalOut → Prop}
    (hInv : Body2Inv l ptr len livePred)
    (hNext : ∀ l', Ret2Inv l' (.adtVal 1 (.tuple [.enumVal Spec.imageKindEnumTy vi])) →
      RunsV2 p post (st d b (i + 3) l' cm m))
    (hBody : Trusted.MirSemantics.getElem? p.bodies d = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks b = some bb := by rfl)
    (hS0 : Trusted.MirSemantics.getElem? bb.statements i = some (.storageLive enumLid) := by rfl)
    (hS1 : Trusted.MirSemantics.getElem? bb.statements (i + 1) =
      some (.assign ⟨enumLid, []⟩ (.aggregateAdtEnum (.enum Spec.imageKindEnumTy) vi [])) := by rfl)
    (hS2 : Trusted.MirSemantics.getElem? bb.statements (i + 2) =
      some (.assign ⟨0, []⟩ (.aggregateAdtEnum optionImageKindTy 1 [.move ⟨enumLid, []⟩])) := by rfl)
    (hTy0 : Trusted.MirSemantics.getElem? body.locals 0 = some optionImageKindTy := by rfl)
    (hTyE : Trusted.MirSemantics.getElem? body.locals enumLid =
      some (.enum Spec.imageKindEnumTy) := by rfl)
    (hGt2 : enumLid ≥ 3 := by decide)
    (hLt : enumLid < 169 := by decide)
    (hVi : Nat.blt vi 5 = true := by decide) :
    RunsV2 p post (st d b i l cm m) := by
  refine step_live_b2 hInv (fun l1 hInv1 _ => ?_) hBody hBB hS0 hTyE hGt2 hLt
  have hRv1 : evalRvalueV2 body.locals l1 m (.enum Spec.imageKindEnumTy)
      (.aggregateAdtEnum (.enum Spec.imageKindEnumTy) vi []) =
      .ok (.enumVal Spec.imageKindEnumTy vi, l1, m) := by
    unfold evalRvalueV2 adtVariantsV2 evalFieldlessEnumAggregateV2
    dsimp only
    have hEqE : MirTy.beq (.enum Spec.imageKindEnumTy) (.enum Spec.imageKindEnumTy) = true := rfl
    have hAdm : enumAdmitted Spec.imageKindEnumTy = true := rfl
    have hDlen : Spec.imageKindEnumTy.discriminants.length = 5 := rfl
    rw [hEqE, hAdm, hDlen, hVi]
    rfl
  have hChk1 : checkValV2 (.enumVal Spec.imageKindEnumTy vi) (.enum Spec.imageKindEnumTy) = true := by
    unfold checkValV2 checkVal Val.ty?
    dsimp only
    have hAdm : enumAdmitted Spec.imageKindEnumTy = true := rfl
    have hDlen : Spec.imageKindEnumTy.discriminants.length = 5 := rfl
    rw [hAdm, hDlen, hVi]; rfl
  refine step_assign_b2 hInv1 (hInv1.hLive enumLid (Or.inr rfl)) hRv1 hChk1 rfl
    (fun l2 hInv2 hEnumVal _ => ?_) hBody hBB hS1 (by unfold placeStaticTyV2; rw [hTyE]) hGt2 hLt
  let ⟨l3, hSet3, hLen3, hEq3, hNe3⟩ :=
    setElem?_exists_of_lt l2 enumLid (.immediate none) (by rw [hInv2.hLen]; exact hLt)
  let ⟨l4, hSet4, hLen4, hEq4, hNe4⟩ :=
    setElem?_exists_of_lt l3 0 (im (.adtVal 1 (.tuple [.enumVal Spec.imageKindEnumTy vi])))
      (by rw [hLen3, hInv2.hLen]; decide)
  have hArgs : evalArgOperandsV2 body.locals l2 m [.move ⟨enumLid, []⟩] =
      .ok ([(.enum Spec.imageKindEnumTy, .enumVal Spec.imageKindEnumTy vi)], l3, m) := by
    have hUninit : liveUninitSlot (.enum Spec.imageKindEnumTy) = .immediate none := rfl
    have hRd := readPlaceV2_local_move (m := m) hTyE hEnumVal rfl (by rw [hUninit]; exact hSet3)
    unfold evalArgOperandsV2 evalOperandToSlotV2
    dsimp only; rw [hRd]; rfl
  have hRv2 : evalRvalueV2 body.locals l2 m optionImageKindTy
      (.aggregateAdtEnum optionImageKindTy 1 [.move ⟨enumLid, []⟩]) =
      .ok (.adtVal 1 (.tuple [.enumVal Spec.imageKindEnumTy vi]), l3, m) := by
    unfold evalRvalueV2
    dsimp only
    have hVars : adtVariantsV2 optionImageKindTy =
        some [.struct_ ⟨2922510900, 1, 0, []⟩ [],
              .struct_ ⟨3690362380, 1, 0, [0]⟩ [.enum Spec.imageKindEnumTy]] := rfl
    have hLay : layoutOfTyV2 optionImageKindTy = some ⟨1, 0⟩ := rfl
    have hBeq : MirTy.beq optionImageKindTy optionImageKindTy = true := rfl
    have hTM : typedArgsMatchV2 [(.enum Spec.imageKindEnumTy, .enumVal Spec.imageKindEnumTy vi)]
        [.enum Spec.imageKindEnumTy] = true := rfl
    have hCL : checkValV2List
        (argValues [(.enum Spec.imageKindEnumTy, .enumVal Spec.imageKindEnumTy vi)])
        [.enum Spec.imageKindEnumTy] = true := by
      change (checkValV2 (.enumVal Spec.imageKindEnumTy vi) (.enum Spec.imageKindEnumTy) && true) = true
      rw [hChk1]; rfl
    rw [hVars, hLay]
    dsimp only [Trusted.MirSemantics.getElem?]
    rw [hBeq, hArgs]
    dsimp only
    rw [hTM, hCL]
    rfl
  have hChk2 : checkValV2 (.adtVal 1 (.tuple [.enumVal Spec.imageKindEnumTy vi]))
      optionImageKindTy = true := by
    unfold checkValV2 optionImageKindTy
    dsimp only [checkValV2Nth, checkValV2List]
    change (checkValV2 (.enumVal Spec.imageKindEnumTy vi) (.enum Spec.imageKindEnumTy) && true) = true
    rw [hChk1]; rfl
  have hOld0 : Trusted.MirSemantics.getElem? l3 0 = some (.immediate none) := by
    rw [hNe3 0 (by omega)]; exact hInv2.h0
  have hWr2 : writePlaceDestV2 l3 m (.local 0) optionImageKindTy
      (.adtVal 1 (.tuple [.enumVal Spec.imageKindEnumTy vi])) = .ok (l4, m) :=
    writePlaceDestV2_imm hChk2 hOld0 hSet4
  have hHaz2 : checkAssignCopyHazardV2 body.locals l2 m (.local 0) optionImageKindTy
      (.aggregateAdtEnum optionImageKindTy 1 [.move ⟨enumLid, []⟩]) = .ok () := by
    have hNeq : Nat.beq 0 enumLid = false := by
      cases h : Nat.beq 0 enumLid with
      | false => rfl
      | true => have := Nat.eq_of_beq_eq_true h; omega
    have hRepr : copyReprOfTyV2 optionImageKindTy = .memoryCopy := rfl
    have hVars : adtVariantsV2 optionImageKindTy =
        some [.struct_ ⟨2922510900, 1, 0, []⟩ [],
              .struct_ ⟨3690362380, 1, 0, [0]⟩ [.enum Spec.imageKindEnumTy]] := rfl
    have hDestSpan : destCopySpanV2 l2 (.local 0) optionImageKindTy =
        some (.immPath 0 []) := by
      unfold destCopySpanV2; dsimp only; rw [hInv2.h0]
    have hOpSpan : operandCopySpanV2 body.locals l2 m (.move ⟨enumLid, []⟩) =
        some (.immPath enumLid []) := by
      unfold operandCopySpanV2 srcPlaceCopySpanV2; dsimp only; rw [hTyE, hEnumVal]
    have hDerefSpan : operandDerefBaseSpanV2 body.locals l2 m (.move ⟨enumLid, []⟩) = none := by
      unfold operandDerefBaseSpanV2; rfl
    have hClob : operandIndexClobberedByV2 body.locals l2 m [] (.move ⟨enumLid, []⟩) = false := by
      unfold operandIndexClobberedByV2; rfl
    have hSubSpan : destAggregateSubSpanV2 (.immPath 0 []) optionImageKindTy
        (.enum Spec.imageKindEnumTy) false 0 = some (.immPath 0 [.field 0]) := by
      unfold destAggregateSubSpanV2; rfl
    unfold checkAssignCopyHazardV2
    dsimp only
    rw [hRepr, hVars, hDestSpan]
    dsimp only [Trusted.MirSemantics.getElem?]
    rw [ite_bool_false (by rfl)]
    rw [ite_bool_false (by
      change ((match operandCopySpanV2 body.locals l2 m (.move ⟨enumLid, []⟩) with
        | some opSpan => copySpansOverlapV2 (.immPath 0 []) opSpan
        | none => false) || false) = false
      rw [hOpSpan]; dsimp only [copySpansOverlapV2]; rw [hNeq]; rfl)]
    unfold checkAggregateCopyHazardLoopV2
    rw [hOpSpan, hDerefSpan, hClob, hSubSpan]
    rw [ite_bool_false (by rfl), ite_bool_false (by rfl),
        ite_bool_false (by rfl), ite_bool_false (by rfl)]
    dsimp only
    rw [ite_bool_false (by
      change (copySpansOverlapV2 (.immPath 0 [.field 0]) (.immPath enumLid []) &&
        isMemoryCopyReprTyV2 (.enum Spec.imageKindEnumTy)) = false
      unfold copySpansOverlapV2; dsimp only; rw [hNeq]; rfl)]
    rfl
  refine runsV2_step
    (evalStepV2_assign_local hBody hBB hS2 (by unfold placeStaticTyV2; rw [hTy0])
      hRv2 hWr2 hHaz2) ?_
  refine hNext l4 ⟨by rw [hLen4, hLen3, hInv2.hLen],
    allNonIndirect_set (v := im _)
      (allNonIndirect_set (v := .immediate none) hInv2.hAll trivial hEq3 hNe3)
      trivial hEq4 hNe4, hEq4⟩

theorem step_assign_none_image_kind_b2 {p : Program} {body : Body} {bb : BasicBlock}
    {d b i : Nat} {l : List LocalSlot} {ptr : PtrVal} {len : UInt64}
    {livePred : Nat → Prop} {cm : CallerMemory} {m : MemoryState} {post : TerminalOut → Prop}
    (hInv : Body2Inv l ptr len livePred)
    (hNext : ∀ l', Ret2Inv l' (.adtVal 0 (.tuple [])) →
      RunsV2 p post (st d b (i + 1) l' cm m))
    (hBody : Trusted.MirSemantics.getElem? p.bodies d = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks b = some bb := by rfl)
    (hStmt : Trusted.MirSemantics.getElem? bb.statements i =
      some (.assign ⟨0, []⟩ (.aggregateAdtEnum optionImageKindTy 0 [])) := by rfl)
    (hTy0 : Trusted.MirSemantics.getElem? body.locals 0 = some optionImageKindTy := by rfl) :
    RunsV2 p post (st d b i l cm m) := by
  let ⟨l', hSet', hLen', hEq', hNe'⟩ :=
    setElem?_exists_of_lt l 0 (im (.adtVal 0 (.tuple []))) (by rw [hInv.hLen]; decide)
  have hRv : evalRvalueV2 body.locals l m optionImageKindTy
      (.aggregateAdtEnum optionImageKindTy 0 []) = .ok (.adtVal 0 (.tuple []), l, m) := rfl
  have hWr : writePlaceDestV2 l m (.local 0) optionImageKindTy (.adtVal 0 (.tuple [])) =
      .ok (l', m) :=
    writePlaceDestV2_imm rfl hInv.h0 hSet'
  refine runsV2_step
    (evalStepV2_assign_local hBody hBB hStmt (by unfold placeStaticTyV2; rw [hTy0])
      hRv hWr rfl) ?_
  exact hNext l' ⟨by rw [hLen', hInv.hLen],
    allNonIndirect_set (v := im _) hInv.hAll trivial hEq' hNe', hEq'⟩

theorem initLocalsLoop_length (body : Body) (args : List Val) :
    ∀ (idx : Nat) (tys : List MirTy),
      (initLocalsLoop body args idx tys).length = tys.length
  | _, [] => rfl
  | idx, _ :: rest => by
    unfold initLocalsLoop
    simp [initLocalsLoop_length body args (idx + 1) rest]

theorem initLocalsLoop_allNonIndirect (body : Body) (args : List Val) :
    ∀ (idx : Nat) (tys : List MirTy),
      AllNonIndirect (initLocalsLoop body args idx tys)
  | _, [], k, _, h => by cases k <;> cases h
  | idx, ty :: rest, k, s, hk => by
    unfold initLocalsLoop at hk
    cases k with
    | zero =>
      cases hk
      split
      · exact liveUninitSlot_nonIndirect ty
      · split
        · cases Trusted.MirSemantics.getElem? args (idx - 1) <;> trivial
        · split
          · trivial
          · exact liveUninitSlot_nonIndirect ty
    | succ k' =>
      exact initLocalsLoop_allNonIndirect body args (idx + 1) rest k' s hk

theorem initLocalsLoop_getElem?_eq (body : Body) (args : List Val) :
    ∀ (idx k : Nat) (tys : List MirTy) (ty : MirTy),
      Trusted.MirSemantics.getElem? tys k = some ty →
      Trusted.MirSemantics.getElem? (initLocalsLoop body args idx tys) k =
        some (if Nat.beq (idx + k) 0 then liveUninitSlot ty
              else if Nat.ble (idx + k) body.argumentCount then
                match Trusted.MirSemantics.getElem? args ((idx + k) - 1) with
                | some v => .immediate (some v)
                | none => .dead
              else if hasStorageAnnotation body (idx + k) then .dead
              else liveUninitSlot ty)
  | _, _, [], _, h => by cases h
  | idx, 0, ty :: _, ty', h => by
    cases h
    unfold initLocalsLoop
    rw [Nat.add_zero]
    rfl
  | idx, k + 1, _ :: rest, ty', h => by
    unfold initLocalsLoop
    have ih := initLocalsLoop_getElem?_eq body args (idx + 1) k rest ty' h
    have hAdd : idx + 1 + k = idx + (k + 1) := by omega
    rw [hAdd] at ih
    exact ih

theorem liveUninitSlot_is_immediate (ty : MirTy) : ∃ o, liveUninitSlot ty = .immediate o := by
  unfold liveUninitSlot
  cases ty with
  | enum _ => dsimp only; split; exact ⟨_, rfl⟩; exact ⟨_, rfl⟩
  | _ => exact ⟨_, rfl⟩

/-- Entry block `bb0` of `body_2`: steps `storageLive 2; storageLive 3; _3 = &(*_1);
_2 = sliceLen(move _3)` from `initLocalsLoop` into `Body2Inv` at `bb1` without expanding
any 169-element list. -/
theorem step_body2_bb0 {p : Program} {body : Body} {bb : BasicBlock}
    {ptr : PtrVal} {len : UInt64} {livePred : Nat → Prop}
    {cm : CallerMemory} {post : TerminalOut → Prop}
    (hv : SliceU8Valid cm ptr len)
    (hLenLocals : body.locals.length = 169)
    (hArgCnt : body.argumentCount = 1 := by rfl)
    (hLivePred : ∀ k, livePred k →
      k ≥ 3 ∧ k < 169 ∧ hasStorageAnnotation body k = false)
    (hNext : ∀ l', Body2Inv l' ptr len livePred →
      RunsV2 p post (st 2 1 0 l' cm (entryMemoryWithCaller cm)))
    (hBody : Trusted.MirSemantics.getElem? p.bodies 2 = some body := by rfl)
    (hBB : Trusted.MirSemantics.getElem? body.basicBlocks 0 = some bb := by rfl)
    (hS0 : Trusted.MirSemantics.getElem? bb.statements 0 = some (.storageLive 2) := by rfl)
    (hS1 : Trusted.MirSemantics.getElem? bb.statements 1 = some (.storageLive 3) := by rfl)
    (hS2 : Trusted.MirSemantics.getElem? bb.statements 2 =
      some (.assign ⟨3, []⟩ (.ref .shared ⟨1, [.deref]⟩)) := by rfl)
    (hS3 : Trusted.MirSemantics.getElem? bb.statements 3 = none := by rfl)
    (hEnd : Nat.beq 3 bb.statements.length = true := by rfl)
    (hTerm : bb.terminator = .coreCall .sliceLen [.move ⟨3, []⟩] ⟨2, []⟩ (some 1) .continue_ := by rfl)
    (hTy0 : Trusted.MirSemantics.getElem? body.locals 0 = some optionImageKindTy := by rfl)
    (hTy1 : Trusted.MirSemantics.getElem? body.locals 1 =
      some (.ref .shared (.slice (.int .i8 false))) := by rfl)
    (hTy2 : Trusted.MirSemantics.getElem? body.locals 2 = some (.int .isize false) := by rfl)
    (hTy3 : Trusted.MirSemantics.getElem? body.locals 3 =
      some (.ref .shared (.slice (.int .i8 false))) := by rfl) :
    RunsV2 p post (st 2 0 0
      (initLocalsLoop body [.slicePtr ptr len] 0 body.locals)
      cm (entryMemoryWithCaller cm)) := by
  let l0 := initLocalsLoop body [.slicePtr ptr len] 0 body.locals
  have hLen0 : l0.length = 169 := by
    rw [initLocalsLoop_length, hLenLocals]
  have hAll0 : AllNonIndirect l0 := initLocalsLoop_allNonIndirect body [.slicePtr ptr len] 0 body.locals
  have h0_0 : Trusted.MirSemantics.getElem? l0 0 = some (.immediate none) := by
    have := initLocalsLoop_getElem?_eq body [.slicePtr ptr len] 0 0 body.locals optionImageKindTy hTy0
    exact this
  have h1_0 : Trusted.MirSemantics.getElem? l0 1 = some (im (.slicePtr ptr len)) := by
    have := initLocalsLoop_getElem?_eq body [.slicePtr ptr len] 0 1 body.locals _ hTy1
    rw [hArgCnt] at this
    exact this
  have hLive0 : ∀ k, livePred k → ∃ o, Trusted.MirSemantics.getElem? l0 k = some (.immediate o) := by
    intro k hk
    let ⟨hGe3, hLt, hNoLive⟩ := hLivePred k hk
    let ⟨ty, hTyK⟩ := getElem?_exists_of_lt body.locals k (by rw [hLenLocals]; exact hLt)
    have hEq := initLocalsLoop_getElem?_eq body [.slicePtr ptr len] 0 k body.locals ty hTyK
    rw [hArgCnt] at hEq
    have hNe0 : Nat.beq (0 + k) 0 = false := by
      cases h : Nat.beq (0 + k) 0 with
      | false => rfl
      | true => have := Nat.eq_of_beq_eq_true h; omega
    have hNotArg : Nat.ble (0 + k) 1 = false := by
      cases h : Nat.ble (0 + k) 1 with
      | false => rfl
      | true => have := Nat.le_of_ble_eq_true h; omega
    have hZeroAdd : 0 + k = k := Nat.zero_add k
    rw [hNe0, hNotArg, hZeroAdd, hNoLive] at hEq
    let ⟨o, ho⟩ := liveUninitSlot_is_immediate ty
    rw [ho] at hEq
    exact ⟨o, hEq⟩
  -- stmt 0: storageLive 2
  let ⟨old2, hOld2⟩ := getElem?_exists_of_lt l0 2 (by rw [hLen0]; decide)
  let ⟨l1, hSet1, hLen1, hEq1, hNe1⟩ :=
    setElem?_exists_of_lt l0 2 (.immediate none) (by rw [hLen0]; decide)
  refine runsV2_step (evalStepV2_storageLive hBody hBB hS0 hTy2 hOld2 hSet1
    (dealloc_of_nonIndirect (hAll0 2 old2 hOld2))) ?_
  -- stmt 1: storageLive 3
  let ⟨old3, hOld3⟩ := getElem?_exists_of_lt l1 3 (by rw [hLen1, hLen0]; decide)
  let ⟨l2, hSet2, hLen2, hEq2, hNe2⟩ :=
    setElem?_exists_of_lt l1 3 (.immediate none) (by rw [hLen1, hLen0]; decide)
  have hAll1 := allNonIndirect_set (v := .immediate none) hAll0 trivial hEq1 hNe1
  refine runsV2_step (evalStepV2_storageLive hBody hBB hS1 hTy3 hOld3 hSet2
    (dealloc_of_nonIndirect (hAll1 3 old3 hOld3))) ?_
  -- stmt 2: _3 = &(*_1)
  have h1_2 : Trusted.MirSemantics.getElem? l2 1 = some (im (.slicePtr ptr len)) := by
    rw [hNe2 1 (by decide), hNe1 1 (by decide)]; exact h1_0
  let ⟨l3, hSet3, hLen3, hEq3, hNe3⟩ :=
    setElem?_exists_of_lt l2 3 (im (.slicePtr ptr len)) (by rw [hLen2, hLen1, hLen0]; decide)
  refine step_reborrow_slice hv (l' := l3) ?_ hBody hBB hS2
    (by unfold placeStaticTyV2; rw [hTy3]) hTy1 h1_2 hEq2 hSet3
  -- term: _2 = sliceLen(move _3) -> bb1
  let ⟨l4, hSet4, hLen4, hEq4, hNe4⟩ :=
    setElem?_exists_of_lt l3 3 (.immediate none) (by rw [hLen3, hLen2, hLen1, hLen0]; decide)
  let ⟨l5, hSet5, hLen5, hEq5, hNe5⟩ :=
    setElem?_exists_of_lt l4 2 (im (usz (BitVec.ofNat 128 len.toNat)))
      (by rw [hLen4, hLen3, hLen2, hLen1, hLen0]; decide)
  have hArgs : evalArgOperandsV2 body.locals l3 (entryMemoryWithCaller cm) [.move ⟨3, []⟩] =
      .ok ([(.ref .shared (.slice (.int .i8 false)), .slicePtr ptr len)], l4,
        entryMemoryWithCaller cm) := by
    have hRd := readPlaceV2_local_move (m := entryMemoryWithCaller cm) hTy3 hEq3 rfl hSet4
    unfold evalArgOperandsV2 evalOperandToSlotV2; dsimp only; rw [hRd]; rfl
  have hOld2_4 : Trusted.MirSemantics.getElem? l4 2 = some (.immediate none) := by
    rw [hNe4 2 (by decide), hNe3 2 (by decide), hNe2 2 (by decide)]; exact hEq1
  refine step_sliceLen hv (l1 := l4) (l2 := l5) ?_ hBody hBB hS3 hEnd hTerm hTy2 hArgs hOld2_4 hSet5
  have hAll2 := allNonIndirect_set (v := .immediate none) hAll1 trivial hEq2 hNe2
  have hAll3 := allNonIndirect_set (v := im _) hAll2 trivial hEq3 hNe3
  have hAll4 := allNonIndirect_set (v := .immediate none) hAll3 trivial hEq4 hNe4
  have hAll5 := allNonIndirect_set (v := im _) hAll4 trivial hEq5 hNe5
  refine hNext l5 ⟨by rw [hLen5, hLen4, hLen3, hLen2, hLen1, hLen0], hAll5,
    by rw [hNe5 0 (by decide), hNe4 0 (by decide), hNe3 0 (by decide),
           hNe2 0 (by decide), hNe1 0 (by decide)]; exact h0_0,
    by rw [hNe5 1 (by decide), hNe4 1 (by decide), hNe3 1 (by decide)]; exact h1_2,
    hEq5, ?_⟩
  intro k hk
  let ⟨hGe3, _, _⟩ := hLivePred k hk
  rw [hNe5 k (by omega)]
  by_cases hk3 : k = 3
  · subst hk3; exact ⟨none, hEq4⟩
  · rw [hNe4 k hk3, hNe3 k hk3, hNe2 k hk3, hNe1 k (by omega)]
    exact hLive0 k hk

end StepLemmas
