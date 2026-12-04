use serde_json::Value;
use std::io::{self, Write};

pub(super) fn emit(val: &Value, pretty: bool) {
    let mut stdout = io::stdout().lock();
    if pretty {
        let _ = writeln!(
            stdout,
            "{}",
            serde_json::to_string_pretty(val).unwrap_or_default()
        );
    } else {
        let _ = writeln!(stdout, "{}", serde_json::to_string(val).unwrap_or_default());
    }
    let _ = stdout.flush();
}

pub(super) fn brief_node(node: &Value) -> String {
    let (cx, cy) = if let Some(arr) = node.get("center").and_then(Value::as_array) {
        (
            arr.first().and_then(Value::as_i64).unwrap_or(0),
            arr.get(1).and_then(Value::as_i64).unwrap_or(0),
        )
    } else if let Some(arr) = node.get("bounds").and_then(Value::as_array) {
        let l = arr.first().and_then(Value::as_i64).unwrap_or(0);
        let t = arr.get(1).and_then(Value::as_i64).unwrap_or(0);
        let r = arr.get(2).and_then(Value::as_i64).unwrap_or(l);
        let b = arr.get(3).and_then(Value::as_i64).unwrap_or(t);
        ((l + r) / 2, (t + b) / 2)
    } else if let Some(obj) = node.get("bounds").and_then(Value::as_object) {
        let l = obj.get("left").and_then(Value::as_i64).unwrap_or(0);
        let t = obj.get("top").and_then(Value::as_i64).unwrap_or(0);
        let r = obj.get("right").and_then(Value::as_i64).unwrap_or(l);
        let b = obj.get("bottom").and_then(Value::as_i64).unwrap_or(t);
        ((l + r) / 2, (t + b) / 2)
    } else {
        (0, 0)
    };

    let mut parts = vec![format!("[{cx},{cy}]")];
    if let Some(role) = node.get("role").and_then(Value::as_str) {
        if !role.is_empty() {
            parts.push(role.to_string());
        }
    }
    for key in ["text", "value", "description"] {
        let val = node.get(key).filter(|v| !v.is_null()).or_else(|| {
            if key == "description" {
                node.get("contentDescription").filter(|v| !v.is_null())
            } else {
                None
            }
        });
        if let Some(v) = val {
            let encoded = serde_json::to_string(v).unwrap_or_default();
            if key == "text" {
                parts.push(encoded);
            } else {
                parts.push(format!("{key}={encoded}"));
            }
        }
    }
    if let Some(tag) = node.get("tag").and_then(Value::as_str) {
        if !tag.is_empty() {
            parts.push(format!("tag={tag}"));
        }
    }
    if let Some(toggle) = node.get("toggle").and_then(Value::as_str) {
        if !toggle.is_empty() {
            parts.push(format!("toggle={toggle}"));
        }
    }
    if let Some(selected) = node.get("selected").and_then(Value::as_bool) {
        parts.push(format!("selected={selected}"));
    }
    for flag in [
        "clickable",
        "longClickable",
        "scrollable",
        "editable",
        "focused",
        "password",
    ] {
        if node.get(flag).and_then(Value::as_bool) == Some(true) {
            parts.push(flag.to_string());
        }
    }
    if node.get("enabled").and_then(Value::as_bool) == Some(false) {
        parts.push("disabled".to_string());
    }
    if let Some(window) = node.get("window").and_then(Value::as_i64) {
        if window != 0 {
            parts.push(format!("window={window}"));
        }
    }
    parts.join(" ")
}

pub(super) fn format_ui_brief(result: &Value) -> String {
    let w = result
        .get("width")
        .or_else(|| result.get("windowWidth"))
        .and_then(Value::as_i64)
        .unwrap_or(0);
    let h = result
        .get("height")
        .or_else(|| result.get("windowHeight"))
        .and_then(Value::as_i64)
        .unwrap_or(0);
    let windows = result
        .get("windows")
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .map(|win| {
                    let idx = win.get("index").and_then(Value::as_i64).unwrap_or(0);
                    let typ = win.get("type").and_then(Value::as_str).unwrap_or("unknown");
                    format!("{idx}:{typ}")
                })
                .collect::<Vec<_>>()
                .join(", ")
        })
        .unwrap_or_default();

    let mut lines = vec![format!(
        "# {w}x{h} screenshot pixels; windows {windows}; [x,y] is each element's center"
    )];
    if let Some(nodes) = result.get("nodes").and_then(Value::as_array) {
        for n in nodes {
            lines.push(brief_node(n));
        }
    }
    lines.join("\n")
}

pub(super) fn node_matches_selector(
    node: &Value,
    tag: Option<&str>,
    text: Option<&str>,
    exact: bool,
) -> bool {
    if let Some(t) = tag {
        if node.get("tag").and_then(Value::as_str) != Some(t) {
            return false;
        }
    }
    if let Some(q) = text {
        let candidates = ["text", "value", "description", "contentDescription"]
            .iter()
            .filter_map(|k| node.get(*k).and_then(Value::as_str));
        let hit = if exact {
            candidates.into_iter().any(|c| c == q)
        } else {
            let ql = q.to_lowercase();
            candidates
                .into_iter()
                .any(|c| c.to_lowercase().contains(&ql))
        };
        if !hit {
            return false;
        }
    }
    true
}
