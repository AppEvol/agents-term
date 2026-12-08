//! Internal benchmark facades for `daemon/benches/*.rs`.
//!
//! Feature-gated behind `bench-support` (enabled via `required-features` on `[[bench]]` targets)
//! so production daemon builds never compile benchmark scaffolding.

pub mod runtime_blocking;
pub mod streaming;
pub mod tab_status;
