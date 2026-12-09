prelude
import Init.Data.BitVec.Lemmas
import Init.Data.Nat.Lemmas
import Init.Data.Nat.Bitwise.Lemmas
import Init.Omega
import Anneal.MirWp
import Anneal.MirWp.V2Memory
import Anneal.MirSymExec.V2
import Captured
import Expected
import Spec
import StepLemmas

/-! Complete Profile v2 proof for `daemon/src/sys/security_checks.rs`:
- `body_0`: `ct_diff_32`
- `body_1`: `is_safe_tab_id_bytes`
- `body_2`: `sniff_image_kind`
-/

namespace Proof

open Trusted.MirAst Trusted.MirSemantics Anneal.MirWp Anneal.MirSymExec.V2 StepLemmas

/-! ## Part 1: `ct_diff_32` (`body_0`, 7 blocks, 20 locals) -/

private noncomputable abbrev p0 : Program := entryProgForBody Captured.program 0

private def body0Post (cm : CallerMemory) (pa pb : PtrVal) : TerminalOut → Prop
  | .returned out =>
    out.callerMem = cm ∧
    match out.ret with
    | .scalar diffSv =>
      diffSv.width = .i8 ∧
      diffSv.signed = false ∧
      (diffSv.bits.toNat = 0 ↔
        ∀ j : Nat, j < 32 → Spec.byteAt cm pa j = Spec.byteAt cm pb j)
    | _ => False
  | _ => False

private def body0LoopLocals (pa pb : PtrVal) (diffB : BitVec 128) (i : Nat)
    (s16 : LocalSlot) : List LocalSlot :=
  [ .immediate none,
    im (.ptr pa),
    im (.ptr pb),
    im (u8 diffB),
    im (usz (BitVec.ofNat 128 i)),
    im .unit,
    im .unit,
    .dead, .dead, .dead, .dead, .dead,
    .immediate none,
    .dead, .dead,
    .immediate none,
    s16,
    .immediate none,
    .dead,
    .immediate none ]

private theorem ct_diff_32_loop {cm : CallerMemory} {pa pb : PtrVal}
    (hCM : validCallerMemory cm = true)
    (hva : Array32Valid cm pa) (hvb : Array32Valid cm pb) :
    ∀ (rem i : Nat) (diffB : BitVec 128) (s16 : LocalSlot),
      i + rem = 32 →
      truncateBits .i8 diffB = diffB →
      (diffB.toNat = 0 ↔ ∀ j, j < i → Spec.byteAt cm pa j = Spec.byteAt cm pb j) →
      ((∃ o, s16 = .immediate o) ∨ (∃ fs, s16 = .partialTuple fs)) →
      RunsV2 p0 (body0Post cm pa pb)
        (st 0 1 0 (body0LoopLocals pa pb diffB i s16) cm (entryMemoryWithCaller cm))
  | rem, i, diffB, s16, hSum, hDiffT, hDiffIff, hS16 => by
    have hILt64 : i < 2 ^ 64 := by omega
    have hIT := trunc_ofNat_u64 (w := .isize) rfl hILt64
    have h32T := trunc_ofNat_u64 (w := .isize) rfl (n := 32) (by decide)
    -- bb1: storageLive 7; storageLive 8; _8 = copy _4; _7 = (move _8 < 32); switchInt
    refine step_live (d := 0) (b := 1) (i := 0) ?_
    refine step_live (d := 0) (b := 1) (i := 1) ?_
    refine step_assign_rfl (d := 0) (b := 1) (i := 2) (checkVal_uint hIT) ?_
    refine step_assign_binop (d := 0) (b := 1) (i := 3)
      (evalBinOp_cmp_uint hIT h32T).1 rfl ?_
    refine step_switch_bool (d := 0) (b := 1) (i := 4)
      (fun hF => ?_) (fun hT => ?_)
    · -- i = 32 -> bb6 -> return_
      rw [toNat_ofNat_lt128 hILt64, toNat_ofNat_lt128 (by decide)] at hF
      have hNotLt : ¬ (i < 32) := of_decide_eq_false hF
      have hIEq : i = 32 := by omega
      subst hIEq
      refine step_dead (d := 0) (b := 6) (i := 0) ?_
      refine step_live (d := 0) (b := 6) (i := 1) ?_
      refine step_assign_rfl (d := 0) (b := 6) (i := 2) rfl ?_
      refine step_dead (d := 0) (b := 6) (i := 3) ?_
      refine step_dead (d := 0) (b := 6) (i := 4) ?_
      refine step_dead (d := 0) (b := 6) (i := 5) ?_
      refine step_assign_rfl (d := 0) (b := 6) (i := 6) (checkVal_uint hDiffT) ?_
      refine step_dead (d := 0) (b := 6) (i := 7) ?_
      refine step_dead (d := 0) (b := 6) (i := 8) ?_
      refine step_ret_entry (d := 0) (b := 6) (i := 9) hCM ?_
      exact ⟨rfl, rfl, rfl, hDiffIff⟩
    · -- i < 32 -> bb2 -> bb3 -> bb4 -> bb5 -> bb1
      rw [toNat_ofNat_lt128 hILt64, toNat_ofNat_lt128 (by decide)] at hT
      have hILt : i < 32 := of_decide_eq_true hT
      cases rem with
      | zero => omega
      | succ rem' =>
        let ⟨_, _, _, _, _, _, _, _, _, _, _, hBaLt⟩ := hva.byteAt_eq hILt
        let ⟨_, _, _, _, _, _, _, _, _, _, _, hBbLt⟩ := hvb.byteAt_eq hILt
        have hBaT := trunc_ofNat_u8 hBaLt
        have hBbT := trunc_ofNat_u8 hBbLt
        have hBaLt8 : Spec.byteAt cm pa i < 2 ^ 8 := hBaLt
        have hBbLt8 : Spec.byteAt cm pb i < 2 ^ 8 := hBbLt
        have hXorLt8 : Nat.xor (Spec.byteAt cm pa i) (Spec.byteAt cm pb i) < 2 ^ 8 :=
          Nat.xor_lt_two_pow hBaLt8 hBbLt8
        have hXorLt : Nat.xor (Spec.byteAt cm pa i) (Spec.byteAt cm pb i) < 256 := hXorLt8
        have hXorT := trunc_ofNat_u8 hXorLt
        have hDiffLt8 : diffB.toNat < 2 ^ 8 := toNat_lt_of_trunc hDiffT
        have hNewDiffNatLt8 :
            Nat.lor diffB.toNat (Nat.xor (Spec.byteAt cm pa i) (Spec.byteAt cm pb i)) < 2 ^ 8 :=
          Nat.or_lt_two_pow hDiffLt8 hXorLt8
        have hNewDiffNatLt :
            Nat.lor diffB.toNat (Nat.xor (Spec.byteAt cm pa i) (Spec.byteAt cm pb i)) < 256 :=
          hNewDiffNatLt8
        have hNewDiffT := trunc_ofNat_u8 hNewDiffNatLt
        have hI1Lt64 : i + 1 < 2 ^ 64 := by omega
        have hI1T := trunc_ofNat_u64 (w := .isize) rfl hI1Lt64
        have h1T := trunc_ofNat_u64 (w := .isize) rfl (n := 1) (by decide)
        -- bb2: dead 8; live 9,10,11; _11 = _4; _12 = _11 < 32; assert bounds -> bb3
        refine step_dead (d := 0) (b := 2) (i := 0) ?_
        refine step_live (d := 0) (b := 2) (i := 1) ?_
        refine step_live (d := 0) (b := 2) (i := 2) ?_
        refine step_live (d := 0) (b := 2) (i := 3) ?_
        refine step_assign_rfl (d := 0) (b := 2) (i := 4) (checkVal_uint hIT) ?_
        have hBnd1 : evalBinOp .lt (usz (BitVec.ofNat 128 i)) (usz (BitVec.ofNat 128 32)) =
            .ok (.bool true) := by
          rw [(evalBinOp_cmp_uint hIT h32T).1, toNat_ofNat_lt128 hILt64,
              toNat_ofNat_lt128 (by decide), decide_eq_true hILt]
        refine step_assign_binop (d := 0) (b := 2) (i := 5) hBnd1 rfl ?_
        refine step_assert_bounds_ok (d := 0) (b := 2) (i := 6) ?_
        -- bb3: _10 = (*_1)[_11]; live 13,14; _14 = _4; _15 = _14 < 32; assert bounds -> bb4
        refine step_read_array32_byte (d := 0) (b := 3) (i := 0) hva hILt ?_
        refine step_live (d := 0) (b := 3) (i := 1) ?_
        refine step_live (d := 0) (b := 3) (i := 2) ?_
        refine step_assign_rfl (d := 0) (b := 3) (i := 3) (checkVal_uint hIT) ?_
        refine step_assign_binop (d := 0) (b := 3) (i := 4) hBnd1 rfl ?_
        refine step_assert_bounds_ok (d := 0) (b := 3) (i := 5) ?_
        -- bb4: _13 = (*_2)[_14]; _9 = _10 ^ _13; dead 13,10; _3 = _3 | _9; dead 9,14,11;
        --      _16 = _4 +_ovf 1; assert ovf -> bb5
        refine step_read_array32_byte (d := 0) (b := 4) (i := 0) hvb hILt ?_
        have hXorOp : evalBinOp .bitXor (u8 (BitVec.ofNat 128 (Spec.byteAt cm pa i)))
            (u8 (BitVec.ofNat 128 (Spec.byteAt cm pb i))) =
            .ok (u8 (BitVec.ofNat 128 (Nat.xor (Spec.byteAt cm pa i) (Spec.byteAt cm pb i)))) := by
          rw [evalBinOp_bitXor_u8 hBaT hBbT,
              toNat_ofNat_lt128 (by omega), toNat_ofNat_lt128 (by omega)]
        refine step_assign_binop (d := 0) (b := 4) (i := 1) hXorOp (checkVal_uint hXorT) ?_
        refine step_dead (d := 0) (b := 4) (i := 2) ?_
        refine step_dead (d := 0) (b := 4) (i := 3) ?_
        have hOrOp : evalBinOp .bitOr (u8 diffB)
            (u8 (BitVec.ofNat 128 (Nat.xor (Spec.byteAt cm pa i) (Spec.byteAt cm pb i)))) =
            .ok (u8 (BitVec.ofNat 128
              (Nat.lor diffB.toNat (Nat.xor (Spec.byteAt cm pa i) (Spec.byteAt cm pb i))))) := by
          rw [evalBinOp_bitOr_u8 hDiffT hXorT, toNat_ofNat_lt128 (by omega)]
        refine step_assign_binop (d := 0) (b := 4) (i := 4) hOrOp (checkVal_uint hNewDiffT) ?_
        refine step_dead (d := 0) (b := 4) (i := 5) ?_
        refine step_dead (d := 0) (b := 4) (i := 6) ?_
        refine step_dead (d := 0) (b := 4) (i := 7) ?_
        have hAddOp : evalBinOp .addWithOverflow (usz (BitVec.ofNat 128 i))
            (usz (BitVec.ofNat 128 1)) =
            .ok (.tuple [usz (BitVec.ofNat 128 (i + 1)), .bool false]) := by
          have h := evalBinOp_addWithOverflow_uint64 (w := .isize) rfl hIT h1T
            (by rw [toNat_ofNat_lt128 hILt64, toNat_ofNat_lt128 (by decide)]; omega)
          rw [toNat_ofNat_lt128 hILt64, toNat_ofNat_lt128 (by decide)] at h
          exact h
        refine step_assign_binop_live (d := 0) (b := 4) (i := 8) hAddOp
          (checkVal_tuple2 (checkVal_uint hI1T) rfl) hS16 ?_
        refine step_assert_ovf_ok (d := 0) (b := 4) (i := 9) ?_
        -- bb5: _4 = move _16.0; _6 = (); dead 7; goto 1
        refine step_assign_rfl (d := 0) (b := 5) (i := 0) (checkVal_uint hI1T) ?_
        refine step_assign_rfl (d := 0) (b := 5) (i := 1) rfl ?_
        refine step_dead (d := 0) (b := 5) (i := 2) ?_
        refine step_goto (d := 0) (b := 5) (i := 3) ?_
        -- Call IH for rem', i + 1
        refine ct_diff_32_loop hCM hva hvb rem' (i + 1)
          (BitVec.ofNat 128 (Nat.lor diffB.toNat (Nat.xor (Spec.byteAt cm pa i) (Spec.byteAt cm pb i))))
          (.immediate none) (by omega) hNewDiffT ?_ (Or.inl ⟨none, rfl⟩)
        rw [toNat_ofNat_lt128 (by omega)]
        change (diffB.toNat ||| Nat.xor (Spec.byteAt cm pa i) (Spec.byteAt cm pb i)) = 0 ↔ _
        rw [Nat.or_eq_zero_iff, nat_xor_eq_zero_iff, hDiffIff]
        constructor
        · intro ⟨hPrev, hCur⟩ j hj
          by_cases hji : j < i
          · exact hPrev j hji
          · have hEq : j = i := by omega
            subst hEq; exact hCur
        · intro hAll
          exact ⟨fun j hj => hAll j (by omega), hAll i (by omega)⟩

private theorem ct_diff_32_ok (q : Query) (hValid : ValidEntryArgsV2 Captured.body_0 q) :
    WellFormedV2 p0 q ∧ ¬ DivergesV2 p0 q ∧
      match q.args with
      | [.ptr pa, .ptr pb] =>
        ∃ out : Out,
          BehaviorV2 p0 q (.returned out) ∧
          out.callerMem = q.callerMem ∧
          match out.ret with
          | .scalar diffSv =>
            diffSv.width = .i8 ∧
            diffSv.signed = false ∧
            (diffSv.bits.toNat = 0 ↔
              ∀ i : Nat, i < 32 → Spec.byteAt q.callerMem pa i = Spec.byteAt q.callerMem pb i)
          | _ => False
      | _ => False := by
  let ⟨hCM, hArgsChk, hRefs, _⟩ := hValid
  have hParamTys : (Captured.body_0.locals.drop 1).take Captured.body_0.argumentCount =
      [.ref .shared (.array (.int .i8 false) 32), .ref .shared (.array (.int .i8 false) 32)] := rfl
  rw [hParamTys] at hArgsChk hRefs
  cases hArgs : q.args with
  | nil => rw [hArgs] at hArgsChk; cases hArgsChk
  | cons va rest =>
    cases rest with
    | nil =>
      rw [hArgs] at hArgsChk
      unfold checkArgsMatchV2 at hArgsChk
      cases h : checkValV2 va (.ref .shared (.array (.int .i8 false) 32)) <;>
        rw [h] at hArgsChk <;> cases hArgsChk
    | cons vb rest2 =>
      cases rest2 with
      | cons _ _ =>
        rw [hArgs] at hArgsChk
        unfold checkArgsMatchV2 at hArgsChk
        cases ha : checkValV2 va (.ref .shared (.array (.int .i8 false) 32)) with
        | false => rw [ha] at hArgsChk; cases hArgsChk
        | true =>
          rw [ha] at hArgsChk
          unfold checkArgsMatchV2 at hArgsChk
          cases hb : checkValV2 vb (.ref .shared (.array (.int .i8 false) 32)) <;>
            rw [hb] at hArgsChk <;> cases hArgsChk
      | nil =>
        rw [hArgs] at hArgsChk hRefs
        have hChkA : checkValV2 va (.ref .shared (.array (.int .i8 false) 32)) = true := by
          unfold checkArgsMatchV2 at hArgsChk
          cases h : checkValV2 va (.ref .shared (.array (.int .i8 false) 32)) with
          | true => rfl
          | false => rw [h] at hArgsChk; cases hArgsChk
        have hChkB : checkValV2 vb (.ref .shared (.array (.int .i8 false) 32)) = true := by
          unfold checkArgsMatchV2 at hArgsChk
          rw [hChkA] at hArgsChk
          unfold checkArgsMatchV2 at hArgsChk
          cases h : checkValV2 vb (.ref .shared (.array (.int .i8 false) 32)) with
          | true => rfl
          | false => rw [h] at hArgsChk; cases hArgsChk
        have hRefsAB : refValidInMem (entryMemoryWithCaller q.callerMem) .shared
            (.array (.int .i8 false) 32) va = .ok () ∧
            refValidInMem (entryMemoryWithCaller q.callerMem) .shared
            (.array (.int .i8 false) 32) vb = .ok () := by
          unfold refsValidInMemList refsValidInMem at hRefs
          cases ha : refValidInMem (entryMemoryWithCaller q.callerMem) .shared
              (.array (.int .i8 false) 32) va with
          | error k => rw [ha] at hRefs; cases hRefs
          | ok u =>
            rw [ha] at hRefs
            dsimp only at hRefs
            unfold refsValidInMemList refsValidInMem at hRefs
            cases hb : refValidInMem (entryMemoryWithCaller q.callerMem) .shared
                (.array (.int .i8 false) 32) vb with
            | error k => rw [hb] at hRefs; cases hRefs
            | ok u2 => exact ⟨rfl, rfl⟩
        let ⟨pa, hvaEq, hva⟩ := array32Valid_of_refValid hCM hChkA hRefsAB.1
        let ⟨pb, hvbEq, hvb⟩ := array32Valid_of_refValid hCM hChkB hRefsAB.2
        subst hvaEq; subst hvbEq
        cases q with | mk args cm =>
        dsimp only at hArgs; subst hArgs
        have hInit := initStateV2_entry (p := p0) (body := Captured.body_0)
          (args := [.ptr pa, .ptr pb]) (cm := cm) (hValid := hValid)
        have hRuns : RunsV2 p0 (body0Post cm pa pb)
            (st 0 0 0 (initLocalsLoop Captured.body_0 [.ptr pa, .ptr pb] 0 Captured.body_0.locals)
              cm (entryMemoryWithCaller cm)) := by
          -- bb0: live 3; _3 = 0u8; live 4; _4 = 0usize; live 5; goto 1
          refine step_live (d := 0) (b := 0) (i := 0) ?_
          refine step_assign_rfl (d := 0) (b := 0) (i := 1) rfl ?_
          refine step_live (d := 0) (b := 0) (i := 2) ?_
          refine step_assign_rfl (d := 0) (b := 0) (i := 3) rfl ?_
          refine step_live (d := 0) (b := 0) (i := 4) ?_
          refine step_goto (d := 0) (b := 0) (i := 5) ?_
          exact ct_diff_32_loop hCM hva hvb 32 0 (truncateBits .i8 (BitVec.ofNat 128 0))
            (.immediate none) rfl rfl
            ⟨(fun _ j hj => by omega), (fun _ => rfl)⟩
            (Or.inl ⟨none, rfl⟩)
        let ⟨hWf, hNDiv, o, hBeh, hPost⟩ := wf_ndiv_beh_of_runsV2 hInit hRuns
        cases o with
        | returned out => exact ⟨hWf, hNDiv, out, hBeh, hPost⟩
        | unwound => exact False.elim hPost
        | aborted => exact False.elim hPost

