//! Model list for the Codex harness, read from Codex's config and model cache.

use serde_json::{json, Value};
use std::collections::HashSet;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::Stdio;
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio::process::{ChildStdin, Command};

use crate::harnesses::models::{nonblank, read_json_safe};
use crate::harnesses::{BoxFuture, ModelList};
use crate::protocol::AgentModelOption;
use crate::sys::config::{enriched_path, home_dir, resolve_binary, SERVER_VERSION};
use crate::sys::util::is_number;

fn is_toml_table_header(trimmed: &str) -> bool {
    let header = trimmed.split('#').next().unwrap_or("").trim();
    header.starts_with('[') && header.ends_with(']')
}

/// Parses a root-level `model = "..."` (or `'...'`) from `config.toml`, stopping before the
/// first TOML table header so profile/provider sections are never mistaken for the default model.
fn parse_root_config_model(content: &str) -> Option<String> {
    for line in content.lines() {
        let trimmed = line.trim();
        if trimmed.is_empty() || trimmed.starts_with('#') {
            continue;
        }
        if is_toml_table_header(trimmed) {
            break;
        }
        let Some((key, rest)) = trimmed.split_once('=') else {
            continue;
        };
        if key.trim() != "model" {
            continue;
        }
        let val = rest.trim();
        let parsed = if let Some(after_q) = val.strip_prefix('"') {
            after_q.split_once('"').map(|(inner, _)| inner)
        } else if let Some(after_q) = val.strip_prefix('\'') {
            after_q.split_once('\'').map(|(inner, _)| inner)
        } else {
            None
        };
        return parsed
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string);
    }
    None
}

/// The `model` set in `~/.codex/config.toml`, which Codex runs when a turn names none.
fn read_config_model(home: Option<&Path>) -> Option<String> {
    let base: PathBuf = home.map(Path::to_path_buf).unwrap_or_else(home_dir);
    fs::read_to_string(base.join(".codex").join("config.toml"))
        .ok()
        .and_then(|content| parse_root_config_model(&content))
}

/// The model list from Codex's local model cache, used when `codex app-server` cannot answer.
pub(crate) fn read_models_from_disk(
    home: Option<&Path>,
) -> (Option<String>, Vec<AgentModelOption>) {
    let base: PathBuf = home.map(Path::to_path_buf).unwrap_or_else(home_dir);
    let codex_dir = base.join(".codex");
    let default_model = read_config_model(home);

    let mut seen = HashSet::new();
    let mut sortable: Vec<(f64, AgentModelOption)> = Vec::new();
    if let Some(cache_map) = read_json_safe(&codex_dir.join("models_cache.json")) {
        if let Some(raw_models) = cache_map.get("models").and_then(Value::as_array) {
            for item in raw_models {
                let Some(obj) = item.as_object() else {
                    continue;
                };
                if obj.get("visibility").and_then(Value::as_str) == Some("hide")
                    || obj.get("supported_in_api").and_then(Value::as_bool) == Some(false)
                {
                    continue;
                }
                let model_id = obj
                    .get("slug")
                    .and_then(Value::as_str)
                    .map(str::trim)
                    .unwrap_or("");
                if model_id.is_empty() || !seen.insert(model_id.to_string()) {
                    continue;
                }
                let priority = obj
                    .get("priority")
                    .filter(|v| is_number(v))
                    .and_then(Value::as_f64)
                    .unwrap_or(999.0);
                let name =
                    nonblank(obj.get("display_name")).unwrap_or_else(|| model_id.to_string());
                let description = nonblank(obj.get("description"));
                let is_default = default_model.as_deref() == Some(model_id);
                sortable.push((
                    priority,
                    AgentModelOption {
                        id: model_id.to_string(),
                        name,
                        description,
                        is_default,
                    },
                ));
            }
        }
    }
    sortable.sort_by(|a, b| a.0.total_cmp(&b.0));
    let mut models: Vec<AgentModelOption> = sortable.into_iter().map(|(_, m)| m).collect();
    // Only offer the configured model on its own when the cache lists nothing: a model missing
    // from a non-empty cache is one the signed-in account cannot use.
    if let Some(def) = default_model.as_ref().filter(|_| models.is_empty()) {
        models.push(AgentModelOption {
            id: def.clone(),
            name: def.clone(),
            description: None,
            is_default: true,
        });
    }
    let default_model = default_model.filter(|d| models.iter().any(|m| &m.id == d));
    (default_model, models)
}

