//! Antigravity harness.

use futures_util::future::BoxFuture;
use std::path::Path;

use super::turn::{PreparedTurn, TurnRequest};
use super::{Harness, ModelList};
use crate::protocol::AgentUsageResponse;

mod models;
mod turn;
mod usage;

pub struct Agy;

impl Harness for Agy {
    fn kind(&self) -> &'static str {
        "agy"
    }

    fn name(&self) -> &'static str {
        "Antigravity"
    }

    fn label(&self) -> &'static str {
        "Antigravity"
    }

    fn description(&self) -> &'static str {
        "Antigravity CLI"
    }

    fn binary(&self) -> &'static str {
        "agy"
    }

    fn cached_models(&self) -> ModelList {
        models::cached_models()
    }

    fn models(&self, force_refresh: bool) -> BoxFuture<'_, ModelList> {
        Box::pin(models::models(force_refresh))
    }

    fn prepare_turn(&self, req: TurnRequest) -> PreparedTurn {
        turn::prepare_turn(req)
    }

    fn usage<'a>(&'a self, home: &'a Path) -> BoxFuture<'a, AgentUsageResponse> {
        Box::pin(usage::fetch_usage(home))
    }
}