/-! ## Part 2: `is_safe_tab_id_bytes` (`body_1`, 33 blocks, 48 locals) -/

private noncomputable abbrev p1 : Program := entryProgForBody Captured.program 1

private def tabIdValidProp (cm : CallerMemory) (ptr : PtrVal) (len : Nat) : Prop :=
  1 ≤ len ∧
  len ≤ Spec.maxTabIdLen ∧
  Spec.byteAt cm ptr 0 ≠ 46 ∧
  (∀ i : Nat, i < len → Spec.isAllowedTabByte (Spec.byteAt cm ptr i)) ∧
  (∀ i : Nat, i + 1 < len →
    ¬ (Spec.byteAt cm ptr i = 46 ∧ Spec.byteAt cm ptr (i + 1) = 46))

private def body1Post (cm : CallerMemory) (ptr : PtrVal) (len : UInt64) : TerminalOut → Prop
  | .returned out =>
    out.callerMem = cm ∧
    match out.ret with
    | .bool ok => ok = true ↔ tabIdValidProp cm ptr len.toNat
    | _ => False
  | _ => False

private def body1LoopLocals (ptr : PtrVal) (len : UInt64) (i : Nat) (prevDot : Bool)
    (o26 : Option Val) (s44 : LocalSlot) : List LocalSlot :=
  [ .immediate none,                                -- 0: bool (ret)
    im (.slicePtr ptr len),                         -- 1: bytes
    im (usz (BitVec.ofNat 128 len.toNat)),          -- 2: len
    .dead, .dead, .dead, .dead, .dead, .dead,       -- 3..8
    .immediate none,                                -- 9: never
    .dead, .dead, .dead, .dead,                     -- 10..13
    im (usz (BitVec.ofNat 128 len.toNat)),          -- 14: ptrMeta (bb6)
    .immediate none,                                -- 15: bool (bb6 bounds)
    .immediate none,                                -- 16: never
    im (usz (BitVec.ofNat 128 i)),                  -- 17: i
    im (.bool prevDot),                             -- 18: prev_dot
    im .unit,                                       -- 19: loop expr
    im .unit,                                       -- 20: unit (always-live)
    .dead, .dead, .dead, .dead, .dead,              -- 21..25
    .immediate o26,                                 -- 26: ptrMeta (bb11)
    .immediate none,                                -- 27: bool (bb11 bounds)
    .dead,                                          -- 28: allowed
    .immediate none, .immediate none, .immediate none, -- 29..31
    .immediate none, .immediate none, .immediate none, -- 32..34
    .dead, .dead,                                   -- 35..36
    .immediate none,                                -- 37: never
    .dead, .dead, .dead, .dead,                     -- 38..41
    .immediate none,                                -- 42: never
    .dead,                                          -- 43: u8
    s44,                                            -- 44: (usize, bool)
    .immediate none,                                -- 45: never
    .dead,                                          -- 46: unit
    .immediate none ]                               -- 47: never

private def body1Bb21Locals (ptr : PtrVal) (len : UInt64) (i : Nat) (prevDot : Bool)
    (bVal : Nat) (allowed : Bool) (s44 : LocalSlot) : List LocalSlot :=
  [ .immediate none,
    im (.slicePtr ptr len),
    im (usz (BitVec.ofNat 128 len.toNat)),
    .dead, .dead, .dead, .dead, .dead, .dead,
    .immediate none,
    .dead, .dead, .dead, .dead,
    im (usz (BitVec.ofNat 128 len.toNat)),
    .immediate none,
    .immediate none,
    im (usz (BitVec.ofNat 128 i)),
    im (.bool prevDot),
    im .unit,
    im .unit,
    .immediate none,                                -- 21 (moved in bb10)
    .dead, .dead,                                   -- 22..23
    im (u8 (BitVec.ofNat 128 bVal)),                -- 24: b
    .dead,                                          -- 25
    im (usz (BitVec.ofNat 128 len.toNat)),          -- 26: ptrMeta
    .immediate none,                                -- 27: bounds
    im (.bool allowed),                             -- 28: allowed
    .immediate none, .immediate none, .immediate none,
    .immediate none, .immediate none, .immediate none,
    .dead, .dead,
    .immediate none,
    .dead, .dead, .dead, .dead,
    .immediate none,
    .dead,
    s44,
    .immediate none,
    .dead,
    .immediate none ]

private theorem body1_bb31_false {cm : CallerMemory} {ptr : PtrVal} {len : UInt64}
    {s14 s26 s44 : LocalSlot}
    (hCM : validCallerMemory cm = true)
    (hNotValid : ¬ tabIdValidProp cm ptr len.toNat) :
    RunsV2 p1 (body1Post cm ptr len)
      (st 1 31 0
        [ im (.bool false),
          im (.slicePtr ptr len),
          im (usz (BitVec.ofNat 128 len.toNat)),
          .dead, .dead, .dead, .dead, .dead, .dead,
          .immediate none,
          .dead, .dead, .dead, .dead,
          s14,
          .immediate none,
          .immediate none,
          .dead, .dead, .dead,
          im .unit,
          .dead, .dead, .dead, .dead, .dead,
          s26,
          .immediate none,
          .dead,
          .immediate none, .immediate none, .immediate none,
          .immediate none, .immediate none, .immediate none,
          .dead, .dead,
          .immediate none,
          .dead, .dead, .dead, .dead,
          .immediate none,
          .dead,
          s44,
          .immediate none,
          .dead,
          .immediate none ]
        cm (entryMemoryWithCaller cm)) := by
  refine step_dead (d := 1) (b := 31) (i := 0) ?_
  refine step_goto (d := 1) (b := 31) (i := 1) ?_
  refine step_ret_entry (d := 1) (b := 32) (i := 0) hCM ?_
  exact ⟨rfl, ⟨(fun h => by cases h), (fun hv => False.elim (hNotValid hv))⟩⟩

private theorem body1_bb30_false {cm : CallerMemory} {ptr : PtrVal} {len : UInt64}
    {i : Nat} {prevDot allowed : Bool} {bVal : Nat} {s44 : LocalSlot}
    (hCM : validCallerMemory cm = true)
    (hNotValid : ¬ tabIdValidProp cm ptr len.toNat) :
    RunsV2 p1 (body1Post cm ptr len)
      (st 1 30 0
        [ im (.bool false),
          im (.slicePtr ptr len),
          im (usz (BitVec.ofNat 128 len.toNat)),
          .dead, .dead, .dead, .dead, .dead, .dead,
          .immediate none,
          .dead, .dead, .dead, .dead,
          im (usz (BitVec.ofNat 128 len.toNat)),
          .immediate none,
          .immediate none,
          im (usz (BitVec.ofNat 128 i)),
          im (.bool prevDot),
          im .unit,
          im .unit,
          .immediate none,
          .dead, .dead,
          im (u8 (BitVec.ofNat 128 bVal)),
          .dead,
          im (usz (BitVec.ofNat 128 len.toNat)),
          .immediate none,
          im (.bool allowed),
          .immediate none, .immediate none, .immediate none,
          .immediate none, .immediate none, .immediate none,
          .dead, .dead,
          .immediate none,
          .dead, .dead, .dead, .dead,
          .immediate none,
          .dead,
          s44,
          .immediate none,
          .dead,
          .immediate none ]
        cm (entryMemoryWithCaller cm)) := by
  refine step_dead (d := 1) (b := 30) (i := 0) ?_
  refine step_dead (d := 1) (b := 30) (i := 1) ?_
  refine step_dead (d := 1) (b := 30) (i := 2) ?_
  refine step_dead (d := 1) (b := 30) (i := 3) ?_
  refine step_dead (d := 1) (b := 30) (i := 4) ?_
  refine step_dead (d := 1) (b := 30) (i := 5) ?_
  refine step_goto (d := 1) (b := 30) (i := 6) ?_
  exact body1_bb31_false hCM hNotValid

