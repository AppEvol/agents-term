//! Claude Code harness.

use futures_util::future::BoxFuture;
use std::path::Path;

use super::turn::{PreparedTurn, TurnRequest};
use super::{Harness, ModelList};
use crate::protocol::AgentUsageResponse;

mod models;
mod turn;
mod usage;

pub struct Claude;

impl Harness for Claude {
    fn kind(&self) -> &'static str {
        "claude"
    }

    fn name(&self) -> &'static str {
        "Claude Code"
    }

    fn label(&self) -> &'static str {
        "Claude"
    }

    fn description(&self) -> &'static str {
        "Claude CLI"
    }

    fn binary(&self) -> &'static str {
        "claude"
    }

    fn cached_models(&self) -> ModelList {
        crate::models::cached_disk_models("claude", models::read_models_from_disk)
    }

    fn models(&self, _force_refresh: bool) -> BoxFuture<'_, ModelList> {
        // Reading the CLI's local files is cheap, so every request re-reads them.
        Box::pin(std::future::ready(crate::models::refresh_disk_models(
            "claude",
            models::read_models_from_disk,
        )))
    }

    fn prepare_turn(&self, req: TurnRequest) -> PreparedTurn {
        turn::prepare_turn(req)
    }

    fn usage<'a>(&'a self, home: &'a Path) -> BoxFuture<'a, AgentUsageResponse> {
        Box::pin(usage::fetch_usage(home))
    }
}
