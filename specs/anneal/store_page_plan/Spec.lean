prelude
import Trusted.MirSemantics

namespace Spec

open Trusted.MirAst Trusted.MirSemantics

def clampPageLimitIdentity : String := "rust-path-v1::clamp_page_limit"
def planAfterSeqPageIdentity : String := "rust-path-v1::plan_after_seq_page"
def planBeforePageIdentity : String := "rust-path-v1::plan_before_page"
def planLatestPageIdentity : String := "rust-path-v1::plan_latest_page"
def shouldCompactLogIdentity : String := "rust-path-v1::should_compact_log"

def defaultPageLimit : Nat := 20
def maxPageLimit : Nat := 200
def compactDeadRecords : Nat := 16
def compactDeadBytes : Nat := 65536

def natMin (a b : Nat) : Nat := if a ≤ b then a else b

def clampSpec (lo hi x : Nat) : Nat :=
  if x < lo then lo else if x > hi then hi else x

def optUsizeToNat : Option Val → Option Nat
  | none => none
  | some (.scalar sv) => some sv.bits.toNat
  | some _ => none

/-- `clamp_page_limit(limit)` terminates without overflow and clamps `limit` into `[1, 200]`. -/
def clampPageLimitSpec (p : Program) : Prop :=
  match Trusted.MirSemantics.getElem? p.bodies 0 with
  | none => False
  | some body =>
    body.identity = clampPageLimitIdentity ∧
    ∀ q : Query,
      ValidEntryArgsV2 body q →
      ¬ DivergesV2 (entryProgForBody p 0) q ∧
      match q.args with
      | [.scalar lim] =>
        let r := clampSpec 1 maxPageLimit lim.bits.toNat
        1 ≤ r ∧ r ≤ maxPageLimit ∧
        ∃ out : Out,
          BehaviorV2 (entryProgForBody p 0) q (.returned out) ∧
          out.ret = .scalar ⟨.isize, false, BitVec.ofNat 128 r⟩ ∧
          out.callerMem = q.callerMem
      | _ => False

/-- Behavioral invariants for `plan_after_seq_page(total_count, tab_seq, after_seq, first_pos, limit)`.
Proves overflow- and underflow-freedom for all inputs (catching `total_count - pos` panic when
`first_pos > total_count`), in-bounds slice `[start, end)` with `start ≤ end = total_count`,
exact `has_more` and `prev_index` bounds, window size bound, and exact incremental-vs-reset decision. -/
def planAfterSeqPageSpec (p : Program) : Prop :=
  match Trusted.MirSemantics.getElem? p.bodies 1 with
  | none => False
  | some body =>
    body.identity = planAfterSeqPageIdentity ∧
    ∀ q : Query,
      ValidEntryArgsV2 body q →
      ¬ DivergesV2 (entryProgForBody p 1) q ∧
      match q.args with
      | [.scalar totalSv, .scalar tabSeqSv, .scalar afterSeqSv,
         .optionVal firstPosOpt, .optionVal limitOpt] =>
        let total := totalSv.bits.toNat
        let tabSeq := tabSeqSv.bits.toNat
        let afterSeq := afterSeqSv.bits.toNat
        let maxInc := match optUsizeToNat limitOpt with
          | none => maxPageLimit
          | some n => clampSpec 1 maxPageLimit n
        let pageSize := match optUsizeToNat limitOpt with
          | none => defaultPageLimit
          | some n => clampSpec 1 maxPageLimit n
        ∃ out : Out,
          BehaviorV2 (entryProgForBody p 1) q (.returned out) ∧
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
                match optUsizeToNat firstPosOpt with
                | none => False
                | some pos => pos ≤ total ∧ total - pos ≤ maxInc ∧ pos > 0)) ∧
            endIdx - startIdx ≤ (if incremental then maxInc else pageSize) ∧
            (incremental = true ↔
              (afterSeq = tabSeq ∨
                (afterSeq < tabSeq ∧
                  match optUsizeToNat firstPosOpt with
                  | none => True
                  | some pos => pos ≤ total ∧ total - pos ≤ maxInc))) ∧
            (match prevOpt with
              | none => incremental = false ∨ startIdx = 0
              | some (.scalar pSv) =>
                incremental = true ∧ pSv.bits.toNat < total ∧ pSv.bits.toNat + 1 = startIdx
              | some _ => False)
          | _ => False
      | _ => False