private theorem body1_loop {cm : CallerMemory} {ptr : PtrVal} {len : UInt64}
    (hCM : validCallerMemory cm = true)
    (hv : SliceU8Valid cm ptr len)
    (hLenPos : 1 ≤ len.toNat) (hLenLe : len.toNat ≤ Spec.maxTabIdLen)
    (hNoLeadDot : Spec.byteAt cm ptr 0 ≠ 46) :
    ∀ (rem i : Nat) (prevDot : Bool) (o26 : Option Val) (s44 : LocalSlot),
      i + rem = len.toNat →
      (prevDot = true ↔ (0 < i ∧ Spec.byteAt cm ptr (i - 1) = 46)) →
      (∀ j, j < i → Spec.isAllowedTabByte (Spec.byteAt cm ptr j)) →
      (∀ j, j + 1 < i → ¬ (Spec.byteAt cm ptr j = 46 ∧ Spec.byteAt cm ptr (j + 1) = 46)) →
      ((∃ o, s44 = .immediate o) ∨ (∃ fs, s44 = .partialTuple fs)) →
      RunsV2 p1 (body1Post cm ptr len)
        (st 1 10 0 (body1LoopLocals ptr len i prevDot o26 s44) cm (entryMemoryWithCaller cm))
  | rem, i, prevDot, o26, s44, hSum, hPrev, hAllowed, hNoDD, hS44 => by
    have hLenLt64 : len.toNat < 2 ^ 64 := Nat.lt_trans hv.hLenLt isizeMaxBytes_lt_pow64
    have hILt64 : i < 2 ^ 64 := by omega
    have hLenT := trunc_ofNat_u64 (w := .isize) rfl hLenLt64
    have hIT := trunc_ofNat_u64 (w := .isize) rfl hILt64
    -- bb10: live 21,22; _22 = _17; live 23; _23 = _2; _21 = _22 < _23; switchInt
    refine step_live (d := 1) (b := 10) (i := 0) ?_
    refine step_live (d := 1) (b := 10) (i := 1) ?_
    refine step_assign_rfl (d := 1) (b := 10) (i := 2) (checkVal_uint hIT) ?_
    refine step_live (d := 1) (b := 10) (i := 3) ?_
    refine step_assign_rfl (d := 1) (b := 10) (i := 4) (checkVal_uint hLenT) ?_
    refine step_assign_binop (d := 1) (b := 10) (i := 5)
      (evalBinOp_cmp_uint hIT hLenT).1 rfl ?_
    refine step_switch_bool (d := 1) (b := 10) (i := 6) (fun hF => ?_) (fun hT => ?_)
    · -- i = len -> bb29 -> bb32 -> return true
      rw [toNat_ofNat_lt128 hILt64, toNat_ofNat_lt128 hLenLt64] at hF
      have hNotLt : ¬ (i < len.toNat) := of_decide_eq_false hF
      have hIEq : i = len.toNat := by omega
      rw [hIEq] at hAllowed hNoDD
      refine step_dead (d := 1) (b := 29) (i := 0) ?_
      refine step_dead (d := 1) (b := 29) (i := 1) ?_
      refine step_live (d := 1) (b := 29) (i := 2) ?_
      refine step_assign_rfl (d := 1) (b := 29) (i := 3) rfl ?_
      refine step_dead (d := 1) (b := 29) (i := 4) ?_
      refine step_dead (d := 1) (b := 29) (i := 5) ?_
      refine step_dead (d := 1) (b := 29) (i := 6) ?_
      refine step_assign_rfl (d := 1) (b := 29) (i := 7) rfl ?_
      refine step_dead (d := 1) (b := 29) (i := 8) ?_
      refine step_dead (d := 1) (b := 29) (i := 9) ?_
      refine step_dead (d := 1) (b := 29) (i := 10) ?_
      refine step_goto (d := 1) (b := 29) (i := 11) ?_
      refine step_ret_entry (d := 1) (b := 32) (i := 0) hCM ?_
      exact ⟨rfl, ⟨(fun _ => ⟨hLenPos, hLenLe, hNoLeadDot, hAllowed, hNoDD⟩), (fun _ => rfl)⟩⟩
    · -- i < len -> bb11 -> bb12..bb20 -> bb21 -> ...
      rw [toNat_ofNat_lt128 hILt64, toNat_ofNat_lt128 hLenLt64] at hT
      have hILt : i < len.toNat := of_decide_eq_true hT
      cases rem with
      | zero => omega
      | succ rem' =>
        let ⟨_, _, _, _, _, _, _, _, _, _, _, hBLt⟩ := hv.byteAt_eq hILt
        let b := Spec.byteAt cm ptr i
        have hBT := trunc_ofNat_u8 hBLt
        have hBndOk : evalBinOp .lt (usz (BitVec.ofNat 128 i)) (usz (BitVec.ofNat 128 len.toNat)) =
            .ok (.bool true) := by
          rw [(evalBinOp_cmp_uint hIT hLenT).1, toNat_ofNat_lt128 hILt64,
              toNat_ofNat_lt128 hLenLt64, decide_eq_true hILt]
        -- bb11: dead 23,22; live 24,25; _25 = _17; _26 = ptrMeta(_1); _27 = _25 < _26; assert -> bb12
        refine step_dead (d := 1) (b := 11) (i := 0) ?_
        refine step_dead (d := 1) (b := 11) (i := 1) ?_
        refine step_live (d := 1) (b := 11) (i := 2) ?_
        refine step_live (d := 1) (b := 11) (i := 3) ?_
        refine step_assign_rfl (d := 1) (b := 11) (i := 4) (checkVal_uint hIT) ?_
        refine step_ptrMetadata (d := 1) (b := 11) (i := 5) hv ?_
        refine step_assign_binop (d := 1) (b := 11) (i := 6) hBndOk rfl ?_
        refine step_assert_bounds_ok (d := 1) (b := 11) (i := 7) ?_
        -- Build continuation at bb21 first (linearly avoids duplicating bb21..bb28 across match arms!)
        have hCont21 : ∀ (allowed : Bool),
            (allowed = true ↔ Spec.isAllowedTabByte b) →
            RunsV2 p1 (body1Post cm ptr len)
              (st 1 21 0 (body1Bb21Locals ptr len i prevDot b allowed s44)
                cm (entryMemoryWithCaller cm)) := by
          intro allowed hAllIff
          -- bb21: live 35,36; _36 = _28; switchInt
          refine step_live (d := 1) (b := 21) (i := 0) ?_
          refine step_live (d := 1) (b := 21) (i := 1) ?_
          refine step_assign_rfl (d := 1) (b := 21) (i := 2) rfl ?_
          refine step_switch_bool (d := 1) (b := 21) (i := 3) (fun hAF => ?_) (fun hAT => ?_)
          · -- allowed = false -> bb22 -> bb30 -> bb31 -> return false
            have hNotAll : ¬ Spec.isAllowedTabByte b := fun h => by
              rw [hAllIff.mpr h] at hAF; cases hAF
            refine step_assign_rfl (d := 1) (b := 22) (i := 0) rfl ?_
            refine step_dead (d := 1) (b := 22) (i := 1) ?_
            refine step_dead (d := 1) (b := 22) (i := 2) ?_
            refine step_goto (d := 1) (b := 22) (i := 3) ?_
            exact body1_bb30_false hCM (fun hvTab => hNotAll (hvTab.2.2.2.1 i hILt))
          · -- allowed = true -> bb23
            subst hAT
            have hIsAll : Spec.isAllowedTabByte b := hAllIff.mp rfl
            have h46T := trunc_ofNat_u8 (n := 46) (by decide)
            have hCont27 : ∀ (s41 : LocalSlot),
                deallocateLocal (entryMemoryWithCaller cm) s41 = .ok (entryMemoryWithCaller cm) →
                ¬ (b = 46 ∧ prevDot = true) →
                RunsV2 p1 (body1Post cm ptr len)
                  (st 1 27 0
                    [ .immediate none,
                      im (.slicePtr ptr len),
                      im (usz (BitVec.ofNat 128 len.toNat)),
                      .dead, .dead, .dead, .dead, .dead, .dead,
                      .immediate none,
                      .dead, .dead, .dead, .dead,
                      im (usz (BitVec.ofNat 128 len.toNat)),
                      .immediate none,
                      .immediate none,
                      im (usz (BitVec.ofNat 128 i)),
                      im (.bool prevDot),
                      im .unit,
                      im .unit,
                      .immediate none,
                      .dead, .dead,
                      im (u8 (BitVec.ofNat 128 b)),
                      .dead,
                      im (usz (BitVec.ofNat 128 len.toNat)),
                      .immediate none,
                      im (.bool true),
                      .immediate none, .immediate none, .immediate none,
                      .immediate none, .immediate none, .immediate none,
                      .dead, .dead,
                      .immediate none,
                      im .unit,
                      .immediate none,
                      .dead,
                      s41,
                      .immediate none,
                      .dead,
                      s44,
                      .immediate none,
                      .dead,
                      .immediate none ]
                    cm (entryMemoryWithCaller cm)) := by
              intro s41 hFree41 hNotDDHere
              have hI1Lt64 : i + 1 < 2 ^ 64 := by omega
              have hI1T := trunc_ofNat_u64 (w := .isize) rfl hI1Lt64
              have h1T := trunc_ofNat_u64 (w := .isize) rfl (n := 1) (by decide)
              -- bb27: _38 = (); dead 41,39,38; live 43; _43 = _24; _18 = _43 == 46; dead 43;
              --       _44 = _17 +_ovf 1; assert ovf -> bb28
              refine step_assign_rfl (d := 1) (b := 27) (i := 0) rfl ?_
              refine step_dead (d := 1) (b := 27) (i := 1) (hFree := hFree41) ?_
              refine step_dead (d := 1) (b := 27) (i := 2) ?_
              refine step_dead (d := 1) (b := 27) (i := 3) ?_
              refine step_live (d := 1) (b := 27) (i := 4) ?_
              refine step_assign_rfl (d := 1) (b := 27) (i := 5) (checkVal_uint hBT) ?_
              refine step_assign_binop (d := 1) (b := 27) (i := 6)
                (evalBinOp_cmp_uint hBT h46T).2.2.2.2 rfl ?_
              refine step_dead (d := 1) (b := 27) (i := 7) ?_
              have hAddOp : evalBinOp .addWithOverflow (usz (BitVec.ofNat 128 i))
                  (usz (BitVec.ofNat 128 1)) =
                  .ok (.tuple [usz (BitVec.ofNat 128 (i + 1)), .bool false]) := by
                have h := evalBinOp_addWithOverflow_uint64 (w := .isize) rfl hIT h1T
                  (by rw [toNat_ofNat_lt128 hILt64, toNat_ofNat_lt128 (by decide)]; omega)
                rw [toNat_ofNat_lt128 hILt64, toNat_ofNat_lt128 (by decide)] at h
                exact h
              refine step_assign_binop_live (d := 1) (b := 27) (i := 8) hAddOp
                (checkVal_tuple2 (checkVal_uint hI1T) rfl) hS44 ?_
              refine step_assert_ovf_ok (d := 1) (b := 27) (i := 9) ?_
              -- bb28: _17 = move _44.0; _20 = (); dead 28,24,21; goto 10
              refine step_assign_rfl (d := 1) (b := 28) (i := 0) (checkVal_uint hI1T) ?_
              refine step_assign_rfl (d := 1) (b := 28) (i := 1) rfl ?_
              refine step_dead (d := 1) (b := 28) (i := 2) ?_
              refine step_dead (d := 1) (b := 28) (i := 3) ?_
              refine step_dead (d := 1) (b := 28) (i := 4) ?_
              refine step_goto (d := 1) (b := 28) (i := 5) ?_
              refine body1_loop hCM hv hLenPos hLenLe hNoLeadDot rem' (i + 1)
                (decide ((BitVec.ofNat 128 b).toNat = (BitVec.ofNat 128 46).toNat))
                (some (usz (BitVec.ofNat 128 len.toNat))) (.immediate none)
                (by omega) ?_ ?_ ?_ (Or.inl ⟨none, rfl⟩)
              · rw [toNat_ofNat_lt128 (by omega), toNat_ofNat_lt128 (by decide)]
                have hSub : i + 1 - 1 = i := Nat.add_sub_cancel i 1
                rw [hSub]
                constructor
                · intro hD; exact ⟨by omega, of_decide_eq_true hD⟩
                · intro ⟨_, hEq⟩; exact decide_eq_true hEq
              · intro j hj
                by_cases hji : j < i
                · exact hAllowed j hji
                · have hEq : j = i := by omega
                  subst hEq; exact hIsAll
              · intro j hj ⟨hJ, hJ1⟩
                by_cases hji : j + 1 < i
                · exact hNoDD j hji ⟨hJ, hJ1⟩
                · have hEq : j + 1 = i := by omega
                  have hJeq : j = i - 1 := by omega
                  have hIpos : 0 < i := by omega
                  rw [hEq] at hJ1
                  rw [hJeq] at hJ
                  exact hNotDDHere ⟨hJ1, hPrev.mpr ⟨hIpos, hJ⟩⟩
            -- bb23: _35 = (); dead 36,35; live 38,39,40; _40 = _24; _39 = _40 == 46; switchInt
            refine step_assign_rfl (d := 1) (b := 23) (i := 0) rfl ?_
            refine step_dead (d := 1) (b := 23) (i := 1) ?_
            refine step_dead (d := 1) (b := 23) (i := 2) ?_
            refine step_live (d := 1) (b := 23) (i := 3) ?_
            refine step_live (d := 1) (b := 23) (i := 4) ?_
            refine step_live (d := 1) (b := 23) (i := 5) ?_
            refine step_assign_rfl (d := 1) (b := 23) (i := 6) (checkVal_uint hBT) ?_
            refine step_assign_binop (d := 1) (b := 23) (i := 7)
              (evalBinOp_cmp_uint hBT h46T).2.2.2.2 rfl ?_
            refine step_switch_bool (d := 1) (b := 23) (i := 8) (fun hDotF => ?_) (fun hDotT => ?_)
            · -- b != 46 -> bb25 -> bb27
              rw [toNat_ofNat_lt128 (by omega), toNat_ofNat_lt128 (by decide)] at hDotF
              have hNe46 : b ≠ 46 := of_decide_eq_false hDotF
              refine step_dead (d := 1) (b := 25) (i := 0) ?_
              refine step_goto (d := 1) (b := 25) (i := 1) ?_
              exact hCont27 .dead rfl (fun h => hNe46 h.1)
            · -- b == 46 -> bb24: dead 40; live 41; _41 = _18; switchInt
              rw [toNat_ofNat_lt128 (by omega), toNat_ofNat_lt128 (by decide)] at hDotT
              have hEq46 : b = 46 := of_decide_eq_true hDotT
              refine step_dead (d := 1) (b := 24) (i := 0) ?_
              refine step_live (d := 1) (b := 24) (i := 1) ?_
              refine step_assign_rfl (d := 1) (b := 24) (i := 2) rfl ?_
              refine step_switch_bool (d := 1) (b := 24) (i := 3) (fun hPF => ?_) (fun hPT => ?_)
              · -- prevDot = false -> bb27
                exact hCont27 (.immediate none) rfl (fun h => by rw [hPF] at h; cases h.2)
              · -- prevDot = true -> bb26 -> bb30 -> return false (consecutive `..`!)
                let ⟨hIpos, hPrev46⟩ := hPrev.mp hPT
                refine step_assign_rfl (d := 1) (b := 26) (i := 0) rfl ?_
                refine step_dead (d := 1) (b := 26) (i := 1) ?_
                refine step_dead (d := 1) (b := 26) (i := 2) ?_
                refine step_dead (d := 1) (b := 26) (i := 3) ?_
                refine step_goto (d := 1) (b := 26) (i := 4) ?_
                refine body1_bb30_false hCM (fun hvTab => ?_)
                have hDD := hvTab.2.2.2.2 (i - 1) (by omega)
                have hSub : i - 1 + 1 = i := by omega
                rw [hSub] at hDD
                exact hDD ⟨hPrev46, hEq46⟩
        -- Build linear chain for `matches!` (bb20, bb13, bb16, bb15, bb14, bb12)
        have hBb20 : Spec.isAllowedTabByte b →
            RunsV2 p1 (body1Post cm ptr len)
              (st 1 20 0
                [ .immediate none,
                  im (.slicePtr ptr len),
                  im (usz (BitVec.ofNat 128 len.toNat)),
                  .dead, .dead, .dead, .dead, .dead, .dead,
                  .immediate none,
                  .dead, .dead, .dead, .dead,
                  im (usz (BitVec.ofNat 128 len.toNat)),
                  .immediate none,
                  .immediate none,
                  im (usz (BitVec.ofNat 128 i)),
                  im (.bool prevDot),
                  im .unit,
                  im .unit,
                  .immediate none,
                  .dead, .dead,
                  im (u8 (BitVec.ofNat 128 b)),
                  .dead,
                  im (usz (BitVec.ofNat 128 len.toNat)),
                  .immediate none,
                  .immediate none,
                  .immediate none, .immediate none, .immediate none,
                  .immediate none, .immediate none, .immediate none,
                  .dead, .dead,
                  .immediate none,
                  .dead, .dead, .dead, .dead,
                  .immediate none,
                  .dead,
                  s44,
                  .immediate none,
                  .dead,
                  .immediate none ]
                cm (entryMemoryWithCaller cm)) := by
          intro hOk
          refine step_assign_rfl (d := 1) (b := 20) (i := 0) rfl ?_
          refine step_goto (d := 1) (b := 20) (i := 1) ?_
          exact hCont21 true ⟨fun _ => hOk, fun _ => rfl⟩
        have hBb13 : ¬ Spec.isAllowedTabByte b →
            RunsV2 p1 (body1Post cm ptr len)
              (st 1 13 0
                [ .immediate none,
                  im (.slicePtr ptr len),
                  im (usz (BitVec.ofNat 128 len.toNat)),
                  .dead, .dead, .dead, .dead, .dead, .dead,
                  .immediate none,
                  .dead, .dead, .dead, .dead,
                  im (usz (BitVec.ofNat 128 len.toNat)),
                  .immediate none,
                  .immediate none,
                  im (usz (BitVec.ofNat 128 i)),
                  im (.bool prevDot),
                  im .unit,
                  im .unit,
                  .immediate none,
                  .dead, .dead,
                  im (u8 (BitVec.ofNat 128 b)),
                  .dead,
                  im (usz (BitVec.ofNat 128 len.toNat)),
                  .immediate none,
                  .immediate none,
                  .immediate none, .immediate none, .immediate none,
                  .immediate none, .immediate none, .immediate none,
                  .dead, .dead,
                  .immediate none,
                  .dead, .dead, .dead, .dead,
                  .immediate none,
                  .dead,
                  s44,
                  .immediate none,
                  .dead,
                  .immediate none ]
                cm (entryMemoryWithCaller cm)) := by
          intro hNo
          refine step_assign_rfl (d := 1) (b := 13) (i := 0) rfl ?_
          refine step_goto (d := 1) (b := 13) (i := 1) ?_
          exact hCont21 false ⟨(fun h => by cases h), (fun h => False.elim (hNo h))⟩
        have hBb16 : ¬ (97 ≤ b ∧ b ≤ 122) → ¬ (65 ≤ b ∧ b ≤ 90) → ¬ (48 ≤ b ∧ b ≤ 57) →
            RunsV2 p1 (body1Post cm ptr len)
              (st 1 16 0
                [ .immediate none,
                  im (.slicePtr ptr len),
                  im (usz (BitVec.ofNat 128 len.toNat)),
                  .dead, .dead, .dead, .dead, .dead, .dead,
                  .immediate none,
                  .dead, .dead, .dead, .dead,
                  im (usz (BitVec.ofNat 128 len.toNat)),
                  .immediate none,
                  .immediate none,
                  im (usz (BitVec.ofNat 128 i)),
                  im (.bool prevDot),
                  im .unit,
                  im .unit,
                  .immediate none,
                  .dead, .dead,
                  im (u8 (BitVec.ofNat 128 b)),
                  .dead,
                  im (usz (BitVec.ofNat 128 len.toNat)),
                  .immediate none,
                  .immediate none,
                  .immediate none, .immediate none, .immediate none,
                  .immediate none, .immediate none, .immediate none,
                  .dead, .dead,
                  .immediate none,
                  .dead, .dead, .dead, .dead,
                  .immediate none,
                  .dead,
                  s44,
                  .immediate none,
                  .dead,
                  .immediate none ]
                cm (entryMemoryWithCaller cm)) := by
          intro hNotLo hNotHi hNotDig
          refine step_switch_u8_punct (d := 1) (b := 16) (i := 0) hBT
            (fun hM => ?_) (fun hO => ?_)
          · rw [toNat_ofNat_lt128 (by omega)] at hM
            exact hBb20 (Or.inr (Or.inr (Or.inr hM)))
          · rw [toNat_ofNat_lt128 (by omega)] at hO
            refine hBb13 (fun hA => ?_)
            unfold Spec.isAllowedTabByte at hA
            omega
        have hBb15 : ¬ (97 ≤ b ∧ b ≤ 122) → ¬ (65 ≤ b ∧ b ≤ 90) →
            RunsV2 p1 (body1Post cm ptr len)
              (st 1 15 0
                [ .immediate none,
                  im (.slicePtr ptr len),
                  im (usz (BitVec.ofNat 128 len.toNat)),
                  .dead, .dead, .dead, .dead, .dead, .dead,
                  .immediate none,
                  .dead, .dead, .dead, .dead,
                  im (usz (BitVec.ofNat 128 len.toNat)),
                  .immediate none,
                  .immediate none,
                  im (usz (BitVec.ofNat 128 i)),
                  im (.bool prevDot),
                  im .unit,
                  im .unit,
                  .immediate none,
                  .dead, .dead,
                  im (u8 (BitVec.ofNat 128 b)),
                  .dead,
                  im (usz (BitVec.ofNat 128 len.toNat)),
                  .immediate none,
                  .immediate none,
                  .immediate none, .immediate none, .immediate none,
                  .immediate none, .immediate none, .immediate none,
                  .dead, .dead,
                  .immediate none,
                  .dead, .dead, .dead, .dead,
                  .immediate none,
                  .dead,
                  s44,
                  .immediate none,
                  .dead,
                  .immediate none ]
                cm (entryMemoryWithCaller cm)) := by
          intro hNotLo hNotHi
          have h48T := trunc_ofNat_u8 (n := 48) (by decide)
          have h57T := trunc_ofNat_u8 (n := 57) (by decide)
          refine step_assign_binop (d := 1) (b := 15) (i := 0)
            (evalBinOp_cmp_uint h48T hBT).2.1 rfl ?_
          refine step_switch_bool (d := 1) (b := 15) (i := 1) (fun hF => ?_) (fun hT => ?_)
          · rw [toNat_ofNat_lt128 (by decide), toNat_ofNat_lt128 (by omega)] at hF
            have hN : ¬ (48 ≤ b) := of_decide_eq_false hF
            exact hBb16 hNotLo hNotHi (fun h => hN h.1)
          · rw [toNat_ofNat_lt128 (by decide), toNat_ofNat_lt128 (by omega)] at hT
            have hGe48 : 48 ≤ b := of_decide_eq_true hT
            refine step_assign_binop (d := 1) (b := 17) (i := 0)
              (evalBinOp_cmp_uint hBT h57T).2.1 rfl ?_
            refine step_switch_bool (d := 1) (b := 17) (i := 1) (fun hF2 => ?_) (fun hT2 => ?_)
            · rw [toNat_ofNat_lt128 (by omega), toNat_ofNat_lt128 (by decide)] at hF2
              have hN2 : ¬ (b ≤ 57) := of_decide_eq_false hF2
              exact hBb16 hNotLo hNotHi (fun h => hN2 h.2)
            · rw [toNat_ofNat_lt128 (by omega), toNat_ofNat_lt128 (by decide)] at hT2
              have hLe57 : b ≤ 57 := of_decide_eq_true hT2
              exact hBb20 (Or.inr (Or.inr (Or.inl ⟨hGe48, hLe57⟩)))
        have hBb14 : ¬ (97 ≤ b ∧ b ≤ 122) →
            RunsV2 p1 (body1Post cm ptr len)
              (st 1 14 0
                [ .immediate none,
                  im (.slicePtr ptr len),
                  im (usz (BitVec.ofNat 128 len.toNat)),
                  .dead, .dead, .dead, .dead, .dead, .dead,
                  .immediate none,
                  .dead, .dead, .dead, .dead,
                  im (usz (BitVec.ofNat 128 len.toNat)),
                  .immediate none,
                  .immediate none,
                  im (usz (BitVec.ofNat 128 i)),
                  im (.bool prevDot),
                  im .unit,
                  im .unit,
                  .immediate none,
                  .dead, .dead,
                  im (u8 (BitVec.ofNat 128 b)),
                  .dead,
                  im (usz (BitVec.ofNat 128 len.toNat)),
                  .immediate none,
                  .immediate none,
                  .immediate none, .immediate none, .immediate none,
                  .immediate none, .immediate none, .immediate none,
                  .dead, .dead,
                  .immediate none,
                  .dead, .dead, .dead, .dead,
                  .immediate none,
                  .dead,
                  s44,
                  .immediate none,
                  .dead,
                  .immediate none ]
                cm (entryMemoryWithCaller cm)) := by
          intro hNotLo
          have h65T := trunc_ofNat_u8 (n := 65) (by decide)
          have h90T := trunc_ofNat_u8 (n := 90) (by decide)
          refine step_assign_binop (d := 1) (b := 14) (i := 0)
            (evalBinOp_cmp_uint h65T hBT).2.1 rfl ?_
          refine step_switch_bool (d := 1) (b := 14) (i := 1) (fun hF => ?_) (fun hT => ?_)
          · rw [toNat_ofNat_lt128 (by decide), toNat_ofNat_lt128 (by omega)] at hF
            have hN : ¬ (65 ≤ b) := of_decide_eq_false hF
            exact hBb15 hNotLo (fun h => hN h.1)
          · rw [toNat_ofNat_lt128 (by decide), toNat_ofNat_lt128 (by omega)] at hT
            have hGe65 : 65 ≤ b := of_decide_eq_true hT
            refine step_assign_binop (d := 1) (b := 18) (i := 0)
              (evalBinOp_cmp_uint hBT h90T).2.1 rfl ?_
            refine step_switch_bool (d := 1) (b := 18) (i := 1) (fun hF2 => ?_) (fun hT2 => ?_)
            · rw [toNat_ofNat_lt128 (by omega), toNat_ofNat_lt128 (by decide)] at hF2
              have hN2 : ¬ (b ≤ 90) := of_decide_eq_false hF2
              exact hBb15 hNotLo (fun h => hN2 h.2)
            · rw [toNat_ofNat_lt128 (by omega), toNat_ofNat_lt128 (by decide)] at hT2
              have hLe90 : b ≤ 90 := of_decide_eq_true hT2
              exact hBb20 (Or.inr (Or.inl ⟨hGe65, hLe90⟩))
        -- bb12: _24 = (*_1)[_25]; dead 25; live 28; nop; _33 = 97 <= _24; switchInt
        have h97T := trunc_ofNat_u8 (n := 97) (by decide)
        have h122T := trunc_ofNat_u8 (n := 122) (by decide)
        refine step_read_slice_byte (d := 1) (b := 12) (i := 0) hv hILt ?_
        refine step_dead (d := 1) (b := 12) (i := 1) ?_
        refine step_live (d := 1) (b := 12) (i := 2) ?_
        refine step_nop (d := 1) (b := 12) (i := 3) ?_
        refine step_assign_binop (d := 1) (b := 12) (i := 4)
          (evalBinOp_cmp_uint h97T hBT).2.1 rfl ?_
        refine step_switch_bool (d := 1) (b := 12) (i := 5) (fun hF => ?_) (fun hT => ?_)
        · rw [toNat_ofNat_lt128 (by decide), toNat_ofNat_lt128 (by omega)] at hF
          have hN : ¬ (97 ≤ b) := of_decide_eq_false hF
          exact hBb14 (fun h => hN h.1)
        · rw [toNat_ofNat_lt128 (by decide), toNat_ofNat_lt128 (by omega)] at hT
          have hGe97 : 97 ≤ b := of_decide_eq_true hT
          refine step_assign_binop (d := 1) (b := 19) (i := 0)
            (evalBinOp_cmp_uint hBT h122T).2.1 rfl ?_
          refine step_switch_bool (d := 1) (b := 19) (i := 1) (fun hF2 => ?_) (fun hT2 => ?_)
          · rw [toNat_ofNat_lt128 (by omega), toNat_ofNat_lt128 (by decide)] at hF2
            have hN2 : ¬ (b ≤ 122) := of_decide_eq_false hF2
            exact hBb14 (fun h => hN2 h.2)
          · rw [toNat_ofNat_lt128 (by omega), toNat_ofNat_lt128 (by decide)] at hT2
            have hLe122 : b ≤ 122 := of_decide_eq_true hT2
            exact hBb20 (Or.inl ⟨hGe97, hLe122⟩)

