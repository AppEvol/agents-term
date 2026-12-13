//! Benchmark fixtures and runners for extreme-case `agents_term_app_cli` UI tree
//! parsing, traversal, formatting, and diff rendering.

use serde_json::{json, Value};

use crate::cli::app::{
    collect_tree_nodes, format_ui_brief_with_options, format_ui_diff, UiFormatOptions,
};

/// Formatting options exposed to benchmark harnesses.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct BenchUiFormatOptions {
    pub include_bounds: bool,
    pub flat: bool,
    pub max_depth: Option<usize>,
}

/// Builds a huge chat feed snapshot with `num_messages * nodes_per_message` nodes
/// (default full case: 500 messages * 10 nodes = 5,000 nodes).
pub fn build_huge_chat_feed(num_messages: usize, nodes_per_message: usize) -> Value {
    let mut next_id: i64 = 100;
    let mut messages = Vec::with_capacity(num_messages);
    let inner_children = nodes_per_message.saturating_sub(1);

    for m in 0..num_messages {
        let msg_id = next_id;
        next_id += 1;
        let top = (m as i64) * 180;
        let mut children = Vec::with_capacity(inner_children);
        for c in 0..inner_children {
            let cid = next_id;
            next_id += 1;
            let c_top = top + (c as i64) * 18;
            let node = if c == 0 {
                json!({
                    "id": cid,
                    "window": 0,
                    "bounds": [24, c_top, 1056, c_top + 16],
                    "center": [540, c_top + 8],
                    "kind": "Heading",
                    "tag": format!("msg_header_{m}"),
                    "text": format!("Assistant message #{m}"),
                    "heading": true,
                })
            } else if c + 2 >= inner_children {
                json!({
                    "id": cid,
                    "window": 0,
                    "bounds": [24 + (c as i64) * 80, c_top, 96 + (c as i64) * 80, c_top + 16],
                    "center": [60 + (c as i64) * 80, c_top + 8],
                    "kind": "Button",
                    "tag": format!("msg_{m}_action_{c}"),
                    "description": if c + 1 == inner_children { "Copy" } else { "Forward" },
                    "clickable": true,
                })
            } else {
                json!({
                    "id": cid,
                    "window": 0,
                    "bounds": [24, c_top, 1056, c_top + 16],
                    "center": [540, c_top + 8],
                    "kind": "Text",
                    "text": format!("Paragraph {c} of message {m}: checking structural tree formatting throughput and heap allocations."),
                })
            };
            children.push(node);
        }
        messages.push(json!({
            "id": msg_id,
            "window": 0,
            "bounds": [16, top, 1064, top + 176],
            "center": [540, top + 88],
            "kind": "Region",
            "tag": format!("chat_message_{m}"),
            "collectionItem": { "row": m as i64, "col": 0 },
            "children": children,
        }));
    }

    let total_nodes = num_messages * nodes_per_message + 1;
    json!({
        "width": 1080,
        "height": 2400,
        "screen": "workspace",
        "drawerOpen": false,
        "selectedTabId": "tab_bench_chat",
        "connectionState": "CONNECTED",
        "ime": { "visible": false, "heightPx": 0 },
        "activeWindow": 0,
        "nodeCount": total_nodes,
        "windows": [
            { "index": 0, "type": "activity", "bounds": [0, 0, 1080, 2400], "modal": false }
        ],
        "roots": [
            {
                "id": 1,
                "window": 0,
                "bounds": [0, 120, 1080, 2240],
                "center": [540, 1180],
                "kind": "List",
                "tag": "chat_message_list",
                "scrollable": true,
                "scroll": { "y": { "value": 12400.0, "max": 88000.0, "reverse": true } },
                "collection": { "rows": num_messages as i64, "cols": 1 },
                "children": messages,
            }
        ]
    })
}

/// Builds a deeply nested tree of exact `depth` levels containing `total_nodes` nodes.
/// (Default full case: 150 levels deep, 2,000 nodes.)
pub fn build_deeply_nested_tree(depth: usize, total_nodes: usize) -> Value {
    let depth = depth.max(1);
    let total_nodes = total_nodes.max(depth);
    let extra = total_nodes - depth;
    let base_siblings = extra / depth;
    let rem_siblings = extra % depth;

    let mut next_id = total_nodes as i64;
    let mut current: Option<Value> = None;

    for level in (0..depth).rev() {
        let sib_count = base_siblings + usize::from(level < rem_siblings);
        let mut children = Vec::with_capacity(sib_count + usize::from(current.is_some()));
        for s in 0..sib_count {
            let sid = next_id;
            next_id -= 1;
            children.push(json!({
                "id": sid,
                "window": 0,
                "bounds": [level as i64 * 4, s as i64 * 24, 1040, s as i64 * 24 + 22],
                "center": [520, s as i64 * 24 + 11],
                "kind": "Text",
                "text": format!("L{level} leaf {s}"),
            }));
        }
        if let Some(child) = current.take() {
            children.push(child);
        }
        let nid = next_id;
        next_id -= 1;
        let mut node = json!({
            "id": nid,
            "window": 0,
            "bounds": [level as i64 * 4, 0, 1080, 2400],
            "center": [540, 1200],
            "kind": "Region",
            "tag": format!("depth_node_{level}"),
        });
        if !children.is_empty() {
            node["children"] = Value::Array(children);
        }
        current = Some(node);
    }

    json!({
        "width": 1080,
        "height": 2400,
        "screen": "workspace",
        "activeWindow": 0,
        "nodeCount": total_nodes,
        "windows": [
            { "index": 0, "type": "activity", "bounds": [0, 0, 1080, 2400], "modal": false }
        ],
        "roots": current.into_iter().collect::<Vec<_>>(),
    })
}

