mod app_state;
#[cfg(feature = "bench-support")]
#[doc(hidden)]
pub mod bench_support;
mod cli;
mod content;
mod desktop;
#[cfg(any(test, feature = "fuzzing"))]
#[doc(hidden)]
pub mod fuzz_targets;
mod harnesses;
mod protocol;
mod pty;
mod runner;
#[cfg(test)]
mod security_pbt_tests;
mod server;
mod store;
mod sys;
mod update;

pub use cli::run_main;