private theorem is_safe_tab_id_bytes_ok (q : Query)
    (hValid : ValidEntryArgsV2 Captured.body_1 q) :
    WellFormedV2 p1 q ∧ ¬ DivergesV2 p1 q ∧
      match q.args with
      | [.slicePtr ptr len] =>
        ∃ out : Out,
          BehaviorV2 p1 q (.returned out) ∧
          out.callerMem = q.callerMem ∧
          match out.ret with
          | .bool ok => ok = true ↔ tabIdValidProp q.callerMem ptr len.toNat
          | _ => False
      | _ => False := by
  let ⟨ptr, len, hArgs, hCM, hv⟩ := sliceU8Valid_of_entry rfl hValid
  cases q with | mk args cm =>
  dsimp only at hArgs hCM hv; subst hArgs
  have hInit := initStateV2_entry (p := p1) (body := Captured.body_1)
    (args := [.slicePtr ptr len]) (cm := cm) (hValid := hValid)
  have hLenLt64 : len.toNat < 2 ^ 64 := Nat.lt_trans hv.hLenLt isizeMaxBytes_lt_pow64
  have hLenT := trunc_ofNat_u64 (w := .isize) rfl hLenLt64
  have h0T := trunc_ofNat_u64 (w := .isize) rfl (n := 0) (by decide)
  have h128T := trunc_ofNat_u64 (w := .isize) rfl (n := 128) (by decide)
  have hRuns : RunsV2 p1 (body1Post cm ptr len)
      (st 1 0 0 (initLocalsLoop Captured.body_1 [.slicePtr ptr len] 0 Captured.body_1.locals)
        cm (entryMemoryWithCaller cm)) := by
    -- bb0: live 2,3; _3 = &(*_1); _2 = sliceLen(move _3) -> bb1
    refine step_live (d := 1) (b := 0) (i := 0) ?_
    refine step_live (d := 1) (b := 0) (i := 1) ?_
    refine step_reborrow_slice (d := 1) (b := 0) (i := 2) hv ?_
    refine step_sliceLen (d := 1) (b := 0) (i := 3) hv ?_
    -- bb1: dead 3; live 4,5,6; _6 = _2; _5 = _6 == 0; switchInt
    refine step_dead (d := 1) (b := 1) (i := 0) ?_
    refine step_live (d := 1) (b := 1) (i := 1) ?_
    refine step_live (d := 1) (b := 1) (i := 2) ?_
    refine step_live (d := 1) (b := 1) (i := 3) ?_
    refine step_assign_rfl (d := 1) (b := 1) (i := 4) (checkVal_uint hLenT) ?_
    refine step_assign_binop (d := 1) (b := 1) (i := 5)
      (evalBinOp_cmp_uint hLenT h0T).2.2.2.2 rfl ?_
    refine step_switch_bool (d := 1) (b := 1) (i := 6) (fun hNe0 => ?_) (fun hEq0 => ?_)
    · -- len != 0 -> bb3
      rw [toNat_ofNat_lt128 hLenLt64, toNat_ofNat_lt128 (by decide)] at hNe0
      have hLenPos : 1 ≤ len.toNat := by have := of_decide_eq_false hNe0; omega
      refine step_dead (d := 1) (b := 3) (i := 0) ?_
      refine step_live (d := 1) (b := 3) (i := 1) ?_
      refine step_live (d := 1) (b := 3) (i := 2) ?_
      refine step_assign_rfl (d := 1) (b := 3) (i := 3) (checkVal_uint hLenT) ?_
      refine step_assign_binop (d := 1) (b := 3) (i := 4)
        (evalBinOp_cmp_uint hLenT h128T).2.2.1 rfl ?_
      refine step_switch_bool (d := 1) (b := 3) (i := 5) (fun hLe128 => ?_) (fun hGt128 => ?_)
      · -- len <= 128 -> bb6
        rw [toNat_ofNat_lt128 hLenLt64, toNat_ofNat_lt128 (by decide)] at hLe128
        have hLenLe : len.toNat ≤ Spec.maxTabIdLen := by
          have : ¬ (len.toNat > 128) := of_decide_eq_false hLe128
          unfold Spec.maxTabIdLen; omega
        have h0Lt : 0 < len.toNat := by omega
        let ⟨_, _, _, _, _, _, _, _, _, _, _, hB0Lt⟩ := hv.byteAt_eq h0Lt
        have hB0T := trunc_ofNat_u8 hB0Lt
        have h46T := trunc_ofNat_u8 (n := 46) (by decide)
        have hBnd0 : evalBinOp .lt (usz (BitVec.ofNat 128 0)) (usz (BitVec.ofNat 128 len.toNat)) =
            .ok (.bool true) := by
          rw [(evalBinOp_cmp_uint h0T hLenT).1, toNat_ofNat_lt128 (by decide),
              toNat_ofNat_lt128 hLenLt64, decide_eq_true h0Lt]
        -- bb6: dead 8; _4 = (); dead 7,5,4; live 10,11,12,13; _13 = 0; _14 = ptrMeta(_1);
        --      _15 = _13 < _14; assert bounds -> bb7
        refine step_dead (d := 1) (b := 6) (i := 0) ?_
        refine step_assign_rfl (d := 1) (b := 6) (i := 1) rfl ?_
        refine step_dead (d := 1) (b := 6) (i := 2) ?_
        refine step_dead (d := 1) (b := 6) (i := 3) ?_
        refine step_dead (d := 1) (b := 6) (i := 4) ?_
        refine step_live (d := 1) (b := 6) (i := 5) ?_
        refine step_live (d := 1) (b := 6) (i := 6) ?_
        refine step_live (d := 1) (b := 6) (i := 7) ?_
        refine step_live (d := 1) (b := 6) (i := 8) ?_
        refine step_assign_rfl (d := 1) (b := 6) (i := 9) rfl ?_
        refine step_ptrMetadata (d := 1) (b := 6) (i := 10) hv ?_
        refine step_assign_binop (d := 1) (b := 6) (i := 11) hBnd0 rfl ?_
        refine step_assert_bounds_ok (d := 1) (b := 6) (i := 12) ?_
        -- bb7: _12 = (*_1)[_13]; _11 = _12 == 46; switchInt
        refine step_read_slice_byte (d := 1) (b := 7) (i := 0) hv h0Lt ?_
        refine step_assign_binop (d := 1) (b := 7) (i := 1)
          (evalBinOp_cmp_uint hB0T h46T).2.2.2.2 rfl ?_
        refine step_switch_bool (d := 1) (b := 7) (i := 2) (fun hNotDot => ?_) (fun hIsDot => ?_)
        · -- b[0] != '.' -> bb9 -> bb10 (loop!)
          rw [toNat_ofNat_lt128 (by omega), toNat_ofNat_lt128 (by decide)] at hNotDot
          have hNoLeadDot : Spec.byteAt cm ptr 0 ≠ 46 := of_decide_eq_false hNotDot
          refine step_dead (d := 1) (b := 9) (i := 0) ?_
          refine step_dead (d := 1) (b := 9) (i := 1) ?_
          refine step_assign_rfl (d := 1) (b := 9) (i := 2) rfl ?_
          refine step_dead (d := 1) (b := 9) (i := 3) ?_
          refine step_dead (d := 1) (b := 9) (i := 4) ?_
          refine step_live (d := 1) (b := 9) (i := 5) ?_
          refine step_assign_rfl (d := 1) (b := 9) (i := 6) rfl ?_
          refine step_live (d := 1) (b := 9) (i := 7) ?_
          refine step_assign_rfl (d := 1) (b := 9) (i := 8) rfl ?_
          refine step_live (d := 1) (b := 9) (i := 9) ?_
          refine step_goto (d := 1) (b := 9) (i := 10) ?_
          exact body1_loop hCM hv hLenPos hLenLe hNoLeadDot len.toNat 0 false none (.immediate none)
            (Nat.zero_add _)
            ⟨(fun h => by cases h), (fun ⟨h, _⟩ => by omega)⟩
            (fun j hj => by omega)
            (fun j hj => by omega)
            (Or.inl ⟨none, rfl⟩)
        · -- b[0] == '.' -> bb8 -> bb31 -> return false
          rw [toNat_ofNat_lt128 (by omega), toNat_ofNat_lt128 (by decide)] at hIsDot
          have hLeadDot : Spec.byteAt cm ptr 0 = 46 := of_decide_eq_true hIsDot
          refine step_dead (d := 1) (b := 8) (i := 0) ?_
          refine step_dead (d := 1) (b := 8) (i := 1) ?_
          refine step_assign_rfl (d := 1) (b := 8) (i := 2) rfl ?_
          refine step_dead (d := 1) (b := 8) (i := 3) ?_
          refine step_dead (d := 1) (b := 8) (i := 4) ?_
          refine step_goto (d := 1) (b := 8) (i := 5) ?_
          exact body1_bb31_false hCM (fun hvTab => hvTab.2.2.1 hLeadDot)
      · -- len > 128 -> bb4 -> bb5 -> bb31 -> return false
        rw [toNat_ofNat_lt128 hLenLt64, toNat_ofNat_lt128 (by decide)] at hGt128
        have hGt : len.toNat > 128 := of_decide_eq_true hGt128
        refine step_dead (d := 1) (b := 4) (i := 0) ?_
        refine step_goto (d := 1) (b := 4) (i := 1) ?_
        refine step_assign_rfl (d := 1) (b := 5) (i := 0) rfl ?_
        refine step_dead (d := 1) (b := 5) (i := 1) ?_
        refine step_dead (d := 1) (b := 5) (i := 2) ?_
        refine step_dead (d := 1) (b := 5) (i := 3) ?_
        refine step_goto (d := 1) (b := 5) (i := 4) ?_
        exact body1_bb31_false hCM (fun hvTab => by
          unfold tabIdValidProp Spec.maxTabIdLen at hvTab; omega)
    · -- len == 0 -> bb2 -> bb5 -> bb31 -> return false
      rw [toNat_ofNat_lt128 hLenLt64, toNat_ofNat_lt128 (by decide)] at hEq0
      have h0 : len.toNat = 0 := of_decide_eq_true hEq0
      refine step_dead (d := 1) (b := 2) (i := 0) ?_
      refine step_goto (d := 1) (b := 2) (i := 1) ?_
      refine step_assign_rfl (d := 1) (b := 5) (i := 0) rfl ?_
      refine step_dead (d := 1) (b := 5) (i := 1) ?_
      refine step_dead (d := 1) (b := 5) (i := 2) ?_
      refine step_dead (d := 1) (b := 5) (i := 3) ?_
      refine step_goto (d := 1) (b := 5) (i := 4) ?_
      exact body1_bb31_false hCM (fun hvTab => by unfold tabIdValidProp at hvTab; omega)
  let ⟨hWf, hNDiv, o, hBeh, hPost⟩ := wf_ndiv_beh_of_runsV2 hInit hRuns
  cases o with
  | returned out => exact ⟨hWf, hNDiv, out, hBeh, hPost⟩
  | unwound => exact False.elim hPost
  | aborted => exact False.elim hPost

/-! ## Part 3: `sniff_image_kind` (`body_2`, 104 blocks, 169 locals) -/

private noncomputable abbrev p2 : Program := entryProgForBody Captured.program 2

private def body2Post (cm : CallerMemory) (ptr : PtrVal) (len : UInt64) : TerminalOut → Prop
  | .returned out =>
    out.callerMem = cm ∧
    match Spec.expectedImageKind (Spec.byteAt cm ptr) len.toNat with
    | none => out.ret = .adtVal 0 (.tuple [])
    | some vi => out.ret = .adtVal 1 (.tuple [.enumVal Spec.imageKindEnumTy vi])
  | _ => False

private def metaOrCond2_c0 : List Nat := [10, 11, 15, 16, 20, 21, 25, 26, 30, 31, 35, 36, 40, 41]
private def metaOrCond2_c1 : List Nat := [45, 46, 55, 56, 60, 61, 65, 66, 75, 76, 80, 81, 85, 86]
private def metaOrCond2_c2 : List Nat := [90, 91, 95, 96, 100, 101, 105, 106, 115, 116, 120, 121, 125, 126]
private def metaOrCond2_c3 : List Nat := [130, 131, 135, 136, 140, 141, 145, 146, 150, 151, 160, 161, 165, 166]

private def isMetaOrCond2 (k : Nat) : Bool :=
  metaOrCond2_c0.contains k || metaOrCond2_c1.contains k ||
  metaOrCond2_c2.contains k || metaOrCond2_c3.contains k

private abbrev baseLive2 (k : Nat) : Prop := isMetaOrCond2 k = true
private abbrev secLive2 (g k : Nat) : Prop := isMetaOrCond2 k = true ∨ k = g

private theorem list_contains_all {xs : List Nat} {f : Nat → Bool}
    (hAll : xs.all f = true) {k : Nat} (hk : xs.contains k = true) : f k = true := by
  induction xs with
  | nil => cases hk
  | cons x xs ih =>
    change (f x && xs.all f) = true at hAll
    cases hfx : f x with
    | false => rw [hfx] at hAll; cases hAll
    | true =>
      rw [hfx] at hAll
      rw [List.contains_cons] at hk
      cases hxk : (k == x) with
      | true => have := eq_of_beq hxk; subst this; exact hfx
      | false => rw [hxk] at hk; exact ih hAll hk

