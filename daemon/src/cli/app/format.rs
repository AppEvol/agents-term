//! Text output for the phone CLI: JSON printing, the `ui --brief` tree and UI diffs.

use serde_json::Value;
use std::fmt::Write as _;
use std::io::{self, Write};

const SPACES: &str = "                                                                ";

/// Formatting options for `format_ui_brief_with_options`.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct UiFormatOptions {
    pub include_bounds: bool,
    pub flat: bool,
    pub max_depth: Option<usize>,
}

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

/// Collects all UI nodes in pre-order from either hierarchical `roots` or flat `nodes`.
/// Uses an explicit stack so deeply nested trees never overflow the call stack.
pub(crate) fn collect_tree_nodes(result: &Value) -> Vec<&Value> {
    let hint = result
        .get("nodeCount")
        .and_then(Value::as_u64)
        .and_then(|n| usize::try_from(n).ok())
        .unwrap_or(0);
    let mut out = Vec::with_capacity(hint);

    if let Some(roots) = result.get("roots").and_then(Value::as_array) {
        let mut stack: Vec<&Value> = Vec::with_capacity(roots.len().max(16));
        for root in roots.iter().rev() {
            stack.push(root);
        }
        while let Some(node) = stack.pop() {
            out.push(node);
            if let Some(children) = node.get("children").and_then(Value::as_array) {
                for child in children.iter().rev() {
                    stack.push(child);
                }
            }
        }
    } else if let Some(nodes) = result.get("nodes").and_then(Value::as_array) {
        out.extend(nodes.iter());
    }
    out
}

#[cfg(test)]
pub(super) fn format_ui_brief(result: &Value) -> String {
    format_ui_brief_with_options(result, UiFormatOptions::default())
}

pub(crate) fn format_ui_brief_with_options(result: &Value, opts: UiFormatOptions) -> String {
    let node_hint = result
        .get("nodeCount")
        .and_then(Value::as_u64)
        .and_then(|n| usize::try_from(n).ok())
        .unwrap_or(16);
    let mut out = String::with_capacity(node_hint.saturating_mul(72).max(256));

    let has_roots = result.get("roots").and_then(Value::as_array).is_some();
    let render_flat = opts.flat || !has_roots;
    write_header_lines(&mut out, result, render_flat);

    if render_flat {
        render_flat_body(&mut out, result, opts);
    } else if let Some(roots) = result.get("roots").and_then(Value::as_array) {
        render_tree_body(&mut out, result, roots, opts);
    }

    while out.ends_with('\n') {
        out.pop();
    }
    out
}

pub(super) fn format_action_ui_brief(command: &str, resp: &Value, opts: UiFormatOptions) -> String {
    let result = resp.get("result").unwrap_or(resp);
    let mut out = String::with_capacity(512);
    write_action_summary(&mut out, command, result);
    if let Some(ui) = result.get("ui") {
        out.push('\n');
        out.push_str(&format_ui_brief_with_options(ui, opts));
    } else {
        out.push_str("\n(no ui snapshot in response)");
    }
    if let Some(path) = resp.get("screenshot").and_then(Value::as_str) {
        let _ = write!(out, "\n# screenshot: {path}");
    }
    out
}

pub(crate) fn format_ui_diff(command: &str, resp: &Value) -> String {
    let result = resp.get("result").unwrap_or(resp);
    let mut out = String::with_capacity(512);
    write_action_summary(&mut out, command, result);

    if let Some(diff) = result.get("uiDiff") {
        let before_len = out.len();
        write_diff_header_changes(&mut out, diff);
        write_diff_windows(&mut out, diff, "windowsAdded", '+');
        write_diff_windows(&mut out, diff, "windowsRemoved", '-');
        write_diff_mutated(&mut out, diff);
        write_diff_node_list(&mut out, diff, "added", '+');
        write_diff_node_list(&mut out, diff, "removed", '-');

        if out.len() == before_len {
            out.push_str("\n(no UI changes)");
        }
    } else {
        out.push_str("\n(no uiDiff in response)");
    }
    if let Some(path) = resp.get("screenshot").and_then(Value::as_str) {
        let _ = write!(out, "\n# screenshot: {path}");
    }
    out
}

