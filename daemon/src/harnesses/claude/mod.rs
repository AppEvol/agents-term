//! Claude Code harness.

use std::path::Path;

use super::models::LiveModelSource;
use super::turn::{PreparedTurn, TurnRequest};
use super::{BoxFuture, Harness, HarnessInstallSpec, ModelList, OutputStream};
use crate::protocol::AgentUsageResponse;

mod background;
mod models;
mod sign_in;
mod turn;
pub(crate) mod usage;

pub struct Claude;

/// Models come from the CLI itself, with its local files as the fallback.
const MODELS: LiveModelSource = LiveModelSource {
    kind: "claude",
    fetch: models::fetch_live_models,
    disk: models::read_models_from_disk,
};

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
        MODELS.cached()
    }

    fn models(&self, force_refresh: bool) -> BoxFuture<'_, ModelList> {
        Box::pin(MODELS.refresh(force_refresh))
    }

    fn prepare_turn(&self, req: TurnRequest) -> PreparedTurn {
        turn::prepare_turn(req)
    }

    fn turn_env(&self) -> &'static [(&'static str, &'static str)] {
        background::TURN_ENV
    }

    fn stderr_warning(&self, line: &str) -> Option<&'static str> {
        background::stopped_warning(line)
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
            display_command: "curl -fsSL https://claude.ai/install.sh | bash",
            script_url: "https://claude.ai/install.sh",
            shell: "bash",
        }
    }
}