private theorem baseLive2_props :
    ∀ k, baseLive2 k → k ≥ 3 ∧ k < 169 ∧ hasStorageAnnotation Captured.body_2 k = false := by
  have checkPred : ∀ xs : List Nat,
      xs.all (fun k => Nat.ble 3 k && Nat.blt k 169 && !hasStorageAnnotation Captured.body_2 k) = true →
      ∀ k, xs.contains k = true → k ≥ 3 ∧ k < 169 ∧ hasStorageAnnotation Captured.body_2 k = false := by
    intro xs hAll k hk
    have h := list_contains_all hAll hk
    cases h1 : Nat.ble 3 k with
    | false => rw [h1] at h; cases h
    | true =>
      cases h2 : Nat.blt k 169 with
      | false => rw [h1, h2] at h; cases h
      | true =>
        cases h3 : hasStorageAnnotation Captured.body_2 k with
        | true => rw [h1, h2, h3] at h; cases h
        | false =>
          have hLt : k + 1 ≤ 169 := Nat.le_of_ble_eq_true h2
          exact ⟨Nat.le_of_ble_eq_true h1, by omega, rfl⟩
  have h0 : metaOrCond2_c0.all (fun k => Nat.ble 3 k && Nat.blt k 169 && !hasStorageAnnotation Captured.body_2 k) = true := by rfl
  have h1 : metaOrCond2_c1.all (fun k => Nat.ble 3 k && Nat.blt k 169 && !hasStorageAnnotation Captured.body_2 k) = true := by rfl
  have h2 : metaOrCond2_c2.all (fun k => Nat.ble 3 k && Nat.blt k 169 && !hasStorageAnnotation Captured.body_2 k) = true := by rfl
  have h3 : metaOrCond2_c3.all (fun k => Nat.ble 3 k && Nat.blt k 169 && !hasStorageAnnotation Captured.body_2 k) = true := by rfl
  intro k hk
  unfold baseLive2 isMetaOrCond2 at hk
  cases hc0 : metaOrCond2_c0.contains k with
  | true => exact checkPred _ h0 k hc0
  | false =>
    rw [hc0] at hk
    cases hc1 : metaOrCond2_c1.contains k with
    | true => exact checkPred _ h1 k hc1
    | false =>
      rw [hc1] at hk
      cases hc2 : metaOrCond2_c2.contains k with
      | true => exact checkPred _ h2 k hc2
      | false =>
        rw [hc2] at hk
        exact checkPred _ h3 k hk

private abbrev isPng (b : Nat → Nat) (n : Nat) : Prop :=
  n ≥ 8 ∧ b 0 = 137 ∧ b 1 = 80 ∧ b 2 = 78 ∧ b 3 = 71 ∧ b 4 = 13 ∧ b 5 = 10 ∧ b 6 = 26 ∧ b 7 = 10

private abbrev isJpg (b : Nat → Nat) (n : Nat) : Prop :=
  n ≥ 3 ∧ b 0 = 255 ∧ b 1 = 216 ∧ b 2 = 255

private abbrev isGif (b : Nat → Nat) (n : Nat) : Prop :=
  n ≥ 6 ∧ b 0 = 71 ∧ b 1 = 73 ∧ b 2 = 70 ∧ b 3 = 56 ∧ (b 4 = 55 ∨ b 4 = 57) ∧ b 5 = 97

private abbrev isWebp (b : Nat → Nat) (n : Nat) : Prop :=
  n ≥ 12 ∧ b 0 = 82 ∧ b 1 = 73 ∧ b 2 = 70 ∧ b 3 = 70 ∧ b 8 = 87 ∧ b 9 = 69 ∧ b 10 = 66 ∧ b 11 = 80

private abbrev isBmp (b : Nat → Nat) (n : Nat) : Prop :=
  n ≥ 26 ∧ b 0 = 66 ∧ b 1 = 77

private theorem body2_bb103_some {cm : CallerMemory} {ptr : PtrVal} {len : UInt64}
    {vi : Nat} {l : List LocalSlot}
    (hCM : validCallerMemory cm = true)
    (hInv : Ret2Inv l (.adtVal 1 (.tuple [.enumVal Spec.imageKindEnumTy vi])))
    (hExp : Spec.expectedImageKind (Spec.byteAt cm ptr) len.toNat = some vi) :
    RunsV2 p2 (body2Post cm ptr len) (st 2 103 0 l cm (entryMemoryWithCaller cm)) := by
  refine step_ret_entry (d := 2) (b := 103) (i := 0) hCM ?_ (hRetSlot := hInv.h0)
  change cm = cm ∧ _
  rw [hExp]
  exact ⟨rfl, rfl⟩

private theorem body2_bb102_some {cm : CallerMemory} {ptr : PtrVal} {len : UInt64}
    {vi : Nat} {l : List LocalSlot}
    (hCM : validCallerMemory cm = true)
    (hInv : Ret2Inv l (.adtVal 1 (.tuple [.enumVal Spec.imageKindEnumTy vi])))
    (hExp : Spec.expectedImageKind (Spec.byteAt cm ptr) len.toNat = some vi) :
    RunsV2 p2 (body2Post cm ptr len) (st 2 102 0 l cm (entryMemoryWithCaller cm)) := by
  refine step_dead_ret2 (d := 2) (b := 102) (i := 0) hInv (fun l1 hInv1 => ?_)
  refine step_goto (d := 2) (b := 102) (i := 1) ?_
  exact body2_bb103_some hCM hInv1 hExp

private theorem body2_bb101 {cm : CallerMemory} {ptr : PtrVal} {len : UInt64}
    {l : List LocalSlot}
    (hCM : validCallerMemory cm = true)
    (hInv : Body2Inv l ptr len (secLive2 154))
    (hNotPng : ¬ isPng (Spec.byteAt cm ptr) len.toNat)
    (hNotJpg : ¬ isJpg (Spec.byteAt cm ptr) len.toNat)
    (hNotGif : ¬ isGif (Spec.byteAt cm ptr) len.toNat)
    (hNotWebp : ¬ isWebp (Spec.byteAt cm ptr) len.toNat)
    (hNotBmp : ¬ isBmp (Spec.byteAt cm ptr) len.toNat) :
    RunsV2 p2 (body2Post cm ptr len) (st 2 101 0 l cm (entryMemoryWithCaller cm)) := by
  refine step_assign_unit_b2 (d := 2) (b := 101) (i := 0) hInv (fun l1 hInv1 => ?_)
  refine step_dead_b2 (d := 2) (b := 101) (i := 1) hInv1 (fun l2 hInv2 _ => ?_)
  refine step_dead_b2 (d := 2) (b := 101) (i := 2) hInv2 (fun l3 hInv3 _ => ?_)
  refine step_dead_b2 (d := 2) (b := 101) (i := 3) hInv3 (fun l4 hInv4 _ => ?_)
  have hInv4' : Body2Inv l4 ptr len baseLive2 := body2Inv_mono hInv4 (fun _ hk => Or.inl hk)
  refine step_dead_b2 (d := 2) (b := 101) (i := 4) hInv4' (fun l5 hInv5 _ => ?_)
  refine step_assign_none_image_kind_b2 (d := 2) (b := 101) (i := 5) hInv5 (fun l6 hInv6 => ?_)
  refine step_dead_ret2 (d := 2) (b := 101) (i := 6) hInv6 (fun l7 hInv7 => ?_)
  refine step_goto (d := 2) (b := 101) (i := 7) ?_
  refine step_ret_entry (d := 2) (b := 103) (i := 0) hCM ?_ (hRetSlot := hInv7.h0)
  have hExp : Spec.expectedImageKind (Spec.byteAt cm ptr) len.toNat = none := by
    unfold Spec.expectedImageKind
    rw [ite_eq_right hNotPng, ite_eq_right hNotJpg, ite_eq_right hNotGif, ite_eq_right hNotWebp, ite_eq_right hNotBmp]
  change cm = cm ∧ _
  rw [hExp]
  exact ⟨rfl, rfl⟩

private theorem body2_bb92 {cm : CallerMemory} {ptr : PtrVal} {len : UInt64}
    {l : List LocalSlot}
    (hCM : validCallerMemory cm = true) (hv : SliceU8Valid cm ptr len)
    (hInv : Body2Inv l ptr len (secLive2 109))
    (hNotPng : ¬ isPng (Spec.byteAt cm ptr) len.toNat)
    (hNotJpg : ¬ isJpg (Spec.byteAt cm ptr) len.toNat)
    (hNotGif : ¬ isGif (Spec.byteAt cm ptr) len.toNat)
    (hNotWebp : ¬ isWebp (Spec.byteAt cm ptr) len.toNat) :
    RunsV2 p2 (body2Post cm ptr len) (st 2 92 0 l cm (entryMemoryWithCaller cm)) := by
  refine step_assign_unit_b2 (d := 2) (b := 92) (i := 0) hInv (fun l1 hInv1 => ?_)
  refine step_dead_b2 (d := 2) (b := 92) (i := 1) hInv1 (fun l2 hInv2 _ => ?_)
  refine step_dead_b2 (d := 2) (b := 92) (i := 2) hInv2 (fun l3 hInv3 _ => ?_)
  refine step_dead_b2 (d := 2) (b := 92) (i := 3) hInv3 (fun l4 hInv4 _ => ?_)
  refine step_dead_b2 (d := 2) (b := 92) (i := 4) hInv4 (fun l5 hInv5 _ => ?_)
  refine step_dead_b2 (d := 2) (b := 92) (i := 5) hInv5 (fun l6 hInv6 _ => ?_)
  refine step_dead_b2 (d := 2) (b := 92) (i := 6) hInv6 (fun l7 hInv7 _ => ?_)
  refine step_dead_b2 (d := 2) (b := 92) (i := 7) hInv7 (fun l8 hInv8 _ => ?_)
  refine step_dead_b2 (d := 2) (b := 92) (i := 8) hInv8 (fun l9 hInv9 _ => ?_)
  refine step_dead_b2 (d := 2) (b := 92) (i := 9) hInv9 (fun l10 hInv10 _ => ?_)
  have hInv10' : Body2Inv l10 ptr len baseLive2 := body2Inv_mono hInv10 (fun _ hk => Or.inl hk)
  refine step_dead_b2 (d := 2) (b := 92) (i := 10) hInv10' (fun l11 hInv11 _ => ?_)
  refine step_len_ge_b2 (d := 2) (b := 92) (i := 11) (gLid := 154) (condLid := 155) (tmpLid := 156)
    (k := 26) (tFail := 94) (tPass := 93) hv hInv11
    (fun lf hInvF hLt => ?_) (fun lp hInvP hGe => ?_)
  · refine step_dead_b2 (d := 2) (b := 94) (i := 0) hInvF (fun l12 hInv12 _ => ?_)
    refine step_goto (d := 2) (b := 94) (i := 1) ?_
    exact body2_bb101 hCM hInv12 hNotPng hNotJpg hNotGif hNotWebp (fun h => by omega)
  · refine step_dead_b2 (d := 2) (b := 93) (i := 0) hInvP (fun l12 hInv12 _ => ?_)
    refine step_byte_eq_b2 (d := 2) (bCheck := 93) (bCmp := 95) (i := 1)
      (eqLid := 157) (bLid := 158) (idxLid := 159) (metaLid := 160) (bndLid := 161)
      (idxVal := 0) (byteVal := 66) (tFalse := 100) (tTrue := 96)
      hv hInv12 (by omega)
      (fun lf hF hNe => ?_) (fun lt hT hB0 => ?_)
    · refine step_dead_b2 (d := 2) (b := 100) (i := 0) hF (fun l13 hInv13 _ => ?_)
      refine step_dead_b2 (d := 2) (b := 100) (i := 1) hInv13 (fun l14 hInv14 _ => ?_)
      refine step_goto (d := 2) (b := 100) (i := 2) ?_
      exact body2_bb101 hCM hInv14 hNotPng hNotJpg hNotGif hNotWebp (fun h => hNe h.2.1)
    · refine step_dead_b2 (d := 2) (b := 96) (i := 0) hT (fun l13 hInv13 _ => ?_)
      refine step_dead_b2 (d := 2) (b := 96) (i := 1) hInv13 (fun l14 hInv14 _ => ?_)
      refine step_byte_eq_b2 (d := 2) (bCheck := 96) (bCmp := 97) (i := 2)
        (eqLid := 162) (bLid := 163) (idxLid := 164) (metaLid := 165) (bndLid := 166)
        (idxVal := 1) (byteVal := 77) (tFalse := 99) (tTrue := 98)
        hv hInv14 (by omega)
        (fun lf hF hNe => ?_) (fun lt hT hB1 => ?_)
      · refine step_dead_b2 (d := 2) (b := 99) (i := 0) hF (fun l15 hInv15 _ => ?_)
        refine step_dead_b2 (d := 2) (b := 99) (i := 1) hInv15 (fun l16 hInv16 _ => ?_)
        refine step_goto (d := 2) (b := 99) (i := 2) ?_
        exact body2_bb101 hCM hInv16 hNotPng hNotJpg hNotGif hNotWebp (fun h => hNe h.2.2)
      · refine step_dead_b2 (d := 2) (b := 98) (i := 0) hT (fun l15 hInv15 _ => ?_)
        refine step_dead_b2 (d := 2) (b := 98) (i := 1) hInv15 (fun l16 hInv16 _ => ?_)
        refine step_assign_some_image_kind_b2 (d := 2) (b := 98) (i := 2)
          (enumLid := 168) (vi := 4) hInv16 (fun lr0 hR0 => ?_)
        refine step_dead_ret2 (d := 2) (b := 98) (i := 5) hR0 (fun lr1 hR1 => ?_)
        refine step_dead_ret2 (d := 2) (b := 98) (i := 6) hR1 (fun lr2 hR2 => ?_)
        refine step_dead_ret2 (d := 2) (b := 98) (i := 7) hR2 (fun lr3 hR3 => ?_)
        refine step_dead_ret2 (d := 2) (b := 98) (i := 8) hR3 (fun lr4 hR4 => ?_)
        refine step_dead_ret2 (d := 2) (b := 98) (i := 9) hR4 (fun lr5 hR5 => ?_)
        refine step_goto (d := 2) (b := 98) (i := 10) ?_
        refine body2_bb102_some hCM hR5 ?_
        unfold Spec.expectedImageKind
        rw [ite_eq_right hNotPng, ite_eq_right hNotJpg, ite_eq_right hNotGif, ite_eq_right hNotWebp,
            ite_eq_left ⟨hGe, hB0, hB1⟩]

