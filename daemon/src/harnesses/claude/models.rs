//! Model list for the Claude Code harness, read from Claude's settings and model catalog.

use serde_json::{json, Value};
use std::collections::HashSet;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::Stdio;
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio::process::Command;

use crate::harnesses::models::{nonblank, read_json_safe};
use crate::harnesses::{BoxFuture, ModelList};
use crate::protocol::AgentModelOption;
use crate::sys::config::{enriched_path, home_dir, resolve_binary};

/// The `model` set in `~/.claude/settings.json`, which Claude Code runs when a turn names none.
fn read_settings_model(home: Option<&Path>) -> Option<String> {
    let base: PathBuf = home.map(Path::to_path_buf).unwrap_or_else(home_dir);
    read_json_safe(&base.join(".claude").join("settings.json"))
        .and_then(|s| nonblank(s.get("model")))
}

/// The model list from Claude Code's cached model catalog, used when Claude Code cannot answer.
pub(crate) fn read_models_from_disk(
    home: Option<&Path>,
) -> (Option<String>, Vec<AgentModelOption>) {
    let base: PathBuf = home.map(Path::to_path_buf).unwrap_or_else(home_dir);
    let claude_dir = base.join(".claude");
    let default_model = read_settings_model(home);

    let catalog_dir = claude_dir.join("cache").join("model-catalog");
    let mut models: Vec<AgentModelOption> = Vec::new();
    let mut seen = HashSet::new();
    if let Ok(entries) = fs::read_dir(&catalog_dir) {
        let mut files: Vec<PathBuf> = entries
            .filter_map(|e| e.ok().map(|e| e.path()))
            .filter(|p| p.extension().and_then(|s| s.to_str()) == Some("json"))
            .collect();
        files.sort_by(|a, b| {
            let ma = fs::metadata(a).and_then(|m| m.modified()).ok();
            let mb = fs::metadata(b).and_then(|m| m.modified()).ok();
            mb.cmp(&ma)
        });
        for f in files {
            let Some(parsed) = read_json_safe(&f) else {
                continue;
            };
            let raw_models = parsed
                .get("catalog")
                .and_then(Value::as_object)
                .and_then(|c| c.get("config"))
                .and_then(Value::as_object)
                .and_then(|c| c.get("models"))
                .and_then(Value::as_array);
            let Some(arr) = raw_models else {
                continue;
            };
            if arr.is_empty() {
                continue;
            }
            for item in arr {
                let Some(obj) = item.as_object() else {
                    continue;
                };
                let model_id = obj
                    .get("id")
                    .and_then(Value::as_str)
                    .map(str::trim)
                    .unwrap_or("");
                if model_id.is_empty() || !seen.insert(model_id.to_string()) {
                    continue;
                }
                let name = nonblank(obj.get("name")).unwrap_or_else(|| model_id.to_string());
                let description = nonblank(obj.get("description"));
                let is_default = default_model.as_deref() == Some(model_id);
                models.push(AgentModelOption {
                    id: model_id.to_string(),
                    name,
                    description,
                    is_default,
                });
            }
            if !models.is_empty() {
                break;
            }
        }
    }

    if models.is_empty() {
        models = vec![
            AgentModelOption {
                id: "opus".to_string(),
                name: "Opus".to_string(),
                description: Some("Most capable Claude model alias".to_string()),
                is_default: false,
            },
            AgentModelOption {
                id: "sonnet".to_string(),
                name: "Sonnet".to_string(),
                description: Some("Balanced Claude model alias".to_string()),
                is_default: false,
            },
            AgentModelOption {
                id: "haiku".to_string(),
                name: "Haiku".to_string(),
                description: Some("Fastest Claude model alias".to_string()),
                is_default: false,
            },
        ];
    }
    (default_model, models)
}

const MODELS_REQUEST_ID: &str = "agentsterm-models";

/// Asks Claude Code which models the signed-in account can use: the SDK `initialize` control
/// request reports them. No prompt is sent, so this uses no tokens.
pub(crate) fn fetch_live_models() -> BoxFuture<'static, Result<ModelList, String>> {
    Box::pin(async {
        let models = initialize_models().await?;
        Ok(live_model_list(read_settings_model(None), &models))
    })
}

async fn initialize_models() -> Result<Vec<Value>, String> {
    let binary = resolve_binary("claude").ok_or("Claude Code CLI not found on PATH")?;
    let mut child = Command::new(binary)
        .args([
            "-p",
            "--input-format",
            "stream-json",
            "--output-format",
            "stream-json",
            "--verbose",
            "--no-session-persistence",
        ])
        .current_dir(home_dir())
        .env("PATH", enriched_path())
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .kill_on_drop(true)
        .spawn()
        .map_err(|e| format!("Failed to start Claude Code: {e}"))?;
    let mut stdin = child.stdin.take().ok_or("Missing Claude Code stdin")?;
    let stdout = child.stdout.take().ok_or("Missing Claude Code stdout")?;
    let request = json!({
        "type": "control_request",
        "request_id": MODELS_REQUEST_ID,
        "request": { "subtype": "initialize" }
    });
    stdin
        .write_all(format!("{request}\n").as_bytes())
        .await
        .map_err(|e| format!("Failed writing to Claude Code: {e}"))?;

    let mut lines = BufReader::new(stdout).lines();
    loop {
        let line = lines
            .next_line()
            .await
            .map_err(|e| format!("Failed reading Claude Code output: {e}"))?
            .ok_or("Claude Code exited before listing models")?;
        let Ok(msg) = serde_json::from_str::<Value>(line.trim()) else {
            continue;
        };
        let Some(response) = msg
            .get("response")
            .filter(|_| msg.get("type").and_then(Value::as_str) == Some("control_response"))
            .filter(|r| r.get("request_id").and_then(Value::as_str) == Some(MODELS_REQUEST_ID))
        else {
            continue;
        };
        if response.get("subtype").and_then(Value::as_str) != Some("success") {
            let detail = response.get("error").and_then(Value::as_str);
            return Err(detail.unwrap_or("initialize failed").to_string());
        }
        return Ok(response
            .pointer("/response/models")
            .and_then(Value::as_array)
            .cloned()
            .unwrap_or_default());
    }
}

