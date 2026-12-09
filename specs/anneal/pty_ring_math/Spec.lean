prelude
import Trusted.MirSemantics

namespace Spec

open Trusted.MirAst Trusted.MirSemantics

def clampColsIdentity : String := "rust-path-v1::clamp_cols"
def clampRowsIdentity : String := "rust-path-v1::clamp_rows"
def planAppendIdentity : String := "rust-path-v1::plan_append"
def planReplayIdentity : String := "rust-path-v1::plan_replay"
def nextReplayChunkIdentity : String := "rust-path-v1::next_replay_chunk"

def u64Max : Nat := 18446744073709551615

def natMin (a b : Nat) : Nat := if a ≤ b then a else b

def clampSpec (lo hi x : Nat) : Nat :=
  if x < lo then lo else if x > hi then hi else x

/-- `clamp_cols(cols)` terminates without overflow and clamps `cols` into `[10, 512]`. -/
def clampColsSpec (p : Program) : Prop :=
  match Trusted.MirSemantics.getElem? p.bodies 0 with
  | none => False
  | some body =>
    body.identity = clampColsIdentity ∧
    ∀ q : Query,
      ValidEntryArgsV2 body q →
      ¬ DivergesV2 (entryProgForBody p 0) q ∧
      match q.args with
      | [.scalar cols] =>
        let r := clampSpec 10 512 cols.bits.toNat
        10 ≤ r ∧ r ≤ 512 ∧
        ∃ out : Out,
          BehaviorV2 (entryProgForBody p 0) q (.returned out) ∧
          out.ret = .scalar ⟨.i16, false, BitVec.ofNat 128 r⟩ ∧
          out.callerMem = q.callerMem
      | _ => False

/-- `clamp_rows(rows)` terminates without overflow and clamps `rows` into `[4, 256]`. -/
def clampRowsSpec (p : Program) : Prop :=
  match Trusted.MirSemantics.getElem? p.bodies 1 with
  | none => False
  | some body =>
    body.identity = clampRowsIdentity ∧
    ∀ q : Query,
      ValidEntryArgsV2 body q →
      ¬ DivergesV2 (entryProgForBody p 1) q ∧
      match q.args with
      | [.scalar rows] =>
        let r := clampSpec 4 256 rows.bits.toNat
        4 ≤ r ∧ r ≤ 256 ∧
        ∃ out : Out,
          BehaviorV2 (entryProgForBody p 1) q (.returned out) ∧
          out.ret = .scalar ⟨.i16, false, BitVec.ofNat 128 r⟩ ∧
          out.callerMem = q.callerMem
      | _ => False

/-- Behavioral invariants for `plan_append(capacity, buf_len, base_seq, next_seq, chunk_len)`.
Proves overflow-freedom for all 64-bit inputs (catching `buf_len + chunk_len` overflow and
`u64::MAX` sequence-window drift), capacity bounds, drain/slice safety, byte conservation,
and exact `new_next_seq - new_base_seq = new_len` preservation whenever the entry ring-buffer
invariant holds. -/
def planAppendSpec (p : Program) : Prop :=
  match Trusted.MirSemantics.getElem? p.bodies 2 with
  | none => False
  | some body =>
    body.identity = planAppendIdentity ∧
    ∀ q : Query,
      ValidEntryArgsV2 body q →
      ¬ DivergesV2 (entryProgForBody p 2) q ∧
      match q.args with
      | [.scalar capSv, .scalar bufSv, .scalar baseSv, .scalar nextSv, .scalar chunkSv] =>
        let cap := capSv.bits.toNat
        let bufLen := bufSv.bits.toNat
        let baseSeq := baseSv.bits.toNat
        let nextSeq := nextSv.bits.toNat
        let chunkLen := chunkSv.bits.toNat
        ∃ out : Out,
          BehaviorV2 (entryProgForBody p 2) q (.returned out) ∧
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
            newNext = natMin u64Max (nextSeq + chunkLen) ∧
            ((bufLen ≤ cap ∧ baseSeq ≤ nextSeq ∧ nextSeq - baseSeq = bufLen) →
              dropN ≤ bufLen ∧
              newLen = natMin cap (bufLen + chunkLen) ∧
              newBase ≤ newNext ∧
              newNext - newBase = newLen ∧
              (chunkLen - keepFrom) + (if clearExisting then 0 else bufLen - dropN) = newLen)
          | _ => False
      | _ => False