pub(super) fn node_matches_selector(
    node: &Value,
    id: Option<i64>,
    tag: Option<&str>,
    text: Option<&str>,
    exact: bool,
) -> bool {
    if let Some(target_id) = id {
        if node.get("id").and_then(Value::as_i64) != Some(target_id) {
            return false;
        }
    }
    if let Some(t) = tag {
        if node.get("tag").and_then(Value::as_str) != Some(t) {
            return false;
        }
    }
    if let Some(q) = text {
        let candidates = [
            "text",
            "value",
            "description",
            "contentDescription",
            "stateDescription",
        ]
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

fn write_indent(out: &mut String, spaces: usize) {
    let mut rem = spaces;
    while rem > 0 {
        let chunk = rem.min(SPACES.len());
        out.push_str(&SPACES[..chunk]);
        rem -= chunk;
    }
}

fn write_json_quoted(out: &mut String, s: &str) {
    out.push('"');
    for ch in s.chars() {
        match ch {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if (c as u32) < 0x20 => {
                let _ = write!(out, "\\u{:04x}", c as u32);
            }
            c => out.push(c),
        }
    }
    out.push('"');
}

fn write_compact_value(out: &mut String, val: &Value) {
    match val {
        Value::Null => out.push_str("null"),
        Value::Bool(b) => out.push_str(if *b { "true" } else { "false" }),
        Value::Number(n) => {
            let _ = write!(out, "{n}");
        }
        Value::String(s) => write_json_quoted(out, s),
        Value::Array(_) | Value::Object(_) => {
            if let Ok(encoded) = serde_json::to_string(val) {
                out.push_str(&encoded);
            }
        }
    }
}

fn find_window(windows: &[Value], idx: i64) -> Option<&Value> {
    windows
        .iter()
        .find(|w| w.get("index").and_then(Value::as_i64) == Some(idx))
}

fn write_window_ref(out: &mut String, idx: i64, windows: &[Value], include_modal: bool) {
    if let Some(win) = find_window(windows, idx) {
        let typ = win.get("type").and_then(Value::as_str).unwrap_or("unknown");
        let modal = include_modal && win.get("modal").and_then(Value::as_bool) == Some(true);
        if modal {
            let _ = write!(out, "window[{idx}:{typ},modal]");
        } else {
            let _ = write!(out, "window[{idx}:{typ}]");
        }
    } else {
        let _ = write!(out, "window[{idx}]");
    }
}

fn write_header_lines(out: &mut String, result: &Value, flat_mode: bool) {
    write_state_header(out, result);
    write_viewport_header(out, result, flat_mode);
}

fn write_state_header(out: &mut String, result: &Value) {
    let mut meta = String::new();
    if let Some(s) = result
        .get("screen")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
    {
        let _ = write!(meta, " screen={s}");
    }
    if let Some(m) = result
        .get("activeModal")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
    {
        let _ = write!(meta, " modal={m}");
    }
    if let Some(open) = result.get("drawerOpen").and_then(Value::as_bool) {
        let _ = write!(meta, " drawer={}", if open { "open" } else { "closed" });
    }
    if let Some(tab) = result
        .get("selectedTabId")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
    {
        let _ = write!(meta, " tab={tab}");
    }
    if let Some(conn) = result
        .get("connectionState")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
    {
        let _ = write!(meta, " conn={conn}");
    }
    if let Some(ime) = result.get("ime").and_then(Value::as_object) {
        let visible = ime.get("visible").and_then(Value::as_bool).unwrap_or(false);
        if visible {
            let h = ime.get("heightPx").and_then(Value::as_i64).unwrap_or(0);
            if h > 0 {
                let _ = write!(meta, " ime=visible({h}px)");
            } else {
                meta.push_str(" ime=visible");
            }
        } else {
            meta.push_str(" ime=hidden");
        }
    }
    if let Some(focused) = result.get("focusedNodeId").and_then(Value::as_i64) {
        let _ = write!(meta, " focus=@{focused}");
    }
    if !meta.is_empty() {
        out.push('#');
        out.push_str(&meta);
        out.push('\n');
    }
}

fn write_viewport_header(out: &mut String, result: &Value, flat_mode: bool) {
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
        .map(Vec::as_slice)
        .unwrap_or(&[]);

    let _ = write!(out, "# viewport={w}x{h}");
    if let Some(active) = result.get("activeWindow").and_then(Value::as_i64) {
        out.push_str(" active=");
        write_window_ref(out, active, windows, true);
    } else if !windows.is_empty() {
        out.push_str(" windows=");
        for (i, win) in windows.iter().enumerate() {
            if i > 0 {
                out.push_str(", ");
            }
            let idx = win.get("index").and_then(Value::as_i64).unwrap_or(0);
            let typ = win.get("type").and_then(Value::as_str).unwrap_or("unknown");
            let modal = win.get("modal").and_then(Value::as_bool) == Some(true);
            if modal {
                let _ = write!(out, "{idx}:{typ},modal");
            } else {
                let _ = write!(out, "{idx}:{typ}");
            }
        }
    }

    if let Some(obscured) = result
        .get("obscuredWindows")
        .and_then(Value::as_array)
        .filter(|arr| !arr.is_empty())
    {
        out.push_str(" (obscured: ");
        for (i, item) in obscured.iter().enumerate() {
            if i > 0 {
                out.push_str(", ");
            }
            let idx = item.as_i64().unwrap_or(0);
            write_window_ref(out, idx, windows, false);
        }
        out.push_str("; use --all-windows)");
    }

    if flat_mode {
        out.push_str("; [x,y] is center");
    }
    out.push('\n');
}

fn render_tree_body(out: &mut String, result: &Value, roots: &[Value], opts: UiFormatOptions) {
    let windows = result
        .get("windows")
        .and_then(Value::as_array)
        .map(Vec::as_slice)
        .unwrap_or(&[]);

    let mut win_order: Vec<i64> = Vec::new();
    for root in roots {
        let win_idx = root.get("window").and_then(Value::as_i64).unwrap_or(0);
        if !win_order.contains(&win_idx) {
            win_order.push(win_idx);
        }
    }

    let mut stack: Vec<(&Value, usize)> = Vec::with_capacity(roots.len().max(16));
    for win_idx in win_order {
        write_window_heading(out, win_idx, windows);
        stack.clear();
        for root in roots.iter().rev() {
            if root.get("window").and_then(Value::as_i64).unwrap_or(0) == win_idx {
                stack.push((root, 0));
            }
        }
        while let Some((node, depth)) = stack.pop() {
            write_indent(out, (depth + 1) * 2);
            write_node_fields(out, node, opts.include_bounds, false);

            let children = node
                .get("children")
                .and_then(Value::as_array)
                .map(Vec::as_slice)
                .unwrap_or(&[]);
            if !children.is_empty() {
                if opts.max_depth.is_some_and(|limit| depth >= limit) {
                    let _ = write!(out, " (+{} children)", children.len());
                } else {
                    out.push(':');
                    for child in children.iter().rev() {
                        stack.push((child, depth + 1));
                    }
                }
            }
            out.push('\n');
        }
    }
}

fn render_flat_body(out: &mut String, result: &Value, opts: UiFormatOptions) {
    if let Some(roots) = result.get("roots").and_then(Value::as_array) {
        let mut stack: Vec<(&Value, usize)> = Vec::with_capacity(roots.len().max(16));
        for root in roots.iter().rev() {
            stack.push((root, 0));
        }
        while let Some((node, depth)) = stack.pop() {
            write_node_fields(out, node, opts.include_bounds, true);
            out.push('\n');
            if opts.max_depth.is_none_or(|limit| depth < limit) {
                if let Some(children) = node.get("children").and_then(Value::as_array) {
                    for child in children.iter().rev() {
                        stack.push((child, depth + 1));
                    }
                }
            }
        }
    } else if let Some(nodes) = result.get("nodes").and_then(Value::as_array) {
        for node in nodes {
            write_node_fields(out, node, opts.include_bounds, true);
            out.push('\n');
        }
    }
}

fn write_window_heading(out: &mut String, win_idx: i64, windows: &[Value]) {
    let _ = write!(out, "window[{win_idx}]");
    if let Some(win) = find_window(windows, win_idx) {
        if let Some(typ) = win.get("type").and_then(Value::as_str) {
            let _ = write!(out, " {typ}");
        }
        if win.get("modal").and_then(Value::as_bool) == Some(true) {
            out.push_str(" modal");
        }
        if let Some((l, t, r, b)) = extract_bounds(win) {
            let _ = write!(out, " [{l},{t}..{r},{b}]");
        }
    }
    out.push_str(":\n");
}

fn extract_bounds(val: &Value) -> Option<(i64, i64, i64, i64)> {
    if let Some(arr) = val.get("bounds").and_then(Value::as_array) {
        if arr.len() >= 4 {
            return Some((
                arr[0].as_i64()?,
                arr[1].as_i64()?,
                arr[2].as_i64()?,
                arr[3].as_i64()?,
            ));
        }
    } else if let Some(obj) = val.get("bounds").and_then(Value::as_object) {
        return Some((
            obj.get("left").and_then(Value::as_i64)?,
            obj.get("top").and_then(Value::as_i64)?,
            obj.get("right").and_then(Value::as_i64)?,
            obj.get("bottom").and_then(Value::as_i64)?,
        ));
    }
    None
}

fn extract_center(node: &Value) -> (i64, i64) {
    if let Some(arr) = node.get("center").and_then(Value::as_array) {
        let cx = arr.first().and_then(Value::as_i64).unwrap_or(0);
        let cy = arr.get(1).and_then(Value::as_i64).unwrap_or(0);
        return (cx, cy);
    }
    if let Some((l, t, r, b)) = extract_bounds(node) {
        return ((l + r) / 2, (t + b) / 2);
    }
    (0, 0)
}

fn write_node_fields(out: &mut String, node: &Value, include_bounds: bool, flat: bool) {
    let mut need_space = false;
    let sep = |out: &mut String, need: &mut bool| {
        if *need {
            out.push(' ');
        } else {
            *need = true;
        }
    };

    if flat {
        let (cx, cy) = extract_center(node);
        sep(out, &mut need_space);
        let _ = write!(out, "[{cx},{cy}]");
    }

    if let Some(id) = node.get("id").and_then(Value::as_i64) {
        sep(out, &mut need_space);
        let _ = write!(out, "@{id}");
    }

    let kind_raw = node
        .get("kind")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
        .or_else(|| {
            node.get("role")
                .and_then(Value::as_str)
                .filter(|s| !s.is_empty())
        });
    let mut is_heading_kind = false;
    if let Some(kind) = kind_raw {
        sep(out, &mut need_space);
        is_heading_kind = kind.eq_ignore_ascii_case("heading");
        for ch in kind.chars() {
            out.push(ch.to_ascii_lowercase());
        }
    }

    if let Some(tag) = node
        .get("tag")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
    {
        sep(out, &mut need_space);
        let _ = write!(out, "#{tag}");
    }

    if include_bounds {
        if let Some((l, t, r, b)) = extract_bounds(node) {
            sep(out, &mut need_space);
            let _ = write!(out, "[{l},{t}..{r},{b}]");
        }
    }

    write_node_content(out, node, &mut need_space);
    write_node_state(out, node, is_heading_kind, &mut need_space);

    if flat {
        if let Some(win) = node.get("window").and_then(Value::as_i64) {
            if win != 0 {
                sep(out, &mut need_space);
                let _ = write!(out, "window={win}");
            }
        }
    }
}

fn write_node_content(out: &mut String, node: &Value, need_space: &mut bool) {
    let truncated = node.get("truncated").and_then(Value::as_bool) == Some(true);
    let orig_len = node
        .get("originalLength")
        .and_then(Value::as_u64)
        .and_then(|n| usize::try_from(n).ok());
    let mut wrote_trunc = false;

    let mut append_trunc = |out: &mut String, shown: &str| {
        if truncated && !wrote_trunc {
            wrote_trunc = true;
            if let Some(orig) = orig_len {
                let omitted = orig.saturating_sub(shown.chars().count());
                if omitted > 0 {
                    let _ = write!(out, "…[+{omitted}]");
                    return;
                }
            }
            out.push('…');
        }
    };

    if let Some(text) = node.get("text").and_then(Value::as_str) {
        if *need_space {
            out.push(' ');
        } else {
            *need_space = true;
        }
        write_json_quoted(out, text);
        append_trunc(out, text);
    }

    let labeled_fields = [
        ("value", "val"),
        ("description", "desc"),
        ("stateDescription", "state"),
        ("error", "err"),
        ("paneTitle", "pane"),
    ];
    for (json_key, label) in labeled_fields {
        let val = node.get(json_key).and_then(Value::as_str).or_else(|| {
            if json_key == "description" {
                node.get("contentDescription").and_then(Value::as_str)
            } else {
                None
            }
        });
        if let Some(s) = val {
            if *need_space {
                out.push(' ');
            } else {
                *need_space = true;
            }
            let _ = write!(out, "{label}=");
            write_json_quoted(out, s);
            append_trunc(out, s);
        }
    }

    if truncated && !wrote_trunc {
        if *need_space {
            out.push(' ');
        } else {
            *need_space = true;
        }
        if let Some(orig) = orig_len {
            let _ = write!(out, "…[+{orig}]");
        } else {
            out.push('…');
        }
    }
}

fn write_node_state(out: &mut String, node: &Value, is_heading_kind: bool, need_space: &mut bool) {
    let sep = |out: &mut String, need: &mut bool| {
        if *need {
            out.push(' ');
        } else {
            *need = true;
        }
    };

    if let Some(scroll) = node.get("scroll").and_then(Value::as_object) {
        if let Some(y) = scroll.get("y") {
            sep(out, need_space);
            write_scroll_axis(out, "scrollY", y, "up", "down");
        }
        if let Some(x) = scroll.get("x") {
            sep(out, need_space);
            write_scroll_axis(out, "scrollX", x, "left", "right");
        }
    }

    if let Some(col) = node.get("collection").and_then(Value::as_object) {
        let rows = col.get("rows").and_then(Value::as_i64).unwrap_or(0);
        let cols = col.get("cols").and_then(Value::as_i64).unwrap_or(0);
        if rows > 0 && cols > 1 {
            sep(out, need_space);
            let _ = write!(out, "grid={rows}x{cols}");
        } else if rows > 0 {
            sep(out, need_space);
            let _ = write!(out, "items={rows}");
        }
    }

    if let Some(item) = node.get("collectionItem").and_then(Value::as_object) {
        if let (Some(r), Some(c)) = (
            item.get("row").and_then(Value::as_i64),
            item.get("col").and_then(Value::as_i64),
        ) {
            sep(out, need_space);
            let _ = write!(out, "item=({r},{c})");
        }
    }

    if let Some(prog) = node.get("progress").and_then(Value::as_object) {
        if prog.get("indeterminate").and_then(Value::as_bool) == Some(true) {
            sep(out, need_space);
            out.push_str("progress=indeterminate");
        } else if let Some(cur) = prog.get("current").and_then(Value::as_f64) {
            sep(out, need_space);
            if let Some(max) = prog.get("max").and_then(Value::as_f64) {
                let _ = write!(out, "progress={cur}/{max}");
            } else {
                let _ = write!(out, "progress={cur}");
            }
        }
    }

    if let Some(toggle) = node
        .get("toggle")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
    {
        sep(out, need_space);
        let _ = write!(out, "toggle={toggle}");
    }

    if let Some(selected) = node.get("selected").and_then(Value::as_bool) {
        sep(out, need_space);
        let _ = write!(out, "selected={selected}");
    }

    if !is_heading_kind && node.get("heading").and_then(Value::as_bool) == Some(true) {
        sep(out, need_space);
        out.push_str("heading");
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
            sep(out, need_space);
            out.push_str(flag);
        }
    }

    if node.get("enabled").and_then(Value::as_bool) == Some(false) {
        sep(out, need_space);
        out.push_str("disabled");
    }
}

fn write_scroll_axis(
    out: &mut String,
    axis_label: &str,
    axis: &Value,
    prev_dir: &str,
    next_dir: &str,
) {
    let Some(obj) = axis.as_object() else {
        return;
    };
    let val = obj.get("value").and_then(Value::as_f64).unwrap_or(0.0);
    let max = obj.get("max").and_then(Value::as_f64).unwrap_or(0.0);
    let reverse = obj.get("reverse").and_then(Value::as_bool).unwrap_or(false);
    let pct = if max > 0.0 {
        ((val / max).clamp(0.0, 1.0) * 100.0).round() as u32
    } else {
        0
    };
    let _ = write!(out, "{axis_label}={pct}%");
    if max > 0.0 {
        let (can_prev, can_next) = if reverse {
            (val < max - 0.5, val > 0.5)
        } else {
            (val > 0.5, val < max - 0.5)
        };
        match (can_prev, can_next) {
            (true, true) => {
                let _ = write!(out, " (can-scroll-{prev_dir}/{next_dir})");
            }
            (true, false) => {
                let _ = write!(out, " (can-scroll-{prev_dir})");
            }
            (false, true) => {
                let _ = write!(out, " (can-scroll-{next_dir})");
            }
            (false, false) => {}
        }
    }
}

fn write_action_summary(out: &mut String, command: &str, result: &Value) {
    let target = result
        .get("node")
        .or_else(|| result.get("target"))
        .filter(|v| v.is_object());
    let write_target = |out: &mut String, target: &Value| {
        if let Some(id) = target.get("id").and_then(Value::as_i64) {
            let _ = write!(out, " @{id}");
        }
        if let Some(tag) = target
            .get("tag")
            .and_then(Value::as_str)
            .filter(|s| !s.is_empty())
        {
            let _ = write!(out, " #{tag}");
        }
    };

    match command {
        "tap" | "long_press" => {
            out.push_str(if command == "tap" {
                "tapped"
            } else {
                "long-pressed"
            });
            if let Some(t) = target {
                write_target(out, t);
            } else if let (Some(x), Some(y)) = (
                result.get("x").and_then(Value::as_i64),
                result.get("y").and_then(Value::as_i64),
            ) {
                let _ = write!(out, " ({x},{y})");
            }
        }
        "swipe" => {
            out.push_str("swiped");
            let from_to = result
                .get("from")
                .and_then(Value::as_array)
                .zip(result.get("to").and_then(Value::as_array))
                .and_then(|(f, t)| {
                    Some((
                        f.first()?.as_i64()?,
                        f.get(1)?.as_i64()?,
                        t.first()?.as_i64()?,
                        t.get(1)?.as_i64()?,
                    ))
                })
                .or_else(|| {
                    Some((
                        result.get("x1")?.as_i64()?,
                        result.get("y1")?.as_i64()?,
                        result.get("x2")?.as_i64()?,
                        result.get("y2")?.as_i64()?,
                    ))
                });
            if let Some((x1, y1, x2, y2)) = from_to {
                let _ = write!(out, " ({x1},{y1})->({x2},{y2})");
            }
        }
        "scroll" => {
            out.push_str("scrolled");
            if let Some(dir) = result.get("direction").and_then(Value::as_str) {
                let _ = write!(out, " {dir}");
            }
            if let Some(t) = target {
                write_target(out, t);
            }
        }
        "type" => {
            // Never echo typed text for privacy; only summarize the target field.
            out.push_str("typed");
            if let Some(t) = target {
                out.push_str(" into");
                write_target(out, t);
            }
        }
        "key" => {
            out.push_str("key");
            if let Some(k) = result.get("key").and_then(Value::as_str) {
                let _ = write!(out, " {k}");
            }
            if let Some(outcome) = result.get("outcome").and_then(Value::as_str) {
                let _ = write!(out, " -> {outcome}");
            }
        }
        other => out.push_str(other),
    }
}

fn write_diff_header_changes(out: &mut String, diff: &Value) {
    let Some(map) = diff.get("headerChanges").and_then(Value::as_object) else {
        return;
    };
    let mut keys: Vec<&str> = map.keys().map(String::as_str).collect();
    keys.sort_unstable();
    for key in keys {
        if let Some(entry) = map.get(key) {
            let before = entry
                .get("before")
                .or_else(|| entry.get("from"))
                .unwrap_or(&Value::Null);
            let after = entry
                .get("after")
                .or_else(|| entry.get("to"))
                .unwrap_or(&Value::Null);
            let _ = write!(out, "\nheader {key}: ");
            write_compact_value(out, before);
            out.push_str(" -> ");
            write_compact_value(out, after);
        }
    }
}

fn write_diff_windows(out: &mut String, diff: &Value, key: &str, prefix: char) {
    let Some(arr) = diff.get(key).and_then(Value::as_array) else {
        return;
    };
    for win in arr {
        out.push('\n');
        out.push(prefix);
        out.push(' ');
        if let Some(idx) = win.as_i64() {
            let _ = write!(out, "window[{idx}]");
        } else {
            let idx = win.get("index").and_then(Value::as_i64).unwrap_or(0);
            let typ = win.get("type").and_then(Value::as_str).unwrap_or("unknown");
            let modal = win.get("modal").and_then(Value::as_bool) == Some(true);
            let _ = write!(out, "window[{idx}] {typ}");
            if modal {
                out.push_str(" modal");
            }
        }
    }
}

fn write_diff_mutated(out: &mut String, diff: &Value) {
    let Some(arr) = diff.get("mutated").and_then(Value::as_array) else {
        return;
    };
    for item in arr {
        out.push_str("\n~");
        if let Some(id) = item.get("id").and_then(Value::as_i64) {
            let _ = write!(out, " @{id}");
        }
        if let Some(tag) = item
            .get("tag")
            .and_then(Value::as_str)
            .filter(|s| !s.is_empty())
        {
            let _ = write!(out, " #{tag}");
        } else if let Some(kind) = item
            .get("kind")
            .and_then(Value::as_str)
            .filter(|s| !s.is_empty())
        {
            out.push(' ');
            for ch in kind.chars() {
                out.push(ch.to_ascii_lowercase());
            }
        }
        out.push(':');
        if let Some(changes) = item.get("changes").and_then(Value::as_object) {
            let mut keys: Vec<&str> = changes.keys().map(String::as_str).collect();
            keys.sort_unstable();
            for (i, field) in keys.into_iter().enumerate() {
                if let Some(delta) = changes.get(field) {
                    let before = delta
                        .get("before")
                        .or_else(|| delta.get("from"))
                        .unwrap_or(&Value::Null);
                    let after = delta
                        .get("after")
                        .or_else(|| delta.get("to"))
                        .unwrap_or(&Value::Null);
                    if i > 0 {
                        out.push(',');
                    }
                    let _ = write!(out, " {field} ");
                    write_compact_value(out, before);
                    out.push_str(" -> ");
                    write_compact_value(out, after);
                }
            }
        }
    }
}

fn write_diff_node_list(out: &mut String, diff: &Value, key: &str, prefix: char) {
    let Some(arr) = diff.get(key).and_then(Value::as_array) else {
        return;
    };
    for node in arr {
        out.push('\n');
        out.push(prefix);
        out.push(' ');
        write_node_fields(out, node, false, false);
    }
}
