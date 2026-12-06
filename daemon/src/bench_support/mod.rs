//! Internal benchmark facades for `daemon/benches/*.rs`.
//!
//! Exposed under `#[doc(hidden)]` like `fuzz_targets` so integration benches can drive
//! internal daemon types without making them part of a public API. Release LTO strips
//! unused items from `agentsterm-daemon`.

pub mod runtime_blocking;
pub mod streaming;
pub mod tab_status;