private theorem body2_bb65 {cm : CallerMemory} {ptr : PtrVal} {len : UInt64}
    {l : List LocalSlot}
    (hCM : validCallerMemory cm = true) (hv : SliceU8Valid cm ptr len)
    (hInv : Body2Inv l ptr len (secLive2 69))
    (hNotPng : ¬ isPng (Spec.byteAt cm ptr) len.toNat)
    (hNotJpg : ¬ isJpg (Spec.byteAt cm ptr) len.toNat)
    (hNotGif : ¬ isGif (Spec.byteAt cm ptr) len.toNat) :
    RunsV2 p2 (body2Post cm ptr len) (st 2 65 0 l cm (entryMemoryWithCaller cm)) := by
  refine step_assign_unit_b2 (d := 2) (b := 65) (i := 0) hInv (fun l1 hInv1 => ?_)
  refine step_dead_b2 (d := 2) (b := 65) (i := 1) hInv1 (fun l2 hInv2 _ => ?_)
  refine step_dead_b2 (d := 2) (b := 65) (i := 2) hInv2 (fun l3 hInv3 _ => ?_)
  refine step_dead_b2 (d := 2) (b := 65) (i := 3) hInv3 (fun l4 hInv4 _ => ?_)
  refine step_dead_b2 (d := 2) (b := 65) (i := 4) hInv4 (fun l5 hInv5 _ => ?_)
  refine step_dead_b2 (d := 2) (b := 65) (i := 5) hInv5 (fun l6 hInv6 _ => ?_)
  refine step_dead_b2 (d := 2) (b := 65) (i := 6) hInv6 (fun l7 hInv7 _ => ?_)
  refine step_dead_b2 (d := 2) (b := 65) (i := 7) hInv7 (fun l8 hInv8 _ => ?_)
  refine step_dead_b2 (d := 2) (b := 65) (i := 8) hInv8 (fun l9 hInv9 _ => ?_)
  have hInv9' : Body2Inv l9 ptr len baseLive2 := body2Inv_mono hInv9 (fun _ hk => Or.inl hk)
  refine step_dead_b2 (d := 2) (b := 65) (i := 9) hInv9' (fun l10 hInv10 _ => ?_)
  refine step_len_ge_b2 (d := 2) (b := 65) (i := 10) (gLid := 109) (condLid := 110) (tmpLid := 111)
    (k := 12) (tFail := 67) (tPass := 66) hv hInv10
    (fun lf hInvF hLt => ?_) (fun lp hInvP hGe => ?_)
  · refine step_dead_b2 (d := 2) (b := 67) (i := 0) hInvF (fun l11 hInv11 _ => ?_)
    refine step_goto (d := 2) (b := 67) (i := 1) ?_
    exact body2_bb92 hCM hv hInv11 hNotPng hNotJpg hNotGif (fun h => by omega)
  · refine step_dead_b2 (d := 2) (b := 66) (i := 0) hInvP (fun l11 hInv11 _ => ?_)
    refine step_byte_eq_b2 (d := 2) (bCheck := 66) (bCmp := 68) (i := 1)
      (eqLid := 112) (bLid := 113) (idxLid := 114) (metaLid := 115) (bndLid := 116)
      (idxVal := 0) (byteVal := 82) (tFalse := 91) (tTrue := 69)
      hv hInv11 (by omega)
      (fun lf hF hNe => ?_) (fun lt hT hB0 => ?_)
    · refine step_dead_b2 (d := 2) (b := 91) (i := 0) hF (fun lx hX _ => ?_)
      refine step_dead_b2 (d := 2) (b := 91) (i := 1) hX (fun ly hY _ => ?_)
      refine step_goto (d := 2) (b := 91) (i := 2) ?_
      exact body2_bb92 hCM hv hY hNotPng hNotJpg hNotGif (fun h => hNe h.2.1)
    · refine step_dead_b2 (d := 2) (b := 69) (i := 0) hT (fun lx hX _ => ?_)
      refine step_dead_b2 (d := 2) (b := 69) (i := 1) hX (fun ly hY _ => ?_)
      refine step_byte_eq_b2 (d := 2) (bCheck := 69) (bCmp := 70) (i := 2)
        (eqLid := 117) (bLid := 118) (idxLid := 119) (metaLid := 120) (bndLid := 121)
        (idxVal := 1) (byteVal := 73) (tFalse := 90) (tTrue := 71)
        hv hY (by omega)
        (fun lf hF hNe => ?_) (fun lt hT hB1 => ?_)
      · refine step_dead_b2 (d := 2) (b := 90) (i := 0) hF (fun lx hX _ => ?_)
        refine step_dead_b2 (d := 2) (b := 90) (i := 1) hX (fun ly hY _ => ?_)
        refine step_goto (d := 2) (b := 90) (i := 2) ?_
        exact body2_bb92 hCM hv hY hNotPng hNotJpg hNotGif (fun h => hNe h.2.2.1)
      · refine step_dead_b2 (d := 2) (b := 71) (i := 0) hT (fun lx hX _ => ?_)
        refine step_dead_b2 (d := 2) (b := 71) (i := 1) hX (fun ly hY _ => ?_)
        refine step_byte_eq_b2 (d := 2) (bCheck := 71) (bCmp := 72) (i := 2)
          (eqLid := 122) (bLid := 123) (idxLid := 124) (metaLid := 125) (bndLid := 126)
          (idxVal := 2) (byteVal := 70) (tFalse := 89) (tTrue := 73)
          hv hY (by omega)
          (fun lf hF hNe => ?_) (fun lt hT hB2 => ?_)
        · refine step_dead_b2 (d := 2) (b := 89) (i := 0) hF (fun lx hX _ => ?_)
          refine step_dead_b2 (d := 2) (b := 89) (i := 1) hX (fun ly hY _ => ?_)
          refine step_goto (d := 2) (b := 89) (i := 2) ?_
          exact body2_bb92 hCM hv hY hNotPng hNotJpg hNotGif (fun h => hNe h.2.2.2.1)
        · refine step_dead_b2 (d := 2) (b := 73) (i := 0) hT (fun lx hX _ => ?_)
          refine step_dead_b2 (d := 2) (b := 73) (i := 1) hX (fun ly hY _ => ?_)
          refine step_byte_eq_b2 (d := 2) (bCheck := 73) (bCmp := 74) (i := 2)
            (eqLid := 127) (bLid := 128) (idxLid := 129) (metaLid := 130) (bndLid := 131)
            (idxVal := 3) (byteVal := 70) (tFalse := 88) (tTrue := 75)
            hv hY (by omega)
            (fun lf hF hNe => ?_) (fun lt hT hB3 => ?_)
          · refine step_dead_b2 (d := 2) (b := 88) (i := 0) hF (fun lx hX _ => ?_)
            refine step_dead_b2 (d := 2) (b := 88) (i := 1) hX (fun ly hY _ => ?_)
            refine step_goto (d := 2) (b := 88) (i := 2) ?_
            exact body2_bb92 hCM hv hY hNotPng hNotJpg hNotGif (fun h => hNe h.2.2.2.2.1)
          · refine step_dead_b2 (d := 2) (b := 75) (i := 0) hT (fun lx hX _ => ?_)
            refine step_dead_b2 (d := 2) (b := 75) (i := 1) hX (fun ly hY _ => ?_)
            refine step_byte_eq_b2 (d := 2) (bCheck := 75) (bCmp := 76) (i := 2)
              (eqLid := 132) (bLid := 133) (idxLid := 134) (metaLid := 135) (bndLid := 136)
              (idxVal := 8) (byteVal := 87) (tFalse := 87) (tTrue := 77)
              hv hY (by omega)
              (fun lf hF hNe => ?_) (fun lt hT hB8 => ?_)
            · refine step_dead_b2 (d := 2) (b := 87) (i := 0) hF (fun lx hX _ => ?_)
              refine step_dead_b2 (d := 2) (b := 87) (i := 1) hX (fun ly hY _ => ?_)
              refine step_goto (d := 2) (b := 87) (i := 2) ?_
              exact body2_bb92 hCM hv hY hNotPng hNotJpg hNotGif (fun h => hNe h.2.2.2.2.2.1)
            · refine step_dead_b2 (d := 2) (b := 77) (i := 0) hT (fun lx hX _ => ?_)
              refine step_dead_b2 (d := 2) (b := 77) (i := 1) hX (fun ly hY _ => ?_)
              refine step_byte_eq_b2 (d := 2) (bCheck := 77) (bCmp := 78) (i := 2)
                (eqLid := 137) (bLid := 138) (idxLid := 139) (metaLid := 140) (bndLid := 141)
                (idxVal := 9) (byteVal := 69) (tFalse := 86) (tTrue := 79)
                hv hY (by omega)
                (fun lf hF hNe => ?_) (fun lt hT hB9 => ?_)
              · refine step_dead_b2 (d := 2) (b := 86) (i := 0) hF (fun lx hX _ => ?_)
                refine step_dead_b2 (d := 2) (b := 86) (i := 1) hX (fun ly hY _ => ?_)
                refine step_goto (d := 2) (b := 86) (i := 2) ?_
                exact body2_bb92 hCM hv hY hNotPng hNotJpg hNotGif (fun h => hNe h.2.2.2.2.2.2.1)
              · refine step_dead_b2 (d := 2) (b := 79) (i := 0) hT (fun lx hX _ => ?_)
                refine step_dead_b2 (d := 2) (b := 79) (i := 1) hX (fun ly hY _ => ?_)
                refine step_byte_eq_b2 (d := 2) (bCheck := 79) (bCmp := 80) (i := 2)
                  (eqLid := 142) (bLid := 143) (idxLid := 144) (metaLid := 145) (bndLid := 146)
                  (idxVal := 10) (byteVal := 66) (tFalse := 85) (tTrue := 81)
                  hv hY (by omega)
                  (fun lf hF hNe => ?_) (fun lt hT hB10 => ?_)
                · refine step_dead_b2 (d := 2) (b := 85) (i := 0) hF (fun lx hX _ => ?_)
                  refine step_dead_b2 (d := 2) (b := 85) (i := 1) hX (fun ly hY _ => ?_)
                  refine step_goto (d := 2) (b := 85) (i := 2) ?_
                  exact body2_bb92 hCM hv hY hNotPng hNotJpg hNotGif (fun h => hNe h.2.2.2.2.2.2.2.1)
                · refine step_dead_b2 (d := 2) (b := 81) (i := 0) hT (fun lx hX _ => ?_)
                  refine step_dead_b2 (d := 2) (b := 81) (i := 1) hX (fun ly hY _ => ?_)
                  refine step_byte_eq_b2 (d := 2) (bCheck := 81) (bCmp := 82) (i := 2)
                    (eqLid := 147) (bLid := 148) (idxLid := 149) (metaLid := 150) (bndLid := 151)
                    (idxVal := 11) (byteVal := 80) (tFalse := 84) (tTrue := 83)
                    hv hY (by omega)
                    (fun lf hF hNe => ?_) (fun lt hT hB11 => ?_)
                  · refine step_dead_b2 (d := 2) (b := 84) (i := 0) hF (fun lx hX _ => ?_)
                    refine step_dead_b2 (d := 2) (b := 84) (i := 1) hX (fun ly hY _ => ?_)
                    refine step_goto (d := 2) (b := 84) (i := 2) ?_
                    exact body2_bb92 hCM hv hY hNotPng hNotJpg hNotGif (fun h => hNe h.2.2.2.2.2.2.2.2)
                  · refine step_dead_b2 (d := 2) (b := 83) (i := 0) hT (fun lx hX _ => ?_)
                    refine step_dead_b2 (d := 2) (b := 83) (i := 1) hX (fun ly hY _ => ?_)
                    refine step_assign_some_image_kind_b2 (d := 2) (b := 83) (i := 2)
                      (enumLid := 153) (vi := 3) hY (fun lr0 hR0 => ?_)
                    refine step_dead_ret2 (d := 2) (b := 83) (i := 5) hR0 (fun lr1 hR1 => ?_)
                    refine step_dead_ret2 (d := 2) (b := 83) (i := 6) hR1 (fun lr2 hR2 => ?_)
                    refine step_dead_ret2 (d := 2) (b := 83) (i := 7) hR2 (fun lr3 hR3 => ?_)
                    refine step_dead_ret2 (d := 2) (b := 83) (i := 8) hR3 (fun lr4 hR4 => ?_)
                    refine step_dead_ret2 (d := 2) (b := 83) (i := 9) hR4 (fun lr5 hR5 => ?_)
                    refine step_dead_ret2 (d := 2) (b := 83) (i := 10) hR5 (fun lr6 hR6 => ?_)
                    refine step_dead_ret2 (d := 2) (b := 83) (i := 11) hR6 (fun lr7 hR7 => ?_)
                    refine step_dead_ret2 (d := 2) (b := 83) (i := 12) hR7 (fun lr8 hR8 => ?_)
                    refine step_dead_ret2 (d := 2) (b := 83) (i := 13) hR8 (fun lr9 hR9 => ?_)
                    refine step_dead_ret2 (d := 2) (b := 83) (i := 14) hR9 (fun lr10 hR10 => ?_)
                    refine step_dead_ret2 (d := 2) (b := 83) (i := 15) hR10 (fun lr11 hR11 => ?_)
                    refine step_goto (d := 2) (b := 83) (i := 16) ?_
                    refine body2_bb102_some hCM hR11 ?_
                    unfold Spec.expectedImageKind
                    rw [ite_eq_right hNotPng, ite_eq_right hNotJpg, ite_eq_right hNotGif,
                        ite_eq_left ⟨hGe, hB0, hB1, hB2, hB3, hB8, hB9, hB10, hB11⟩]

private theorem body2_bb56 {cm : CallerMemory} {ptr : PtrVal} {len : UInt64}
    {l : List LocalSlot}
    (hCM : validCallerMemory cm = true) (hv : SliceU8Valid cm ptr len)
    (hInv : Body2Inv l ptr len (secLive2 69))
    (hNotPng : ¬ isPng (Spec.byteAt cm ptr) len.toNat)
    (hNotJpg : ¬ isJpg (Spec.byteAt cm ptr) len.toNat)
    (hGe : 6 ≤ len.toNat)
    (hB0 : Spec.byteAt cm ptr 0 = 71) (hB1 : Spec.byteAt cm ptr 1 = 73)
    (hB2 : Spec.byteAt cm ptr 2 = 70) (hB3 : Spec.byteAt cm ptr 3 = 56)
    (hB4 : Spec.byteAt cm ptr 4 = 55 ∨ Spec.byteAt cm ptr 4 = 57) :
    RunsV2 p2 (body2Post cm ptr len) (st 2 56 0 l cm (entryMemoryWithCaller cm)) := by
  refine step_byte_eq_b2 (d := 2) (bCheck := 56) (bCmp := 57) (i := 0)
    (eqLid := 102) (bLid := 103) (idxLid := 104) (metaLid := 105) (bndLid := 106)
    (idxVal := 5) (byteVal := 97) (tFalse := 59) (tTrue := 58)
    hv hInv (by omega)
    (fun lf hF hNe => ?_) (fun lt hT hB5 => ?_)
  · refine step_dead_b2 (d := 2) (b := 59) (i := 0) hF (fun lx hX _ => ?_)
    refine step_dead_b2 (d := 2) (b := 59) (i := 1) hX (fun ly hY _ => ?_)
    refine step_goto (d := 2) (b := 59) (i := 2) ?_
    exact body2_bb65 hCM hv hY hNotPng hNotJpg (fun h => hNe h.2.2.2.2.2.2)
  · refine step_dead_b2 (d := 2) (b := 58) (i := 0) hT (fun lx hX _ => ?_)
    refine step_dead_b2 (d := 2) (b := 58) (i := 1) hX (fun ly hY _ => ?_)
    refine step_assign_some_image_kind_b2 (d := 2) (b := 58) (i := 2)
      (enumLid := 108) (vi := 2) hY (fun lr0 hR0 => ?_)
    refine step_dead_ret2 (d := 2) (b := 58) (i := 5) hR0 (fun lr1 hR1 => ?_)
    refine step_dead_ret2 (d := 2) (b := 58) (i := 6) hR1 (fun lr2 hR2 => ?_)
    refine step_dead_ret2 (d := 2) (b := 58) (i := 7) hR2 (fun lr3 hR3 => ?_)
    refine step_dead_ret2 (d := 2) (b := 58) (i := 8) hR3 (fun lr4 hR4 => ?_)
    refine step_dead_ret2 (d := 2) (b := 58) (i := 9) hR4 (fun lr5 hR5 => ?_)
    refine step_dead_ret2 (d := 2) (b := 58) (i := 10) hR5 (fun lr6 hR6 => ?_)
    refine step_dead_ret2 (d := 2) (b := 58) (i := 11) hR6 (fun lr7 hR7 => ?_)
    refine step_dead_ret2 (d := 2) (b := 58) (i := 12) hR7 (fun lr8 hR8 => ?_)
    refine step_dead_ret2 (d := 2) (b := 58) (i := 13) hR8 (fun lr9 hR9 => ?_)
    refine step_dead_ret2 (d := 2) (b := 58) (i := 14) hR9 (fun lr10 hR10 => ?_)
    refine step_goto (d := 2) (b := 58) (i := 15) ?_
    refine body2_bb102_some hCM hR10 ?_
    unfold Spec.expectedImageKind
    rw [ite_eq_right hNotPng, ite_eq_right hNotJpg, ite_eq_left ⟨hGe, hB0, hB1, hB2, hB3, hB4, hB5⟩]