/// Builds a wide drawer/list tree with `rows * nodes_per_row` nodes
/// (default full case: 2,000 rows * 5 nodes = 10,000 nodes).
pub fn build_wide_drawer_list(rows: usize, nodes_per_row: usize) -> Value {
    let mut next_id: i64 = 10;
    let inner = nodes_per_row.saturating_sub(1);
    let mut row_nodes = Vec::with_capacity(rows);

    for r in 0..rows {
        let rid = next_id;
        next_id += 1;
        let top = (r as i64) * 72;
        let mut children = Vec::with_capacity(inner);
        for c in 0..inner {
            let cid = next_id;
            next_id += 1;
            let node = match c {
                0 => json!({
                    "id": cid,
                    "window": 1,
                    "bounds": [16, top + 8, 420, top + 36],
                    "center": [218, top + 22],
                    "kind": "Text",
                    "text": format!("Session tab #{r}"),
                }),
                1 => json!({
                    "id": cid,
                    "window": 1,
                    "bounds": [16, top + 40, 420, top + 64],
                    "center": [218, top + 52],
                    "kind": "Text",
                    "text": "claude · ~/projects/agents-term",
                    "stateDescription": "idle",
                }),
                _ => json!({
                    "id": cid,
                    "window": 1,
                    "bounds": [430 + (c as i64) * 48, top + 12, 474 + (c as i64) * 48, top + 60],
                    "center": [452 + (c as i64) * 48, top + 36],
                    "kind": "Button",
                    "tag": format!("tab_{r}_btn_{c}"),
                    "description": if c == 2 { "Pin" } else { "Close" },
                    "clickable": true,
                }),
            };
            children.push(node);
        }
        row_nodes.push(json!({
            "id": rid,
            "window": 1,
            "bounds": [0, top, 600, top + 72],
            "center": [300, top + 36],
            "kind": "Region",
            "tag": format!("tab_row_{r}"),
            "selected": r == 0,
            "clickable": true,
            "children": children,
        }));
    }

    let total_nodes = rows * nodes_per_row + 1;
    json!({
        "width": 1080,
        "height": 2400,
        "screen": "workspace",
        "drawerOpen": true,
        "activeWindow": 1,
        "obscuredWindows": [0],
        "nodeCount": total_nodes,
        "windows": [
            { "index": 0, "type": "activity", "bounds": [0, 0, 1080, 2400], "modal": false },
            { "index": 1, "type": "dialog", "bounds": [0, 0, 620, 2400], "modal": true }
        ],
        "roots": [
            {
                "id": 2,
                "window": 1,
                "bounds": [0, 0, 620, 2400],
                "center": [310, 1200],
                "kind": "List",
                "tag": "workspace_drawer",
                "scrollable": true,
                "scroll": { "y": { "value": 0.0, "max": 144000.0, "reverse": false } },
                "children": row_nodes,
            }
        ]
    })
}

/// Builds a large post-action response containing `uiDiff` with `added`, `removed`, and `mutated`
/// counts (default full case: 500 + 500 + 500).
pub fn build_large_ui_diff_response(added: usize, removed: usize, mutated: usize) -> Value {
    let added_nodes: Vec<Value> = (0..added)
        .map(|i| {
            json!({
                "id": 10_000 + i as i64,
                "window": 0,
                "kind": "Text",
                "tag": format!("added_row_{i}"),
                "text": format!("Added streaming item #{i} with concise status text"),
                "clickable": i % 3 == 0,
            })
        })
        .collect();

    let removed_nodes: Vec<Value> = (0..removed)
        .map(|i| {
            json!({
                "id": 20_000 + i as i64,
                "window": 0,
                "kind": "Text",
                "tag": format!("removed_row_{i}"),
                "text": format!("Evicted old item #{i}"),
            })
        })
        .collect();

    let mutated_nodes: Vec<Value> = (0..mutated)
        .map(|i| {
            json!({
                "id": 30_000 + i as i64,
                "window": 0,
                "tag": format!("mutated_item_{i}"),
                "changes": {
                    "selected": { "before": false, "after": true },
                    "text": { "before": format!("Pending {i}"), "after": format!("Complete {i}") },
                }
            })
        })
        .collect();

    json!({
        "ok": true,
        "command": "tap",
        "result": {
            "node": { "id": 124, "tag": "agent_option_shell" },
            "uiDiff": {
                "changed": true,
                "headerChanges": {
                    "activeModal": { "before": "new_tab", "after": null },
                    "focusedNodeId": { "before": 131, "after": 42 }
                },
                "windowsAdded": [],
                "windowsRemoved": [
                    { "index": 1, "type": "dialog", "bounds": [0, 420, 1080, 2400], "modal": true }
                ],
                "added": added_nodes,
                "removed": removed_nodes,
                "mutated": mutated_nodes,
            }
        }
    })
}

pub fn bench_parse_json(raw: &str) -> Value {
    serde_json::from_str(raw).unwrap()
}

pub fn bench_format_ui_brief(result: &Value, opts: BenchUiFormatOptions) -> String {
    format_ui_brief_with_options(
        result,
        UiFormatOptions {
            include_bounds: opts.include_bounds,
            flat: opts.flat,
            max_depth: opts.max_depth,
        },
    )
}

pub fn bench_collect_tree_nodes(result: &Value) -> usize {
    collect_tree_nodes(result).len()
}

pub fn bench_format_ui_diff(command: &str, resp: &Value) -> String {
    format_ui_diff(command, resp)
}
