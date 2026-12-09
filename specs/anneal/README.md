# Anneal Formal Verification Specs (`daemon/`)

Formal MIR-level Lean 4 proofs for safety- and security-critical pure logic in the Rust VM daemon (`daemon/src/`), verified directly against the production `.rs` source files with [Google Anneal](https://github.com/google/anneal) (`cargo-anneal`) under `-Coverflow-checks=yes`.

## Verified Production Units

| Unit | Production Rust Module | Verified Functions | Proved Properties |
| --- | --- | --- | --- |
| [`pty_ring_math/`](pty_ring_math/) | [`daemon/src/pty/ring_math.rs`](../../daemon/src/pty/ring_math.rs) | `clamp_cols`, `clamp_rows`, `plan_append`, `plan_replay_tail`, `advance_cursor` | Panic-free under `-Coverflow-checks=yes` (no `usize`/`u64` overflow or underflow), exact clamping into `[10, 512]` / `[4, 256]`, ring-buffer capacity and `[base_seq, next_seq)` window preservation, replay slice bounds, and monotonic saturating cursor advance. |
| [`store_page_plan/`](store_page_plan/) | [`daemon/src/store/page_plan.rs`](../../daemon/src/store/page_plan.rs) | `clamp_page_limit`, `plan_after_seq_page`, `plan_before_page`, `plan_latest_page`, `should_compact_log` | Panic-free under `-Coverflow-checks=yes`, valid `[start, end)` slice bounds (`start <= end <= total_count`), exact page-limit clamping `[1, 200]`, guarded incremental `afterSeq` sync without underflow on out-of-bounds `first_pos`, and overflow-free compaction threshold math (`live_bytes * 2` saturation). |
| [`security_checks/`](security_checks/) | [`daemon/src/sys/security_checks.rs`](../../daemon/src/sys/security_checks.rs) | `ct_diff_32`, `is_safe_tab_id_bytes`, `sniff_image_kind` | Panic-free under `-Coverflow-checks=yes` (no out-of-bounds indexing or overflow), `ct_diff_32(a, b) == 0` iff all 32 bytes are equal (for SHA-256 bearer-token comparison), `is_safe_tab_id_bytes` rejects empty, `> 128` byte, leading `.`, `..`, and non-`[A-Za-z0-9_.-]` inputs, and `sniff_image_kind` matches exact PNG/JPEG/GIF/WebP magic-byte headers across all slice lengths. |

## Running Locally

```bash
# Install pinned cargo-anneal + omnibus Lean/MIR toolchain (first run only)
scripts/run-anneal-checks.sh --ensure-tools

# Verify all 3 units untainted and audit every Receipt Schema v3 output
scripts/run-anneal-checks.sh

# Verify a single unit
scripts/run-anneal-checks.sh --unit security_checks
```

Every run produces Receipt Schema v3 JSON files and validates each receipt with `cargo anneal inspect --require-untainted --require-containment --allow-anneal-unstable=mir_ast,mir_semantics` (0 `sorry`, sandboxed Lean elaboration, multi-kernel replay).

## Scope & Caveats

- **Stage-0 Alpha Profile v2 semantics:** Anneal `0.2.0-alpha.16` verifies each unit under experimental MIR Profile v2 (`candidate_features: mir_ast, mir_semantics`), targeting `x86_64-unknown-linux-gnu` (`edition = 2021`, `panic = unwind`, `-Coverflow-checks=yes`). Profile v2 models caller memory, single-level references, and little-endian byte order without a full Stacked/Tree Borrows aliasing model; `correspondence` is marked `inapplicable` for Profile v2 captures.
- **Selected-unit scope:** Each unit proves the selected pure functions listed above (zero external crate dependencies so Anneal captures the exact production `.rs` file directly). I/O, locking, filesystem syscalls, HTTP/WS routing, and PTY subprocesses remain verified by Rust unit/PBT/crash/soak tests, 9 libFuzzer + ASan targets, and multi-distro Docker VM E2E tests.
- **Containment:** On Linux hosts where unprivileged `bwrap` user namespaces are restricted by AppArmor, Anneal uses Tier 2 Landlock + seccomp containment (`linux_landlock_seccomp`).