private theorem body2_bb40 {cm : CallerMemory} {ptr : PtrVal} {len : UInt64}
    {l : List LocalSlot}
    (hCM : validCallerMemory cm = true) (hv : SliceU8Valid cm ptr len)
    (hInv : Body2Inv l ptr len (secLive2 49))
    (hNotPng : ¬ isPng (Spec.byteAt cm ptr) len.toNat)
    (hNotJpg : ¬ isJpg (Spec.byteAt cm ptr) len.toNat) :
    RunsV2 p2 (body2Post cm ptr len) (st 2 40 0 l cm (entryMemoryWithCaller cm)) := by
  refine step_assign_unit_b2 (d := 2) (b := 40) (i := 0) hInv (fun l1 hInv1 => ?_)
  refine step_dead_b2 (d := 2) (b := 40) (i := 1) hInv1 (fun l2 hInv2 _ => ?_)
  refine step_dead_b2 (d := 2) (b := 40) (i := 2) hInv2 (fun l3 hInv3 _ => ?_)
  refine step_dead_b2 (d := 2) (b := 40) (i := 3) hInv3 (fun l4 hInv4 _ => ?_)
  refine step_dead_b2 (d := 2) (b := 40) (i := 4) hInv4 (fun l5 hInv5 _ => ?_)
  have hInv5' : Body2Inv l5 ptr len baseLive2 := body2Inv_mono hInv5 (fun _ hk => Or.inl hk)
  refine step_dead_b2 (d := 2) (b := 40) (i := 5) hInv5' (fun l6 hInv6 _ => ?_)
  refine step_len_ge_b2 (d := 2) (b := 40) (i := 6) (gLid := 69) (condLid := 70) (tmpLid := 71)
    (k := 6) (tFail := 42) (tPass := 41) hv hInv6
    (fun lf hInvF hLt => ?_) (fun lp hInvP hGe => ?_)
  · refine step_dead_b2 (d := 2) (b := 42) (i := 0) hInvF (fun lx hX _ => ?_)
    refine step_goto (d := 2) (b := 42) (i := 1) ?_
    exact body2_bb65 hCM hv hX hNotPng hNotJpg (fun h => by omega)
  · refine step_dead_b2 (d := 2) (b := 41) (i := 0) hInvP (fun lx hX _ => ?_)
    refine step_byte_eq_b2 (d := 2) (bCheck := 41) (bCmp := 43) (i := 1)
      (eqLid := 72) (bLid := 73) (idxLid := 74) (metaLid := 75) (bndLid := 76)
      (idxVal := 0) (byteVal := 71) (tFalse := 64) (tTrue := 44)
      hv hX (by omega)
      (fun lf hF hNe => ?_) (fun lt hT hB0 => ?_)
    · refine step_dead_b2 (d := 2) (b := 64) (i := 0) hF (fun lx hX _ => ?_)
      refine step_dead_b2 (d := 2) (b := 64) (i := 1) hX (fun ly hY _ => ?_)
      refine step_goto (d := 2) (b := 64) (i := 2) ?_
      exact body2_bb65 hCM hv hY hNotPng hNotJpg (fun h => hNe h.2.1)
    · refine step_dead_b2 (d := 2) (b := 44) (i := 0) hT (fun lx hX _ => ?_)
      refine step_dead_b2 (d := 2) (b := 44) (i := 1) hX (fun ly hY _ => ?_)
      refine step_byte_eq_b2 (d := 2) (bCheck := 44) (bCmp := 45) (i := 2)
        (eqLid := 77) (bLid := 78) (idxLid := 79) (metaLid := 80) (bndLid := 81)
        (idxVal := 1) (byteVal := 73) (tFalse := 63) (tTrue := 46)
        hv hY (by omega)
        (fun lf hF hNe => ?_) (fun lt hT hB1 => ?_)
      · refine step_dead_b2 (d := 2) (b := 63) (i := 0) hF (fun lx hX _ => ?_)
        refine step_dead_b2 (d := 2) (b := 63) (i := 1) hX (fun ly hY _ => ?_)
        refine step_goto (d := 2) (b := 63) (i := 2) ?_
        exact body2_bb65 hCM hv hY hNotPng hNotJpg (fun h => hNe h.2.2.1)
      · refine step_dead_b2 (d := 2) (b := 46) (i := 0) hT (fun lx hX _ => ?_)
        refine step_dead_b2 (d := 2) (b := 46) (i := 1) hX (fun ly hY _ => ?_)
        refine step_byte_eq_b2 (d := 2) (bCheck := 46) (bCmp := 47) (i := 2)
          (eqLid := 82) (bLid := 83) (idxLid := 84) (metaLid := 85) (bndLid := 86)
          (idxVal := 2) (byteVal := 70) (tFalse := 62) (tTrue := 48)
          hv hY (by omega)
          (fun lf hF hNe => ?_) (fun lt hT hB2 => ?_)
        · refine step_dead_b2 (d := 2) (b := 62) (i := 0) hF (fun lx hX _ => ?_)
          refine step_dead_b2 (d := 2) (b := 62) (i := 1) hX (fun ly hY _ => ?_)
          refine step_goto (d := 2) (b := 62) (i := 2) ?_
          exact body2_bb65 hCM hv hY hNotPng hNotJpg (fun h => hNe h.2.2.2.1)
        · refine step_dead_b2 (d := 2) (b := 48) (i := 0) hT (fun lx hX _ => ?_)
          refine step_dead_b2 (d := 2) (b := 48) (i := 1) hX (fun ly hY _ => ?_)
          refine step_byte_eq_b2 (d := 2) (bCheck := 48) (bCmp := 49) (i := 2)
            (eqLid := 87) (bLid := 88) (idxLid := 89) (metaLid := 90) (bndLid := 91)
            (idxVal := 3) (byteVal := 56) (tFalse := 61) (tTrue := 50)
            hv hY (by omega)
            (fun lf hF hNe => ?_) (fun lt hT hB3 => ?_)
          · refine step_dead_b2 (d := 2) (b := 61) (i := 0) hF (fun lx hX _ => ?_)
            refine step_dead_b2 (d := 2) (b := 61) (i := 1) hX (fun ly hY _ => ?_)
            refine step_goto (d := 2) (b := 61) (i := 2) ?_
            exact body2_bb65 hCM hv hY hNotPng hNotJpg (fun h => hNe h.2.2.2.2.1)
          · refine step_dead_b2 (d := 2) (b := 50) (i := 0) hT (fun lx hX _ => ?_)
            refine step_dead_b2 (d := 2) (b := 50) (i := 1) hX (fun ly hY _ => ?_)
            refine step_byte_eq_b2 (d := 2) (bCheck := 50) (bCmp := 51) (i := 2)
              (eqLid := 92) (bLid := 93) (idxLid := 94) (metaLid := 95) (bndLid := 96)
              (idxVal := 4) (byteVal := 55) (tFalse := 53) (tTrue := 52)
              hv hY (by omega)
              (fun lf hF hNe55 => ?_) (fun lt hT hEq55 => ?_)
            · refine step_dead_b2 (d := 2) (b := 53) (i := 0) hF (fun lx hX _ => ?_)
              refine step_dead_b2 (d := 2) (b := 53) (i := 1) hX (fun ly hY _ => ?_)
              refine step_byte_eq_b2 (d := 2) (bCheck := 53) (bCmp := 54) (i := 2)
                (eqLid := 97) (bLid := 98) (idxLid := 99) (metaLid := 100) (bndLid := 101)
                (idxVal := 4) (byteVal := 57) (tFalse := 60) (tTrue := 55)
                hv hY (by omega)
                (fun lf2 hF2 hNe57 => ?_) (fun lt2 hT2 hEq57 => ?_)
              · refine step_dead_b2 (d := 2) (b := 60) (i := 0) hF2 (fun lx hX _ => ?_)
                refine step_dead_b2 (d := 2) (b := 60) (i := 1) hX (fun ly hY _ => ?_)
                refine step_goto (d := 2) (b := 60) (i := 2) ?_
                exact body2_bb65 hCM hv hY hNotPng hNotJpg (fun h => by
                  cases h.2.2.2.2.2.1 with
                  | inl h55 => exact hNe55 h55
                  | inr h57 => exact hNe57 h57)
              · refine step_dead_b2 (d := 2) (b := 55) (i := 0) hT2 (fun lx hX _ => ?_)
                refine step_dead_b2 (d := 2) (b := 55) (i := 1) hX (fun ly hY _ => ?_)
                refine step_goto (d := 2) (b := 55) (i := 2) ?_
                exact body2_bb56 hCM hv hY hNotPng hNotJpg hGe hB0 hB1 hB2 hB3 (Or.inr hEq57)
            · refine step_dead_b2 (d := 2) (b := 52) (i := 0) hT (fun lx hX _ => ?_)
              refine step_dead_b2 (d := 2) (b := 52) (i := 1) hX (fun ly hY _ => ?_)
              refine step_goto (d := 2) (b := 52) (i := 2) ?_
              exact body2_bb56 hCM hv hY hNotPng hNotJpg hGe hB0 hB1 hB2 hB3 (Or.inl hEq55)

private theorem body2_bb28 {cm : CallerMemory} {ptr : PtrVal} {len : UInt64}
    {l : List LocalSlot}
    (hCM : validCallerMemory cm = true) (hv : SliceU8Valid cm ptr len)
    (hInv : Body2Inv l ptr len (secLive2 4))
    (hNotPng : ¬ isPng (Spec.byteAt cm ptr) len.toNat) :
    RunsV2 p2 (body2Post cm ptr len) (st 2 28 0 l cm (entryMemoryWithCaller cm)) := by
  refine step_assign_unit_b2 (d := 2) (b := 28) (i := 0) hInv (fun l1 hInv1 => ?_)
  refine step_dead_b2 (d := 2) (b := 28) (i := 1) hInv1 (fun l2 hInv2 _ => ?_)
  refine step_dead_b2 (d := 2) (b := 28) (i := 2) hInv2 (fun l3 hInv3 _ => ?_)
  refine step_dead_b2 (d := 2) (b := 28) (i := 3) hInv3 (fun l4 hInv4 _ => ?_)
  refine step_dead_b2 (d := 2) (b := 28) (i := 4) hInv4 (fun l5 hInv5 _ => ?_)
  refine step_dead_b2 (d := 2) (b := 28) (i := 5) hInv5 (fun l6 hInv6 _ => ?_)
  refine step_dead_b2 (d := 2) (b := 28) (i := 6) hInv6 (fun l7 hInv7 _ => ?_)
  refine step_dead_b2 (d := 2) (b := 28) (i := 7) hInv7 (fun l8 hInv8 _ => ?_)
  refine step_dead_b2 (d := 2) (b := 28) (i := 8) hInv8 (fun l9 hInv9 _ => ?_)
  refine step_dead_b2 (d := 2) (b := 28) (i := 9) hInv9 (fun l10 hInv10 _ => ?_)
  have hInv10' : Body2Inv l10 ptr len baseLive2 := body2Inv_mono hInv10 (fun _ hk => Or.inl hk)
  refine step_dead_b2 (d := 2) (b := 28) (i := 10) hInv10' (fun l11 hInv11 _ => ?_)
  refine step_len_ge_b2 (d := 2) (b := 28) (i := 11) (gLid := 49) (condLid := 50) (tmpLid := 51)
    (k := 3) (tFail := 30) (tPass := 29) hv hInv11
    (fun lf hInvF hLt => ?_) (fun lp hInvP hGe => ?_)
  · refine step_dead_b2 (d := 2) (b := 30) (i := 0) hInvF (fun lx hX _ => ?_)
    refine step_goto (d := 2) (b := 30) (i := 1) ?_
    exact body2_bb40 hCM hv hX hNotPng (fun h => by omega)
  · refine step_dead_b2 (d := 2) (b := 29) (i := 0) hInvP (fun lx hX _ => ?_)
    refine step_byte_eq_b2 (d := 2) (bCheck := 29) (bCmp := 31) (i := 1)
      (eqLid := 52) (bLid := 53) (idxLid := 54) (metaLid := 55) (bndLid := 56)
      (idxVal := 0) (byteVal := 255) (tFalse := 39) (tTrue := 32)
      hv hX (by omega)
      (fun lf hF hNe => ?_) (fun lt hT hB0 => ?_)
    · refine step_dead_b2 (d := 2) (b := 39) (i := 0) hF (fun lx hX _ => ?_)
      refine step_dead_b2 (d := 2) (b := 39) (i := 1) hX (fun ly hY _ => ?_)
      refine step_goto (d := 2) (b := 39) (i := 2) ?_
      exact body2_bb40 hCM hv hY hNotPng (fun h => hNe h.2.1)
    · refine step_dead_b2 (d := 2) (b := 32) (i := 0) hT (fun lx hX _ => ?_)
      refine step_dead_b2 (d := 2) (b := 32) (i := 1) hX (fun ly hY _ => ?_)
      refine step_byte_eq_b2 (d := 2) (bCheck := 32) (bCmp := 33) (i := 2)
        (eqLid := 57) (bLid := 58) (idxLid := 59) (metaLid := 60) (bndLid := 61)
        (idxVal := 1) (byteVal := 216) (tFalse := 38) (tTrue := 34)
        hv hY (by omega)
        (fun lf hF hNe => ?_) (fun lt hT hB1 => ?_)
      · refine step_dead_b2 (d := 2) (b := 38) (i := 0) hF (fun lx hX _ => ?_)
        refine step_dead_b2 (d := 2) (b := 38) (i := 1) hX (fun ly hY _ => ?_)
        refine step_goto (d := 2) (b := 38) (i := 2) ?_
        exact body2_bb40 hCM hv hY hNotPng (fun h => hNe h.2.2.1)
      · refine step_dead_b2 (d := 2) (b := 34) (i := 0) hT (fun lx hX _ => ?_)
        refine step_dead_b2 (d := 2) (b := 34) (i := 1) hX (fun ly hY _ => ?_)
        refine step_byte_eq_b2 (d := 2) (bCheck := 34) (bCmp := 35) (i := 2)
          (eqLid := 62) (bLid := 63) (idxLid := 64) (metaLid := 65) (bndLid := 66)
          (idxVal := 2) (byteVal := 255) (tFalse := 37) (tTrue := 36)
          hv hY (by omega)
          (fun lf hF hNe => ?_) (fun lt hT hB2 => ?_)
        · refine step_dead_b2 (d := 2) (b := 37) (i := 0) hF (fun lx hX _ => ?_)
          refine step_dead_b2 (d := 2) (b := 37) (i := 1) hX (fun ly hY _ => ?_)
          refine step_goto (d := 2) (b := 37) (i := 2) ?_
          exact body2_bb40 hCM hv hY hNotPng (fun h => hNe h.2.2.2)
        · refine step_dead_b2 (d := 2) (b := 36) (i := 0) hT (fun lx hX _ => ?_)
          refine step_dead_b2 (d := 2) (b := 36) (i := 1) hX (fun ly hY _ => ?_)
          refine step_assign_some_image_kind_b2 (d := 2) (b := 36) (i := 2)
            (enumLid := 68) (vi := 1) hY (fun lr0 hR0 => ?_)
          refine step_dead_ret2 (d := 2) (b := 36) (i := 5) hR0 (fun lr1 hR1 => ?_)
          refine step_dead_ret2 (d := 2) (b := 36) (i := 6) hR1 (fun lr2 hR2 => ?_)
          refine step_dead_ret2 (d := 2) (b := 36) (i := 7) hR2 (fun lr3 hR3 => ?_)
          refine step_dead_ret2 (d := 2) (b := 36) (i := 8) hR3 (fun lr4 hR4 => ?_)
          refine step_dead_ret2 (d := 2) (b := 36) (i := 9) hR4 (fun lr5 hR5 => ?_)
          refine step_dead_ret2 (d := 2) (b := 36) (i := 10) hR5 (fun lr6 hR6 => ?_)
          refine step_goto (d := 2) (b := 36) (i := 11) ?_
          refine body2_bb102_some hCM hR6 ?_
          unfold Spec.expectedImageKind
          rw [ite_eq_right hNotPng, ite_eq_left ⟨hGe, hB0, hB1, hB2⟩]

