//! Codex harness.

use futures_util::future::BoxFuture;
use std::path::Path;

use super::turn::{PreparedTurn, TurnRequest};
use super::{Harness, ModelList, OutputStream};
use crate::protocol::AgentUsageResponse;

mod models;
mod sign_in;
mod turn;
pub(crate) mod usage;

pub struct Codex;

impl Harness for Codex {
    fn kind(&self) -> &'static str {
        "codex"
    }

    fn name(&self) -> &'static str {
        "Codex"
    }

    fn label(&self) -> &'static str {
        "Codex"
    }

    fn description(&self) -> &'static str {
        "Codex CLI"
    }

    fn binary(&self) -> &'static str {
        "codex"
    }

    fn cached_models(&self) -> ModelList {
        crate::harnesses::models::cached_disk_models("codex", models::read_models_from_disk)
    }

    fn models(&self, _force_refresh: bool) -> BoxFuture<'_, ModelList> {
        // Reading the CLI's local files is cheap, so every request re-reads them.
        Box::pin(std::future::ready(
            crate::harnesses::models::refresh_disk_models("codex", models::read_models_from_disk),
        ))
    }

    fn prepare_turn(&self, req: TurnRequest) -> PreparedTurn {
        turn::prepare_turn(req)
    }

    fn usage<'a>(&'a self, home: &'a Path) -> BoxFuture<'a, AgentUsageResponse> {
        Box::pin(usage::fetch_usage(home))
    }

    fn is_signed_out(&self, stream: OutputStream, line: &str) -> bool {
        sign_in::is_signed_out(stream, line)
    }

    fn sign_in_command(&self) -> &'static str {
        sign_in::COMMAND
    }
}
