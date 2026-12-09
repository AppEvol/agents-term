prelude
import Trusted.MirSemantics

namespace Spec

open Trusted.MirAst Trusted.MirSemantics

def ctDiff32Identity : String := "rust-path-v1::ct_diff_32"
def isSafeTabIdBytesIdentity : String := "rust-path-v1::is_safe_tab_id_bytes"
def sniffImageKindIdentity : String := "rust-path-v1::sniff_image_kind"

def maxTabIdLen : Nat := 128

/-- Read an initialized byte at `ptr + idx` from `entryMemoryWithCaller cm`. -/
noncomputable def readByteAt (cm : CallerMemory) (ptr : PtrVal) (idx : Nat) : Option Nat :=
  match ptr.allocId with
  | none => none
  | some aid =>
    match findAllocation aid (entryMemoryWithCaller cm).allocations with
    | none => none
    | some a =>
      match Trusted.MirSemantics.getElem? a.bytes (ptr.offsetBytes.toNat + idx) with
      | some (.init b _) => some b.toNat
      | _ => none

noncomputable def byteAt (cm : CallerMemory) (ptr : PtrVal) (idx : Nat) : Nat :=
  (readByteAt cm ptr idx).getD 0

/-- Allowed ASCII byte set for tab identifiers: `[a-zA-Z0-9_.-]`. -/
def isAllowedTabByte (b : Nat) : Prop :=
  (97 ≤ b ∧ b ≤ 122) ∨ (65 ≤ b ∧ b ≤ 90) ∨ (48 ≤ b ∧ b ≤ 57) ∨
    b = 95 ∨ b = 45 ∨ b = 46

/-- `ImageKind` MIR enum type matching `daemon/src/sys/security_checks.rs`. -/
def imageKindEnumTy : EnumTy :=
  { id := 765519849
    discrWidth := .isize
    discrSigned := true
    tagRepr := .scalar .i8 false
    discriminants := [0, 1, 2, 3, 4] }

/-- Exact leading-magic-byte specification for `sniff_image_kind`.
Variant indices: `0 = Png`, `1 = Jpg`, `2 = Gif`, `3 = Webp`, `4 = Bmp`. -/
def expectedImageKind (b : Nat → Nat) (len : Nat) : Option Nat :=
  if len ≥ 8 ∧ b 0 = 137 ∧ b 1 = 80 ∧ b 2 = 78 ∧ b 3 = 71 ∧
      b 4 = 13 ∧ b 5 = 10 ∧ b 6 = 26 ∧ b 7 = 10 then
    some 0
  else if len ≥ 3 ∧ b 0 = 255 ∧ b 1 = 216 ∧ b 2 = 255 then
    some 1
  else if len ≥ 6 ∧ b 0 = 71 ∧ b 1 = 73 ∧ b 2 = 70 ∧ b 3 = 56 ∧
      (b 4 = 55 ∨ b 4 = 57) ∧ b 5 = 97 then
    some 2
  else if len ≥ 12 ∧ b 0 = 82 ∧ b 1 = 73 ∧ b 2 = 70 ∧ b 3 = 70 ∧
      b 8 = 87 ∧ b 9 = 69 ∧ b 10 = 66 ∧ b 11 = 80 then
    some 3
  else if len ≥ 26 ∧ b 0 = 66 ∧ b 1 = 77 then
    some 4
  else
    none

/-- Behavioral specification for `ct_diff_32(a: &[u8; 32], b: &[u8; 32]) -> u8`.
Proves termination without bounds panic or overflow across all 32 iterations, and exact
zero-difference equivalence (`ret == 0 ↔ ∀ i < 32, a[i] == b[i]`). -/
def ctDiff32Spec (p : Program) : Prop :=
  match Trusted.MirSemantics.getElem? p.bodies 0 with
  | none => False
  | some body =>
    body.identity = ctDiff32Identity ∧
    ∀ q : Query,
      ValidEntryArgsV2 body q →
      ¬ DivergesV2 (entryProgForBody p 0) q ∧
      match q.args with
      | [.ptr pa, .ptr pb] =>
        ∃ out : Out,
          BehaviorV2 (entryProgForBody p 0) q (.returned out) ∧
          out.callerMem = q.callerMem ∧
          match out.ret with
          | .scalar diffSv =>
            diffSv.width = .i8 ∧
            diffSv.signed = false ∧
            (diffSv.bits.toNat = 0 ↔
              ∀ i : Nat, i < 32 → byteAt q.callerMem pa i = byteAt q.callerMem pb i)
          | _ => False
      | _ => False

/-- Behavioral specification for `is_safe_tab_id_bytes(bytes: &[u8]) -> bool`.
Proves termination without bounds panic or overflow for arbitrary slices (including empty slices),
and exact equivalence to: length in `[1, 128]`, no leading `.`, every byte in `[A-Za-z0-9_.-]`,
and no consecutive `..` path-traversal sequence. -/
def isSafeTabIdBytesSpec (p : Program) : Prop :=
  match Trusted.MirSemantics.getElem? p.bodies 1 with
  | none => False
  | some body =>
    body.identity = isSafeTabIdBytesIdentity ∧
    ∀ q : Query,
      ValidEntryArgsV2 body q →
      ¬ DivergesV2 (entryProgForBody p 1) q ∧
      match q.args with
      | [.slicePtr ptr len] =>
        ∃ out : Out,
          BehaviorV2 (entryProgForBody p 1) q (.returned out) ∧
          out.callerMem = q.callerMem ∧
          match out.ret with
          | .bool ok =>
            ok = true ↔
              (1 ≤ len.toNat ∧
               len.toNat ≤ maxTabIdLen ∧
               byteAt q.callerMem ptr 0 ≠ 46 ∧
               (∀ i : Nat, i < len.toNat → isAllowedTabByte (byteAt q.callerMem ptr i)) ∧
               (∀ i : Nat, i + 1 < len.toNat →
                 ¬ (byteAt q.callerMem ptr i = 46 ∧ byteAt q.callerMem ptr (i + 1) = 46)))
          | _ => False
      | _ => False

/-- Behavioral specification for `sniff_image_kind(bytes: &[u8]) -> Option<ImageKind>`.
Proves bounds- and overflow-safety on arbitrary (including empty and truncated) byte slices,
and exact leading-magic-byte classification into `Png`, `Jpg`, `Gif`, `Webp`, `Bmp`, or `None`. -/
def sniffImageKindSpec (p : Program) : Prop :=
  match Trusted.MirSemantics.getElem? p.bodies 2 with
  | none => False
  | some body =>
    body.identity = sniffImageKindIdentity ∧
    ∀ q : Query,
      ValidEntryArgsV2 body q →
      ¬ DivergesV2 (entryProgForBody p 2) q ∧
      match q.args with
      | [.slicePtr ptr len] =>
        ∃ out : Out,
          BehaviorV2 (entryProgForBody p 2) q (.returned out) ∧
          out.callerMem = q.callerMem ∧
          match expectedImageKind (byteAt q.callerMem ptr) len.toNat with
          | none => out.ret = .adtVal 0 (.tuple [])
          | some vi => out.ret = .adtVal 1 (.tuple [.enumVal imageKindEnumTy vi])
      | _ => False

/-- Whole-unit property: captured with `-Coverflow-checks=yes`, and all 3 security boundary
primitives satisfy total correctness without bounds panics or overflow. -/
def property (p : Program) : Prop :=
  p.overflowChecks = true ∧
  ctDiff32Spec p ∧
  isSafeTabIdBytesSpec p ∧
  sniffImageKindSpec p

def specs : SpecsV2 := ⟨fun _ _ => True, property⟩

end Spec