/-- Behavioral invariants for `plan_replay(base_seq, next_seq, buf_len, session_mismatch, after_seq)`.
Proves overflow-freedom, exact truncation decision, in-bounds `start_idx ≤ buf_len`, and exact
offset alignment whenever `next_seq - base_seq = buf_len`. -/
def planReplaySpec (p : Program) : Prop :=
  match Trusted.MirSemantics.getElem? p.bodies 3 with
  | none => False
  | some body =>
    body.identity = planReplayIdentity ∧
    ∀ q : Query,
      ValidEntryArgsV2 body q →
      ¬ DivergesV2 (entryProgForBody p 3) q ∧
      match q.args with
      | [.scalar baseSv, .scalar nextSv, .scalar bufSv, .bool mismatch, .scalar afterSv] =>
        let baseSeq := baseSv.bits.toNat
        let nextSeq := nextSv.bits.toNat
        let bufLen := bufSv.bits.toNat
        let afterSeq := afterSv.bits.toNat
        ∃ out : Out,
          BehaviorV2 (entryProgForBody p 3) q (.returned out) ∧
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
      | _ => False

/-- Behavioral invariants for `next_replay_chunk(cursor, buf_len, chunk_bytes, chunk_seq)`.
Proves overflow-freedom for all 64-bit inputs (catching `cursor + chunk_bytes` and
`chunk_seq + emitted` overflow), slice-bounds safety (`end ≤ buf_len`), strict forward progress
(`cursor < end` whenever `cursor < buf_len`), exact step size, and saturating sequence advance. -/
def nextReplayChunkSpec (p : Program) : Prop :=
  match Trusted.MirSemantics.getElem? p.bodies 4 with
  | none => False
  | some body =>
    body.identity = nextReplayChunkIdentity ∧
    ∀ q : Query,
      ValidEntryArgsV2 body q →
      ¬ DivergesV2 (entryProgForBody p 4) q ∧
      match q.args with
      | [.scalar curSv, .scalar bufSv, .scalar chunkSv, .scalar seqSv] =>
        let cursor := curSv.bits.toNat
        let bufLen := bufSv.bits.toNat
        let chunkBytes := chunkSv.bits.toNat
        let chunkSeq := seqSv.bits.toNat
        let step := if chunkBytes = 0 then 1 else chunkBytes
        ∃ out : Out,
          BehaviorV2 (entryProgForBody p 4) q (.returned out) ∧
          out.callerMem = q.callerMem ∧
          match out.ret with
          | .tuple [.scalar endSv, .scalar nextSeqSv] =>
            let endIdx := endSv.bits.toNat
            let nextSeq := nextSeqSv.bits.toNat
            endIdx ≤ bufLen ∧
            (cursor < bufLen →
              cursor < endIdx ∧
              endIdx - cursor ≤ step ∧
              endIdx = natMin bufLen (cursor + step) ∧
              nextSeq = natMin u64Max (chunkSeq + (endIdx - cursor))) ∧
            (bufLen ≤ cursor →
              endIdx = bufLen ∧ nextSeq = chunkSeq)
          | _ => False
      | _ => False

/-- Whole-unit property: captured with `-Coverflow-checks=yes`, and all 5 PTY ring-buffer
functions satisfy total correctness without overflow or panics. -/
def property (p : Program) : Prop :=
  p.overflowChecks = true ∧
  clampColsSpec p ∧
  clampRowsSpec p ∧
  planAppendSpec p ∧
  planReplaySpec p ∧
  nextReplayChunkSpec p

def specs : SpecsV2 := ⟨fun _ _ => True, property⟩

end Spec
