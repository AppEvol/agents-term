//! Internal benchmark facades for `daemon/benches/*.rs`.
//!
//! Feature-gated behind `bench-support` (enabled via `required-features` on `[[bench]]` targets)
//! so production daemon builds never compile benchmark scaffolding.
#![allow(
    clippy::expect_used,
    clippy::panic,
    clippy::too_many_lines,
    clippy::unwrap_used
)]

pub mod runtime_blocking;
pub mod streaming;
pub mod tab_status;
pub mod ui_tree;
