mod app_state;
#[doc(hidden)]
pub mod bench_runtime_blocking;
#[doc(hidden)]
pub mod bench_tab_status;
mod cli;
mod content;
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
#[doc(hidden)]
pub mod streaming_bench_support;
mod sys;
mod update;

pub use cli::run_main;