/// Strips a context-window suffix such as `[1m]` from a configured model name.
fn base_model_name(model: &str) -> &str {
    match model.find('[') {
        Some(i) if model.ends_with(']') => &model[..i],
        _ => model,
    }
}

/// Builds the model list from the `initialize` response's models. Entries are keyed by the
/// full model ID they resolve to, so aliases like `opus` merge with the model they name. The
/// configured model stays the default when it is listed; otherwise the `default` entry's model
/// is used, and also returned as the fallback so turns stop running the configured model.
pub(crate) fn live_model_list(settings_model: Option<String>, entries: &[Value]) -> ModelList {
    let resolved =
        |e: &Value| nonblank(e.get("resolvedModel")).or_else(|| nonblank(e.get("value")));
    let mut seen = HashSet::new();
    let mut models = Vec::new();
    let mut server_default = None;
    for entry in entries {
        let Some(id) = resolved(entry) else {
            continue;
        };
        if entry.get("value").and_then(Value::as_str) == Some("default") {
            server_default.get_or_insert(id);
            continue;
        }
        if !seen.insert(id.clone()) {
            continue;
        }
        models.push(AgentModelOption {
            name: nonblank(entry.get("displayName")).unwrap_or_else(|| id.clone()),
            description: nonblank(entry.get("description")),
            id,
            is_default: false,
        });
    }
    let server_default = server_default.or_else(|| models.first().map(|m| m.id.clone()));
    let configured = settings_model
        .as_deref()
        .map(base_model_name)
        .and_then(|want| {
            entries
                .iter()
                .find(|e| {
                    [e.get("value"), e.get("resolvedModel")]
                        .into_iter()
                        .flatten()
                        .filter_map(Value::as_str)
                        .any(|v| v.eq_ignore_ascii_case(want))
                })
                .and_then(resolved)
        });
    let fallback_model = match (&settings_model, &configured) {
        (Some(_), None) => server_default.clone(),
        _ => None,
    };
    let default_model = configured.or(server_default);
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
            json!({"value": "default", "resolvedModel": "claude-opus-5-5",
                   "displayName": "Default (recommended)"}),
            json!({"value": "opus", "resolvedModel": "claude-opus-5-5", "displayName": "Opus 5.5",
                   "description": "For complex work"}),
            json!({"value": "sonnet", "resolvedModel": "claude-sonnet-5-5",
                   "displayName": "Sonnet 5.5"}),
            json!({"value": "claude-opus-5-5", "resolvedModel": "claude-opus-5-5",
                   "displayName": "Opus 5.5 (pinned)"}),
            json!({"value": "claude-opus-4-8", "resolvedModel": "claude-opus-4-8",
                   "displayName": "Opus 4.8"}),
        ]
    }

    fn ids(list: &ModelList) -> Vec<&str> {
        list.models.iter().map(|m| m.id.as_str()).collect()
    }

    #[test]
    fn aliases_merge_into_resolved_models_and_default_entry_sets_the_default() {
        let list = live_model_list(None, &entries());
        assert_eq!(
            ids(&list),
            ["claude-opus-5-5", "claude-sonnet-5-5", "claude-opus-4-8"]
        );
        assert_eq!(list.models[0].name, "Opus 5.5");
        assert_eq!(list.default_model.as_deref(), Some("claude-opus-5-5"));
        assert_eq!(list.fallback_model, None);
        assert!(list.models[0].is_default);
    }

    #[test]
    fn configured_alias_or_id_with_context_suffix_stays_default() {
        for configured in ["sonnet", "claude-sonnet-5-5", "Sonnet", "sonnet[1m]"] {
            let list = live_model_list(Some(configured.to_string()), &entries());
            assert_eq!(
                list.default_model.as_deref(),
                Some("claude-sonnet-5-5"),
                "{configured}"
            );
            assert_eq!(list.fallback_model, None, "{configured}");
            assert!(list.models[1].is_default, "{configured}");
        }
    }

    #[test]
    fn unavailable_configured_model_falls_back_to_default_entry() {
        let list = live_model_list(Some("claude-retired-1".to_string()), &entries());
        assert_eq!(list.default_model.as_deref(), Some("claude-opus-5-5"));
        assert_eq!(list.fallback_model.as_deref(), Some("claude-opus-5-5"));
        assert!(!ids(&list).contains(&"claude-retired-1"));
    }
}