/-- Behavioral invariants for `plan_before_page(total_count, before_pos, limit)`.
Proves overflow-freedom, clamping of out-of-bounds `before_pos > total_count`, slice-bounds safety
(`start ≤ end ≤ total_count`), exact page size, and `has_more = (start > 0)`. -/
def planBeforePageSpec (p : Program) : Prop :=
  match Trusted.MirSemantics.getElem? p.bodies 2 with
  | none => False
  | some body =>
    body.identity = planBeforePageIdentity ∧
    ∀ q : Query,
      ValidEntryArgsV2 body q →
      ¬ DivergesV2 (entryProgForBody p 2) q ∧
      match q.args with
      | [.scalar totalSv, .optionVal beforeOpt, .optionVal limitOpt] =>
        let total := totalSv.bits.toNat
        let pageSize := match optUsizeToNat limitOpt with
          | none => defaultPageLimit
          | some n => clampSpec 1 maxPageLimit n
        ∃ out : Out,
          BehaviorV2 (entryProgForBody p 2) q (.returned out) ∧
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
            (match optUsizeToNat beforeOpt with
              | none => startIdx = 0 ∧ endIdx = 0
              | some pPos =>
                endIdx = natMin total pPos ∧
                startIdx = if endIdx > pageSize then endIdx - pageSize else 0)
          | _ => False
      | _ => False

/-- Behavioral invariants for `plan_latest_page(total_count, limit)`.
Proves overflow-freedom, slice-bounds safety (`start ≤ end = total_count`), exact window size when
`limit = Some(n)`, and full-history span `[0, total_count)` when `limit = None`. -/
def planLatestPageSpec (p : Program) : Prop :=
  match Trusted.MirSemantics.getElem? p.bodies 3 with
  | none => False
  | some body =>
    body.identity = planLatestPageIdentity ∧
    ∀ q : Query,
      ValidEntryArgsV2 body q →
      ¬ DivergesV2 (entryProgForBody p 3) q ∧
      match q.args with
      | [.scalar totalSv, .optionVal limitOpt] =>
        let total := totalSv.bits.toNat
        ∃ out : Out,
          BehaviorV2 (entryProgForBody p 3) q (.returned out) ∧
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
            (match optUsizeToNat limitOpt with
              | none => startIdx = 0
              | some n =>
                let ps := clampSpec 1 maxPageLimit n
                endIdx - startIdx ≤ ps ∧
                startIdx = if total > ps then total - ps else 0)
          | _ => False
      | _ => False

/-- Behavioral specification for `should_compact_log(live_records, live_bytes, total_records, total_bytes)`.
Proves overflow-freedom and exact equivalence to the unbounded mathematical threshold
`total_records ≥ live_records + 16 ∨ (total_bytes ≥ live_bytes + 65536 ∧ total_bytes ≥ 2 * live_bytes)`,
catching `live_bytes.saturating_mul(2)` false positives above `usize::MAX / 2`. -/
def shouldCompactLogSpec (p : Program) : Prop :=
  match Trusted.MirSemantics.getElem? p.bodies 4 with
  | none => False
  | some body =>
    body.identity = shouldCompactLogIdentity ∧
    ∀ q : Query,
      ValidEntryArgsV2 body q →
      ¬ DivergesV2 (entryProgForBody p 4) q ∧
      match q.args with
      | [.scalar liveRecSv, .scalar liveBytesSv, .scalar totalRecSv, .scalar totalBytesSv] =>
        let liveRec := liveRecSv.bits.toNat
        let liveBytes := liveBytesSv.bits.toNat
        let totalRec := totalRecSv.bits.toNat
        let totalBytes := totalBytesSv.bits.toNat
        ∃ out : Out,
          BehaviorV2 (entryProgForBody p 4) q (.returned out) ∧
          out.callerMem = q.callerMem ∧
          match out.ret with
          | .bool compact =>
            compact = true ↔
              (totalRec ≥ liveRec + compactDeadRecords ∨
                (totalBytes ≥ liveBytes + compactDeadBytes ∧
                  totalBytes ≥ liveBytes + liveBytes))
          | _ => False
      | _ => False

/-- Whole-unit property: captured with `-Coverflow-checks=yes`, and all 5 store pagination
and log-compaction functions satisfy total correctness without overflow or panics. -/
def property (p : Program) : Prop :=
  p.overflowChecks = true ∧
  clampPageLimitSpec p ∧
  planAfterSeqPageSpec p ∧
  planBeforePageSpec p ∧
  planLatestPageSpec p ∧
  shouldCompactLogSpec p

def specs : SpecsV2 := ⟨fun _ _ => True, property⟩

end Spec
