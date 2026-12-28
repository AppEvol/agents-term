//! Antigravity harness.

use std::path::Path;

use super::turn::{PreparedTurn, TurnRequest};
use super::{BoxFuture, Harness, HarnessInstallSpec, ModelList, OutputStream};
use crate::protocol::AgentUsageResponse;

mod dbus;
pub(crate) mod models;
mod sign_in;
#[cfg(test)]
pub(crate) mod turn;
#[cfg(not(test))]
mod turn;
pub(crate) mod usage;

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

    fn is_signed_out(&self, stream: OutputStream, line: &str) -> bool {
        sign_in::is_signed_out(stream, line)
    }

    fn sign_in_command(&self) -> &'static str {
        sign_in::COMMAND
    }

    fn install_spec(&self) -> HarnessInstallSpec {
        HarnessInstallSpec {
            display_command: "curl -fsSL https://antigravity.google/cli/install.sh | bash",
            script_url: "https://antigravity.google/cli/install.sh",
            shell: "bash",
        }
    }
}