private theorem body2_bb1 {cm : CallerMemory} {ptr : PtrVal} {len : UInt64}
    {l : List LocalSlot}
    (hCM : validCallerMemory cm = true) (hv : SliceU8Valid cm ptr len)
    (hInv : Body2Inv l ptr len baseLive2) :
    RunsV2 p2 (body2Post cm ptr len) (st 2 1 0 l cm (entryMemoryWithCaller cm)) := by
  refine step_dead_b2 (d := 2) (b := 1) (i := 0) hInv (fun l1 hInv1 _ => ?_)
  refine step_len_ge_b2 (d := 2) (b := 1) (i := 1) (gLid := 4) (condLid := 5) (tmpLid := 6)
    (k := 8) (tFail := 27) (tPass := 2) hv hInv1
    (fun lf hInvF hLt => ?_) (fun lp hInvP hGe => ?_)
  · refine step_dead_b2 (d := 2) (b := 27) (i := 0) hInvF (fun lx hX _ => ?_)
    refine step_goto (d := 2) (b := 27) (i := 1) ?_
    exact body2_bb28 hCM hv hX (fun h => by omega)
  · refine step_dead_b2 (d := 2) (b := 2) (i := 0) hInvP (fun lx hX _ => ?_)
    refine step_byte_eq_b2 (d := 2) (bCheck := 2) (bCmp := 3) (i := 1)
      (eqLid := 7) (bLid := 8) (idxLid := 9) (metaLid := 10) (bndLid := 11)
      (idxVal := 0) (byteVal := 137) (tFalse := 26) (tTrue := 4)
      hv hX (by omega)
      (fun lf hF hNe => ?_) (fun lt hT hB0 => ?_)
    · refine step_dead_b2 (d := 2) (b := 26) (i := 0) hF (fun lx hX _ => ?_)
      refine step_dead_b2 (d := 2) (b := 26) (i := 1) hX (fun ly hY _ => ?_)
      refine step_goto (d := 2) (b := 26) (i := 2) ?_
      exact body2_bb28 hCM hv hY (fun h => hNe h.2.1)
    · refine step_dead_b2 (d := 2) (b := 4) (i := 0) hT (fun lx hX _ => ?_)
      refine step_dead_b2 (d := 2) (b := 4) (i := 1) hX (fun ly hY _ => ?_)
      refine step_byte_eq_b2 (d := 2) (bCheck := 4) (bCmp := 5) (i := 2)
        (eqLid := 12) (bLid := 13) (idxLid := 14) (metaLid := 15) (bndLid := 16)
        (idxVal := 1) (byteVal := 80) (tFalse := 25) (tTrue := 6)
        hv hY (by omega)
        (fun lf hF hNe => ?_) (fun lt hT hB1 => ?_)
      · refine step_dead_b2 (d := 2) (b := 25) (i := 0) hF (fun lx hX _ => ?_)
        refine step_dead_b2 (d := 2) (b := 25) (i := 1) hX (fun ly hY _ => ?_)
        refine step_goto (d := 2) (b := 25) (i := 2) ?_
        exact body2_bb28 hCM hv hY (fun h => hNe h.2.2.1)
      · refine step_dead_b2 (d := 2) (b := 6) (i := 0) hT (fun lx hX _ => ?_)
        refine step_dead_b2 (d := 2) (b := 6) (i := 1) hX (fun ly hY _ => ?_)
        refine step_byte_eq_b2 (d := 2) (bCheck := 6) (bCmp := 7) (i := 2)
          (eqLid := 17) (bLid := 18) (idxLid := 19) (metaLid := 20) (bndLid := 21)
          (idxVal := 2) (byteVal := 78) (tFalse := 24) (tTrue := 8)
          hv hY (by omega)
          (fun lf hF hNe => ?_) (fun lt hT hB2 => ?_)
        · refine step_dead_b2 (d := 2) (b := 24) (i := 0) hF (fun lx hX _ => ?_)
          refine step_dead_b2 (d := 2) (b := 24) (i := 1) hX (fun ly hY _ => ?_)
          refine step_goto (d := 2) (b := 24) (i := 2) ?_
          exact body2_bb28 hCM hv hY (fun h => hNe h.2.2.2.1)
        · refine step_dead_b2 (d := 2) (b := 8) (i := 0) hT (fun lx hX _ => ?_)
          refine step_dead_b2 (d := 2) (b := 8) (i := 1) hX (fun ly hY _ => ?_)
          refine step_byte_eq_b2 (d := 2) (bCheck := 8) (bCmp := 9) (i := 2)
            (eqLid := 22) (bLid := 23) (idxLid := 24) (metaLid := 25) (bndLid := 26)
            (idxVal := 3) (byteVal := 71) (tFalse := 23) (tTrue := 10)
            hv hY (by omega)
            (fun lf hF hNe => ?_) (fun lt hT hB3 => ?_)
          · refine step_dead_b2 (d := 2) (b := 23) (i := 0) hF (fun lx hX _ => ?_)
            refine step_dead_b2 (d := 2) (b := 23) (i := 1) hX (fun ly hY _ => ?_)
            refine step_goto (d := 2) (b := 23) (i := 2) ?_
            exact body2_bb28 hCM hv hY (fun h => hNe h.2.2.2.2.1)
          · refine step_dead_b2 (d := 2) (b := 10) (i := 0) hT (fun lx hX _ => ?_)
            refine step_dead_b2 (d := 2) (b := 10) (i := 1) hX (fun ly hY _ => ?_)
            refine step_byte_eq_b2 (d := 2) (bCheck := 10) (bCmp := 11) (i := 2)
              (eqLid := 27) (bLid := 28) (idxLid := 29) (metaLid := 30) (bndLid := 31)
              (idxVal := 4) (byteVal := 13) (tFalse := 22) (tTrue := 12)
              hv hY (by omega)
              (fun lf hF hNe => ?_) (fun lt hT hB4 => ?_)
            · refine step_dead_b2 (d := 2) (b := 22) (i := 0) hF (fun lx hX _ => ?_)
              refine step_dead_b2 (d := 2) (b := 22) (i := 1) hX (fun ly hY _ => ?_)
              refine step_goto (d := 2) (b := 22) (i := 2) ?_
              exact body2_bb28 hCM hv hY (fun h => hNe h.2.2.2.2.2.1)
            · refine step_dead_b2 (d := 2) (b := 12) (i := 0) hT (fun lx hX _ => ?_)
              refine step_dead_b2 (d := 2) (b := 12) (i := 1) hX (fun ly hY _ => ?_)
              refine step_byte_eq_b2 (d := 2) (bCheck := 12) (bCmp := 13) (i := 2)
                (eqLid := 32) (bLid := 33) (idxLid := 34) (metaLid := 35) (bndLid := 36)
                (idxVal := 5) (byteVal := 10) (tFalse := 21) (tTrue := 14)
                hv hY (by omega)
                (fun lf hF hNe => ?_) (fun lt hT hB5 => ?_)
              · refine step_dead_b2 (d := 2) (b := 21) (i := 0) hF (fun lx hX _ => ?_)
                refine step_dead_b2 (d := 2) (b := 21) (i := 1) hX (fun ly hY _ => ?_)
                refine step_goto (d := 2) (b := 21) (i := 2) ?_
                exact body2_bb28 hCM hv hY (fun h => hNe h.2.2.2.2.2.2.1)
              · refine step_dead_b2 (d := 2) (b := 14) (i := 0) hT (fun lx hX _ => ?_)
                refine step_dead_b2 (d := 2) (b := 14) (i := 1) hX (fun ly hY _ => ?_)
                refine step_byte_eq_b2 (d := 2) (bCheck := 14) (bCmp := 15) (i := 2)
                  (eqLid := 37) (bLid := 38) (idxLid := 39) (metaLid := 40) (bndLid := 41)
                  (idxVal := 6) (byteVal := 26) (tFalse := 20) (tTrue := 16)
                  hv hY (by omega)
                  (fun lf hF hNe => ?_) (fun lt hT hB6 => ?_)
                · refine step_dead_b2 (d := 2) (b := 20) (i := 0) hF (fun lx hX _ => ?_)
                  refine step_dead_b2 (d := 2) (b := 20) (i := 1) hX (fun ly hY _ => ?_)
                  refine step_goto (d := 2) (b := 20) (i := 2) ?_
                  exact body2_bb28 hCM hv hY (fun h => hNe h.2.2.2.2.2.2.2.1)
                · refine step_dead_b2 (d := 2) (b := 16) (i := 0) hT (fun lx hX _ => ?_)
                  refine step_dead_b2 (d := 2) (b := 16) (i := 1) hX (fun ly hY _ => ?_)
                  refine step_byte_eq_b2 (d := 2) (bCheck := 16) (bCmp := 17) (i := 2)
                    (eqLid := 42) (bLid := 43) (idxLid := 44) (metaLid := 45) (bndLid := 46)
                    (idxVal := 7) (byteVal := 10) (tFalse := 19) (tTrue := 18)
                    hv hY (by omega)
                    (fun lf hF hNe => ?_) (fun lt hT hB7 => ?_)
                  · refine step_dead_b2 (d := 2) (b := 19) (i := 0) hF (fun lx hX _ => ?_)
                    refine step_dead_b2 (d := 2) (b := 19) (i := 1) hX (fun ly hY _ => ?_)
                    refine step_goto (d := 2) (b := 19) (i := 2) ?_
                    exact body2_bb28 hCM hv hY (fun h => hNe h.2.2.2.2.2.2.2.2)
                  · refine step_dead_b2 (d := 2) (b := 18) (i := 0) hT (fun lx hX _ => ?_)
                    refine step_dead_b2 (d := 2) (b := 18) (i := 1) hX (fun ly hY _ => ?_)
                    refine step_assign_some_image_kind_b2 (d := 2) (b := 18) (i := 2)
                      (enumLid := 48) (vi := 0) hY (fun lr0 hR0 => ?_)
                    refine step_dead_ret2 (d := 2) (b := 18) (i := 5) hR0 (fun lr1 hR1 => ?_)
                    refine step_dead_ret2 (d := 2) (b := 18) (i := 6) hR1 (fun lr2 hR2 => ?_)
                    refine step_dead_ret2 (d := 2) (b := 18) (i := 7) hR2 (fun lr3 hR3 => ?_)
                    refine step_dead_ret2 (d := 2) (b := 18) (i := 8) hR3 (fun lr4 hR4 => ?_)
                    refine step_dead_ret2 (d := 2) (b := 18) (i := 9) hR4 (fun lr5 hR5 => ?_)
                    refine step_dead_ret2 (d := 2) (b := 18) (i := 10) hR5 (fun lr6 hR6 => ?_)
                    refine step_dead_ret2 (d := 2) (b := 18) (i := 11) hR6 (fun lr7 hR7 => ?_)
                    refine step_dead_ret2 (d := 2) (b := 18) (i := 12) hR7 (fun lr8 hR8 => ?_)
                    refine step_dead_ret2 (d := 2) (b := 18) (i := 13) hR8 (fun lr9 hR9 => ?_)
                    refine step_dead_ret2 (d := 2) (b := 18) (i := 14) hR9 (fun lr10 hR10 => ?_)
                    refine step_dead_ret2 (d := 2) (b := 18) (i := 15) hR10 (fun lr11 hR11 => ?_)
                    refine step_goto (d := 2) (b := 18) (i := 16) ?_
                    refine body2_bb102_some hCM hR11 ?_
                    unfold Spec.expectedImageKind
                    rw [ite_eq_left ⟨hGe, hB0, hB1, hB2, hB3, hB4, hB5, hB6, hB7⟩]

private theorem list_len_append_eq {α : Type} {xs ys : List α} {m n : Nat}
    (hx : xs.length = m) (hy : ys.length = n) : (xs ++ ys).length = m + n := by
  rw [List.length_append, hx, hy]

private theorem body2_locals_len : Captured.body_2.locals.length = 169 := by
  unfold Captured.body_2; dsimp only
  exact list_len_append_eq
    (list_len_append_eq (list_len_append_eq (m := 16) (n := 16) rfl rfl)
      (list_len_append_eq (m := 16) (n := 32) rfl (list_len_append_eq (m := 16) (n := 16) rfl rfl)))
    (list_len_append_eq (list_len_append_eq (m := 16) (n := 32) rfl (list_len_append_eq (m := 16) (n := 16) rfl rfl))
      (list_len_append_eq (m := 16) (n := 25) rfl (list_len_append_eq (m := 16) (n := 9) rfl rfl)))

private theorem body2_blocks_all {f : BasicBlock → Bool}
    (h0 : Captured.body_2_blocks_c0.all f = true := by rfl)
    (h1 : Captured.body_2_blocks_c1.all f = true := by rfl)
    (h2 : Captured.body_2_blocks_c2.all f = true := by rfl)
    (h3 : Captured.body_2_blocks_c3.all f = true := by rfl)
    (h4 : Captured.body_2_blocks_c4.all f = true := by rfl)
    (h5 : Captured.body_2_blocks_c5.all f = true := by rfl)
    (h6 : Captured.body_2_blocks_c6.all f = true := by rfl) :
    Captured.body_2.basicBlocks.all f = true :=
  list_all_append_true
    (list_all_append_true h0 (list_all_append_true h1 h2))
    (list_all_append_true (list_all_append_true h3 h4) (list_all_append_true h5 h6))

private theorem body2_locals_supported :
    Captured.body_2.locals.all isSupportedV2LocalTy = true := by
  unfold Captured.body_2
  dsimp only
  refine list_all_append_true
    (list_all_append_true (list_all_append_true rfl rfl)
      (list_all_append_true rfl (list_all_append_true rfl rfl)))
    (list_all_append_true (list_all_append_true rfl (list_all_append_true rfl rfl))
      (list_all_append_true rfl (list_all_append_true rfl rfl)))

private theorem body2_sto : storageAnnotationsInBounds Captured.body_2 = true := by
  unfold storageAnnotationsInBounds
  rw [body2_locals_len]
  exact body2_blocks_all

private theorem body2_discr : discriminantTypesValidV2 Captured.body_2 = true := by
  unfold discriminantTypesValidV2 discriminantTypesValid
  rw [body2_blocks_all, body2_blocks_all]
  rfl

private theorem body2_cast : castTypesValid Captured.body_2 = true := by
  unfold castTypesValid
  exact body2_blocks_all

private theorem body2_act : assertConditionTypesValid Captured.body_2 = true := by
  unfold assertConditionTypesValid
  exact body2_blocks_all

private theorem body2_fake : bodyFakeAddressOfValidV2 Captured.body_2 = true := by
  unfold bodyFakeAddressOfValidV2
  exact body2_blocks_all

private theorem bodyHasRawPtrLocalLoopV2_false (body : Body) :
    ∀ (idx : Nat) (tys : List MirTy),
      tys.all (fun ty => !tyHasRawPtrV2 ty) = true →
      bodyHasRawPtrLocalLoopV2 body idx tys = false
  | _, [], _ => rfl
  | idx, ty :: rest, h => by
    change ((!tyHasRawPtrV2 ty) && rest.all (fun t => !tyHasRawPtrV2 t)) = true at h
    cases hr : tyHasRawPtrV2 ty with
    | true => rw [hr] at h; cases h
    | false =>
      rw [hr] at h
      unfold bodyHasRawPtrLocalLoopV2
      rw [hr]
      exact bodyHasRawPtrLocalLoopV2_false body (idx + 1) rest h

private theorem body2_noMix : (!bodyMixesRefsAndRawPtrsV2 Captured.body_2) = true := by
  have hNoRawAll : Captured.body_2.locals.all (fun ty => !tyHasRawPtrV2 ty) = true := by
    unfold Captured.body_2; dsimp only
    refine list_all_append_true
      (list_all_append_true (list_all_append_true rfl rfl)
        (list_all_append_true rfl (list_all_append_true rfl rfl)))
      (list_all_append_true (list_all_append_true rfl (list_all_append_true rfl rfl))
        (list_all_append_true rfl (list_all_append_true rfl rfl)))
  have hNoRaw := bodyHasRawPtrLocalLoopV2_false Captured.body_2 0 Captured.body_2.locals hNoRawAll
  unfold bodyMixesRefsAndRawPtrsV2 bodyHasRawPtrLocalV2
  rw [hNoRaw, Bool.and_false]
  rfl

private theorem sniff_image_kind_ok (q : Query)
    (hValid : ValidEntryArgsV2 Captured.body_2 q) :
    WellFormedV2 p2 q ∧ ¬ DivergesV2 p2 q ∧
      match q.args with
      | [.slicePtr ptr len] =>
        ∃ out : Out,
          BehaviorV2 p2 q (.returned out) ∧
          out.callerMem = q.callerMem ∧
          match Spec.expectedImageKind (Spec.byteAt q.callerMem ptr) len.toNat with
          | none => out.ret = .adtVal 0 (.tuple [])
          | some vi => out.ret = .adtVal 1 (.tuple [.enumVal Spec.imageKindEnumTy vi])
      | _ => False := by
  let ⟨ptr, len, hArgs, hCM, hv⟩ := sliceU8Valid_of_entry rfl hValid
  cases q with | mk args cm =>
  dsimp only at hArgs hCM hv; subst hArgs
  have hInit := initStateV2_entry (p := p2) (body := Captured.body_2)
    (args := [.slicePtr ptr len]) (cm := cm)
    (hArgLt := by rw [body2_locals_len]; rfl)
    (hSto := body2_sto) (hDiscr := body2_discr) (hCast := body2_cast)
    (hLocs := body2_locals_supported) (hValid := hValid) (hAct := body2_act)
  have hRuns := step_body2_bb0 (p := p2) (body := Captured.body_2) (livePred := baseLive2)
    hv body2_locals_len rfl baseLive2_props (fun l1 hInv1 => body2_bb1 hCM hv hInv1)
  let ⟨hWf, hNDiv, o, hBeh, hPost⟩ := wf_ndiv_beh_of_runsV2 hInit hRuns
  cases o with
  | returned out => exact ⟨hWf, hNDiv, out, hBeh, hPost⟩
  | unwound => exact False.elim hPost
  | aborted => exact False.elim hPost

/-! ## Whole-unit theorem (`Expected.claim`) -/

private theorem prog_rec_admitted :
    programRecTysAdmittedV2 Captured.program = true := by
  have hB2Wf : Captured.body_2.locals.all (recTyWfV2 none) = true := by
    unfold Captured.body_2; dsimp only
    refine list_all_append_true
      (list_all_append_true (list_all_append_true rfl rfl)
        (list_all_append_true rfl (list_all_append_true rfl rfl)))
      (list_all_append_true (list_all_append_true rfl (list_all_append_true rfl rfl))
        (list_all_append_true rfl (list_all_append_true rfl rfl)))
  have hB2Keys : (recAdtKeysListV2 Captured.body_2.locals).1 = [] := by
    unfold Captured.body_2; dsimp only
    refine recAdtKeysListV2_append_fst
      (recAdtKeysListV2_append_fst (recAdtKeysListV2_append_fst rfl rfl)
        (recAdtKeysListV2_append_fst rfl (recAdtKeysListV2_append_fst rfl rfl)))
      (recAdtKeysListV2_append_fst (recAdtKeysListV2_append_fst rfl (recAdtKeysListV2_append_fst rfl rfl))
        (recAdtKeysListV2_append_fst rfl (recAdtKeysListV2_append_fst rfl rfl)))
  refine programRecTysAdmittedV2_of ?_ ?_
  · unfold bodiesLocalTysV2 Captured.program; dsimp only
    exact list_all_append_true rfl (list_all_append_true rfl (list_all_append_true hB2Wf rfl))
  · unfold bodiesLocalTysV2 Captured.program; dsimp only
    exact recAdtKeysListV2_append_fst rfl (recAdtKeysListV2_append_fst rfl (recAdtKeysListV2_append_fst hB2Keys rfl))

theorem verify : Expected.claim := by
  refine ⟨rfl, rfl, rfl, rfl, rfl, rfl, ?_, ?_⟩
  · intro defId body hGet
    match defId with
    | 0 =>
      cases hGet
      exact ⟨rfl, bodyStaticAdmittedV2_of prog_rec_admitted,
        fun q hV _ => (ct_diff_32_ok q hV).1⟩
    | 1 =>
      cases hGet
      exact ⟨rfl, bodyStaticAdmittedV2_of prog_rec_admitted,
        fun q hV _ => (is_safe_tab_id_bytes_ok q hV).1⟩
    | 2 =>
      cases hGet
      exact ⟨rfl,
        bodyStaticAdmittedV2_of prog_rec_admitted
          (hArgLt := by rw [body2_locals_len]; rfl)
          (hSto := body2_sto) (hDiscr := body2_discr) (hCast := body2_cast)
          (hAct := body2_act) (hMix := body2_noMix) (hFake := body2_fake)
          (hLocs := body2_locals_supported),
        fun q hV _ => (sniff_image_kind_ok q hV).1⟩
    | n + 3 => cases hGet
  · refine ⟨rfl, ?_, ?_, ?_⟩
    · exact ⟨rfl, fun q hValid => (ct_diff_32_ok q hValid).2⟩
    · exact ⟨rfl, fun q hValid => (is_safe_tab_id_bytes_ok q hValid).2⟩
    · exact ⟨rfl, fun q hValid => (sniff_image_kind_ok q hValid).2⟩

end Proof