/// Most `model/list` pages to follow, in case a server keeps returning a cursor.
const MAX_MODEL_LIST_PAGES: usize = 20;

/// Asks `codex app-server` which models the signed-in account can use (`model/list`).
pub(crate) fn fetch_live_models() -> BoxFuture<'static, Result<ModelList, String>> {
    Box::pin(async {
        let models = rpc_list_models().await?;
        Ok(live_model_list(read_config_model(None), &models))
    })
}

async fn rpc_list_models() -> Result<Vec<Value>, String> {
    let binary = resolve_binary("codex").ok_or("Codex CLI not found on PATH")?;
    let mut child = Command::new(binary)
        .args(["app-server", "--stdio"])
        .env("PATH", enriched_path())
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .kill_on_drop(true)
        .spawn()
        .map_err(|e| format!("Failed to start codex app-server: {e}"))?;
    let mut stdin = child.stdin.take().ok_or("Missing codex app-server stdin")?;
    let stdout = child
        .stdout
        .take()
        .ok_or("Missing codex app-server stdout")?;
    let mut lines = BufReader::new(stdout).lines();

    let init = json!({
        "jsonrpc": "2.0",
        "id": 0,
        "method": "initialize",
        "params": {
            "clientInfo": { "name": "agentsterm", "version": SERVER_VERSION },
            "capabilities": {}
        }
    });
    write_line(&mut stdin, &init).await?;

    let mut models = Vec::new();
    let mut cursor: Option<String> = None;
    for id in 1..=MAX_MODEL_LIST_PAGES {
        let request = json!({
            "jsonrpc": "2.0",
            "id": id,
            "method": "model/list",
            "params": { "cursor": cursor }
        });
        write_line(&mut stdin, &request).await?;
        let result = loop {
            let line = lines
                .next_line()
                .await
                .map_err(|e| format!("Failed reading codex app-server output: {e}"))?
                .ok_or("Codex app-server exited before listing models")?;
            let Ok(msg) = serde_json::from_str::<Value>(line.trim()) else {
                continue;
            };
            if msg.get("id").and_then(Value::as_u64) != Some(id as u64) {
                continue;
            }
            if let Some(err) = msg.get("error") {
                let detail = err.get("message").and_then(Value::as_str);
                return Err(detail.unwrap_or("model/list failed").to_string());
            }
            break msg.get("result").cloned().unwrap_or(Value::Null);
        };
        if let Some(page) = result.get("data").and_then(Value::as_array) {
            models.extend(page.iter().cloned());
        }
        cursor = nonblank(result.get("nextCursor"));
        if cursor.is_none() {
            break;
        }
    }
    Ok(models)
}

async fn write_line(stdin: &mut ChildStdin, msg: &Value) -> Result<(), String> {
    stdin
        .write_all(format!("{msg}\n").as_bytes())
        .await
        .map_err(|e| format!("Failed writing to codex app-server: {e}"))
}

