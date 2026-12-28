//! Codex harness.

use std::path::Path;

use super::models::LiveModelSource;
use super::turn::{PreparedTurn, TurnRequest};
use super::{BoxFuture, Harness, HarnessInstallSpec, ModelList, OutputStream};
use crate::protocol::AgentUsageResponse;

mod models;
mod sign_in;
mod turn;
pub(crate) mod usage;

pub struct Codex;

/// Models come from the CLI itself, with its local files as the fallback.
const MODELS: LiveModelSource = LiveModelSource {
    kind: "codex",
    fetch: models::fetch_live_models,
    disk: models::read_models_from_disk,
};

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
        MODELS.cached()
    }

    fn models(&self, force_refresh: bool) -> BoxFuture<'_, ModelList> {
        Box::pin(MODELS.refresh(force_refresh))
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

    fn install_spec(&self) -> HarnessInstallSpec {
        HarnessInstallSpec {
            display_command: "curl -fsSL https://chatgpt.com/codex/install.sh | sh",
            script_url: "https://chatgpt.com/codex/install.sh",
            shell: "sh",
        }
    }
}
