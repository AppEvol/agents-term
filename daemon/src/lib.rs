//! AgentsTerm VM daemon. The binary (`main.rs`) only calls [`run_main`].
//!
//! - `cli`: subcommands and the phone CLI (`agents_term_app_cli`)
//! - `server`: HTTP and WebSocket API
//! - `protocol`: wire types shared with the Android app
//! - `phone_bridge`: commands sent to the connected phone
//! - `runner`: runs turns: submit, queue, interrupt, stream, finish
//! - `harnesses`: what differs per coding agent (Antigravity, Claude Code, Codex)
//! - `store`: tabs and chat messages, in memory and on disk
//! - `content`: artifacts, attachments, inline images, replies and skills
//! - `reminders`: notes and reminders
//! - `pty`: interactive terminals and the persistent command shell
//! - `desktop`: virtual desktop
//! - `update`: self-update and rollback
//! - `sys`: config, paths, logging, tracing and other low-level support

// Unit test scenarios may exceed the 100-line production function cap.
#![cfg_attr(test, allow(clippy::too_many_lines))]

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
mod phone_bridge;
mod protocol;
mod pty;
mod reminders;
mod runner;
#[cfg(test)]
mod security_pbt_tests;
mod server;
mod store;
mod sys;
mod update;

pub use cli::run_main;