/// Builds the model list from `model/list` entries. The configured model stays the default
/// when the account can use it; otherwise Codex's own default is used, and also returned as
/// the fallback so turns stop running the configured model.
pub(crate) fn live_model_list(config_model: Option<String>, entries: &[Value]) -> ModelList {
    let mut seen = HashSet::new();
    let mut models = Vec::new();
    let mut server_default = None;
    for entry in entries {
        if entry.get("hidden").and_then(Value::as_bool) == Some(true) {
            continue;
        }
        let Some(id) = nonblank(entry.get("model")).or_else(|| nonblank(entry.get("id"))) else {
            continue;
        };
        if !seen.insert(id.clone()) {
            continue;
        }
        if server_default.is_none() && entry.get("isDefault").and_then(Value::as_bool) == Some(true)
        {
            server_default = Some(id.clone());
        }
        models.push(AgentModelOption {
            name: nonblank(entry.get("displayName")).unwrap_or_else(|| id.clone()),
            description: nonblank(entry.get("description")),
            id,
            is_default: false,
        });
    }
    let server_default = server_default.or_else(|| models.first().map(|m| m.id.clone()));
    let config_listed = config_model.as_ref().filter(|c| seen.contains(*c)).cloned();
    let fallback_model = match (&config_model, &config_listed) {
        (Some(_), None) => server_default.clone(),
        _ => None,
    };
    let default_model = config_listed.or(server_default);
    for m in &mut models {
        m.is_default = default_model.as_deref() == Some(m.id.as_str());
    }
    ModelList {
        default_model,
        models,
        fallback_model,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn entries() -> Vec<Value> {
        vec![
            json!({"id": "gpt-6-luna", "model": "gpt-6-luna", "displayName": "GPT-6 Luna",
                   "description": "Frontier", "hidden": false, "isDefault": true}),
            json!({"id": "gpt-5.6-luna", "model": "gpt-5.6-luna", "displayName": "GPT-5.6 Luna",
                   "hidden": false, "isDefault": false}),
            json!({"id": "gpt-reserve", "model": "gpt-reserve", "hidden": true, "isDefault": false}),
        ]
    }

    #[test]
    fn unavailable_config_model_falls_back_to_codex_default() {
        let list = live_model_list(Some("gpt-6.2-astra".to_string()), &entries());
        let ids: Vec<_> = list.models.iter().map(|m| m.id.as_str()).collect();
        assert_eq!(ids, ["gpt-6-luna", "gpt-5.6-luna"]);
        assert_eq!(list.default_model.as_deref(), Some("gpt-6-luna"));
        assert_eq!(list.fallback_model.as_deref(), Some("gpt-6-luna"));
        assert!(list.models[0].is_default && !list.models[1].is_default);
        assert_eq!(list.models[0].name, "GPT-6 Luna");
    }

    #[test]
    fn available_config_model_stays_default_without_fallback() {
        let list = live_model_list(Some("gpt-5.6-luna".to_string()), &entries());
        assert_eq!(list.default_model.as_deref(), Some("gpt-5.6-luna"));
        assert_eq!(list.fallback_model, None);
        assert!(list.models[1].is_default && !list.models[0].is_default);

        let list = live_model_list(None, &entries());
        assert_eq!(list.default_model.as_deref(), Some("gpt-6-luna"));
        assert_eq!(list.fallback_model, None);
    }

    #[test]
    fn hidden_config_model_is_not_offered() {
        let list = live_model_list(Some("gpt-reserve".to_string()), &entries());
        assert!(list.models.iter().all(|m| m.id != "gpt-reserve"));
        assert_eq!(list.fallback_model.as_deref(), Some("gpt-6-luna"));
    }

    #[test]
    fn disk_reader_does_not_offer_config_model_missing_from_cache() {
        let home = crate::sys::util::TempDirGuard::uncreated("agentsterm-codex-models");
        let codex = home.join(".codex");
        fs::create_dir_all(&codex).unwrap();
        fs::write(codex.join("config.toml"), "model = \"gpt-6.2-astra\"\n").unwrap();
        fs::write(
            codex.join("models_cache.json"),
            json!({"models": [{"slug": "gpt-6-luna", "visibility": "list"}]}).to_string(),
        )
        .unwrap();
        let (default_model, models) = read_models_from_disk(Some(&home));
        assert_eq!(default_model, None);
        assert_eq!(models.len(), 1);
        assert_eq!(models[0].id, "gpt-6-luna");

        fs::remove_file(codex.join("models_cache.json")).unwrap();
        let (default_model, models) = read_models_from_disk(Some(&home));
        assert_eq!(default_model.as_deref(), Some("gpt-6.2-astra"));
        assert_eq!(models.len(), 1);
    }

    #[test]
    fn parse_root_config_model_ignores_subtables() {
        let profile_only = "[profiles.fast]\nmodel = \"gpt-profile-only\"\n";
        assert_eq!(parse_root_config_model(profile_only), None);

        let root_and_profile =
            "# comment\nmodel = \"gpt-root\" # default\n[profiles.fast]\nmodel = \"gpt-fast\"\n";
        assert_eq!(
            parse_root_config_model(root_and_profile).as_deref(),
            Some("gpt-root")
        );

        let single_quoted = "approval_policy = \"on-request\"\nmodel = 'gpt-literal'\n[[mcp_servers]]\nmodel = \"ignored\"\n";
        assert_eq!(
            parse_root_config_model(single_quoted).as_deref(),
            Some("gpt-literal")
        );

        let after_array_table = "[[mcp_servers]]\nmodel = \"not-root\"\n";
        assert_eq!(parse_root_config_model(after_array_table), None);
    }
}
