"""Render the standalone static HTML Android microbenchmark performance dashboard."""

from __future__ import annotations

import html
from pathlib import Path
from typing import Any, Dict, List, Mapping, Optional, Sequence, Tuple

CHART_WIDTH = 640
CHART_HEIGHT = 180
PAD_LEFT = 72
PAD_RIGHT = 18
PAD_TOP = 16
PAD_BOTTOM = 28
NOISE_THRESHOLD_PCT = 5.0


def format_time_ns(value_ns: float) -> str:
    """Format a nanosecond duration into a readable unit (ns, µs, ms, or s)."""
    if value_ns < 1_000.0:
        return f"{value_ns:.0f} ns"
    if value_ns < 1_000_000.0:
        return f"{value_ns / 1_000.0:.1f} µs"
    if value_ns < 1_000_000_000.0:
        return f"{value_ns / 1_000_000.0:.2f} ms"
    return f"{value_ns / 1_000_000_000.0:.2f} s"


def _short_name(entry: Mapping[str, Any]) -> str:
    cls = str(entry.get("class_name", "")).rsplit(".", 1)[-1]
    name = str(entry.get("name", ""))
    return f"{cls}.{name}" if cls else name


def _format_delta(current: float, previous: Optional[float]) -> Tuple[str, str]:
    if previous is None or previous <= 0.0:
        return "—", "delta-flat"
    pct = ((current - previous) / previous) * 100.0
    sign = "+" if pct >= 0.0 else ""
    label = f"{sign}{pct:.1f}%"
    if pct <= -NOISE_THRESHOLD_PCT:
        return label, "delta-good"
    if pct >= NOISE_THRESHOLD_PCT:
        return label, "delta-bad"
    return label, "delta-flat"


def _extract_series(
    benchmark_id: str,
    history_entries: Sequence[Mapping[str, Any]],
) -> List[Dict[str, Any]]:
    points: List[Dict[str, Any]] = []
    for run in history_entries:
        benches = run.get("benchmarks")
        if not isinstance(benches, Mapping):
            continue
        metrics = benches.get(benchmark_id)
        if not isinstance(metrics, Mapping):
            continue
        median = metrics.get("median_ns")
        minimum = metrics.get("min_ns", median)
        maximum = metrics.get("max_ns", median)
        if not all(isinstance(v, (int, float)) and not isinstance(v, bool) for v in (median, minimum, maximum)):
            continue
        alloc = metrics.get("allocation_median")
        points.append(
            {
                "commit": str(run.get("commit") or "")[:7],
                "updated_at": str(run.get("updated_at") or ""),
                "run_url": str(run.get("run_url") or ""),
                "median_ns": float(median),
                "min_ns": float(minimum),
                "max_ns": float(maximum),
                "allocation_median": (
                    float(alloc) if isinstance(alloc, (int, float)) and not isinstance(alloc, bool) else None
                ),
            }
        )
    return points


def _render_svg_chart(title: str, points: Sequence[Mapping[str, Any]]) -> str:
    if not points:
        return "<p class='muted'>No historical samples recorded yet.</p>"

    plot_w = CHART_WIDTH - PAD_LEFT - PAD_RIGHT
    plot_h = CHART_HEIGHT - PAD_TOP - PAD_BOTTOM
    all_vals = [float(p["min_ns"]) for p in points] + [float(p["max_ns"]) for p in points]
    y_min = min(all_vals)
    y_max = max(all_vals)
    if y_max <= y_min:
        pad = max(y_max * 0.15, 1.0)
        y_min = max(0.0, y_min - pad)
        y_max = y_max + pad
    else:
        margin = (y_max - y_min) * 0.12
        y_min = max(0.0, y_min - margin)
        y_max = y_max + margin

    def x_for(idx: int) -> float:
        if len(points) == 1:
            return PAD_LEFT + plot_w / 2.0
        return PAD_LEFT + (idx / float(len(points) - 1)) * plot_w

    def y_for(val: float) -> float:
        ratio = (val - y_min) / (y_max - y_min)
        return PAD_TOP + (1.0 - ratio) * plot_h

    grid_lines: List[str] = []
    for tick_idx in range(3):
        frac = tick_idx / 2.0
        val = y_min + frac * (y_max - y_min)
        y = y_for(val)
        grid_lines.append(
            f'<line x1="{PAD_LEFT}" y1="{y:.1f}" x2="{CHART_WIDTH - PAD_RIGHT}" y2="{y:.1f}" class="grid"/>'
            f'<text x="{PAD_LEFT - 8}" y="{y + 4:.1f}" text-anchor="end" class="axis">'
            f"{html.escape(format_time_ns(val))}</text>"
        )

    median_coords = [(x_for(i), y_for(float(p["median_ns"]))) for i, p in enumerate(points)]
    upper_coords = [(x_for(i), y_for(float(p["max_ns"]))) for i, p in enumerate(points)]
    lower_coords = [(x_for(i), y_for(float(p["min_ns"]))) for i, p in enumerate(points)]

    band_svg = ""
    line_svg = ""
    if len(points) >= 2:
        polygon_pts = " ".join(f"{x:.1f},{y:.1f}" for x, y in [*upper_coords, *reversed(lower_coords)])
        band_svg = f'<polygon points="{polygon_pts}" class="band"/>'
        polyline_pts = " ".join(f"{x:.1f},{y:.1f}" for x, y in median_coords)
        line_svg = f'<polyline points="{polyline_pts}" fill="none" class="line"/>'
    else:
        x0, y_lo = lower_coords[0]
        _, y_hi = upper_coords[0]
        band_svg = f'<line x1="{x0:.1f}" y1="{y_hi:.1f}" x2="{x0:.1f}" y2="{y_lo:.1f}" class="whisker"/>'

    dots_svg: List[str] = []
    for i, point in enumerate(points):
        cx, cy = median_coords[i]
        commit = point["commit"] or f"run {i + 1}"
        date_str = str(point["updated_at"]).replace("T", " ").replace("Z", " UTC")
        alloc = point["allocation_median"]
        alloc_part = f" | allocs {alloc:.0f}" if alloc is not None else ""
        tip = (
            f"{commit} ({date_str}): median {format_time_ns(float(point['median_ns']))} "
            f"[min {format_time_ns(float(point['min_ns']))}, max {format_time_ns(float(point['max_ns']))}]"
            f"{alloc_part}"
        )
        dots_svg.append(
            f'<circle cx="{cx:.1f}" cy="{cy:.1f}" r="3.5" class="dot"><title>{html.escape(tip)}</title></circle>'
        )

    first_label = points[0]["commit"] or "run 1"
    last_label = points[-1]["commit"] or f"run {len(points)}"
    x_labels = (
        f'<text x="{PAD_LEFT}" y="{CHART_HEIGHT - 6}" text-anchor="start" class="axis">'
        f"{html.escape(first_label)}</text>"
        if len(points) == 1
        else (
            f'<text x="{PAD_LEFT}" y="{CHART_HEIGHT - 6}" text-anchor="start" class="axis">'
            f"{html.escape(first_label)}</text>"
            f'<text x="{CHART_WIDTH - PAD_RIGHT}" y="{CHART_HEIGHT - 6}" text-anchor="end" class="axis">'
            f"{html.escape(last_label)}</text>"
        )
    )

    return (
        f'<svg viewBox="0 0 {CHART_WIDTH} {CHART_HEIGHT}" class="chart" role="img" '
        f'aria-label="{html.escape(title)} median latency trend">'
        f"{''.join(grid_lines)}{band_svg}{line_svg}{''.join(dots_svg)}{x_labels}</svg>"
    )


def render_benchmarks_html(
    report: Mapping[str, Any],
    history_entries: Sequence[Mapping[str, Any]],
) -> str:
    """Render the complete standalone HTML page for ``benchmarks.html``."""
    benchmarks_list = list(report.get("benchmarks") or ())
    has_allocs = any(isinstance(b.get("allocation_count"), Mapping) for b in benchmarks_list)

    raw_device = report.get("device")
    device: Mapping[str, Any] = raw_device if isinstance(raw_device, Mapping) else {}
    device_parts: List[str] = []
    if device.get("model"):
        device_parts.append(f"<code>{html.escape(str(device['model']))}</code>")
    if device.get("sdk"):
        device_parts.append(f"API {html.escape(str(device['sdk']))}")
    if "cpu_locked" in device:
        device_parts.append(f"cpuLocked={str(device['cpu_locked']).lower()}")

    commit = str(report.get("commit") or "")
    run_url = str(report.get("run_url") or "")
    updated_at = str(report.get("updated_at") or "")
    meta_items: List[str] = []
    if commit:
        short_sha = html.escape(commit[:7])
        if run_url:
            meta_items.append(f'Commit <a href="{html.escape(run_url)}"><code>{short_sha}</code></a>')
        else:
            meta_items.append(f"Commit <code>{short_sha}</code>")
    if updated_at:
        meta_items.append(f"Updated {html.escape(updated_at)}")
    if device_parts:
        meta_items.append("Device " + " · ".join(device_parts))
    meta_items.append(f"{len(history_entries)} retained run(s)")

    table_rows: List[str] = []
    chart_cards: List[str] = []
    for entry in benchmarks_list:
        bench_id = str(entry["id"])
        short_label = _short_name(entry)
        t = entry["time_ns"]
        series = _extract_series(bench_id, history_entries)
        prev_median = float(series[-2]["median_ns"]) if len(series) >= 2 else None
        delta_text, delta_cls = _format_delta(float(t["median"]), prev_median)

        alloc_cell = ""
        alloc_badge = ""
        if has_allocs:
            alloc = entry.get("allocation_count")
            alloc_str = f"{alloc['median']:.0f}" if isinstance(alloc, Mapping) else "—"
            alloc_cell = f"<td class='num'>{html.escape(alloc_str)}</td>"
            if isinstance(alloc, Mapping):
                alloc_badge = f" · {alloc['median']:.0f} allocs"

        table_rows.append(
            "<tr>"
            f"<td><code>{html.escape(short_label)}</code></td>"
            f"<td class='num'><strong>{html.escape(format_time_ns(float(t['median'])))}</strong></td>"
            f"<td class='num'>{html.escape(format_time_ns(float(t['min'])))}</td>"
            f"<td class='num'>{html.escape(format_time_ns(float(t['max'])))}</td>"
            f"{alloc_cell}"
            f"<td class='num {delta_cls}'>{html.escape(delta_text)}</td>"
            "</tr>"
        )

        card_note = (
            "1 run recorded so far — trend line appears after the next main run."
            if len(series) == 1
            else f"{len(series)} runs · shaded band shows min-max range"
        )
        chart_cards.append(
            "<section class='card'>"
            f"<div class='card-head'><h2><code>{html.escape(short_label)}</code></h2>"
            f"<span class='pill'>{html.escape(format_time_ns(float(t['median'])))}"
            f"{html.escape(alloc_badge)}</span></div>"
            f"<p class='card-sub'>{html.escape(card_note)}</p>"
            f"{_render_svg_chart(short_label, series)}"
            "</section>"
        )

    alloc_header = "<th class='num'>Allocs</th>" if has_allocs else ""
    table_html = (
        "<div class='table-wrap'><table><thead><tr>"
        "<th>Benchmark</th><th class='num'>Median</th><th class='num'>Min</th>"
        f"<th class='num'>Max</th>{alloc_header}<th class='num'>vs prev</th>"
        f"</tr></thead><tbody>{''.join(table_rows)}</tbody></table></div>"
        if table_rows
        else "<p>No benchmark results recorded yet.</p>"
    )

    css = (
        ":root{color-scheme:light dark;--bg:#fff;--fg:#1f2328;--muted:#59636e;--border:#d0d7de;"
        "--card:#f6f8fa;--accent:#0969da;--band:rgba(9,105,218,.16);--good:#1a7f37;--bad:#cf222e}"
        "@media(prefers-color-scheme:dark){:root{--bg:#0d1117;--fg:#e6edf3;--muted:#8b949e;"
        "--border:#30363d;--card:#161b22;--accent:#58a6ff;--band:rgba(88,166,255,.18);"
        "--good:#3fb950;--bad:#f85149}}"
        "*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--fg);"
        "font:15px/1.5 system-ui,-apple-system,Segoe UI,Roboto,sans-serif}"
        "main{max-width:68rem;margin:0 auto;padding:1.25rem}"
        "nav{display:flex;flex-wrap:wrap;gap:.9rem;font-size:.9rem;margin-bottom:.75rem}"
        "a{color:var(--accent);text-decoration:none}a:hover{text-decoration:underline}"
        "h1{margin:.25rem 0 .5rem;font-size:1.6rem}h2{margin:0;font-size:1rem}"
        ".meta{color:var(--muted);font-size:.9rem;margin:0 0 1rem}"
        ".note{background:var(--card);border:1px solid var(--border);border-radius:8px;"
        "padding:.65rem .85rem;color:var(--muted);font-size:.88rem;margin:0 0 1.25rem}"
        ".table-wrap{overflow-x:auto;margin-bottom:1.5rem}"
        "table{width:100%;border-collapse:collapse}th,td{padding:.55rem .65rem;"
        "border-bottom:1px solid var(--border);text-align:left}th.num,td.num{text-align:right;white-space:nowrap}"
        "code{font-family:ui-monospace,SFMono-Regular,Menlo,Consolas,monospace;font-size:.9em;overflow-wrap:anywhere}"
        ".delta-good{color:var(--good);font-weight:600}.delta-bad{color:var(--bad);font-weight:600}"
        ".delta-flat{color:var(--muted)}"
        ".charts{display:grid;grid-template-columns:repeat(auto-fit,minmax(300px,1fr));gap:1rem}"
        ".card{background:var(--card);border:1px solid var(--border);border-radius:10px;padding:.9rem}"
        ".card-head{display:flex;justify-content:space-between;align-items:baseline;gap:.5rem;flex-wrap:wrap}"
        ".pill{font-size:.85rem;font-weight:600;color:var(--accent)}"
        ".card-sub,.muted{color:var(--muted);font-size:.82rem;margin:.25rem 0 .6rem}"
        ".chart{width:100%;height:auto;display:block}"
        ".grid{stroke:var(--border);stroke-width:1;stroke-dasharray:3 3}"
        ".axis{fill:var(--muted);font-size:11px;font-family:ui-monospace,SFMono-Regular,Menlo,monospace}"
        ".band{fill:var(--band)}.line{stroke:var(--accent);stroke-width:2.2;stroke-linecap:round;stroke-linejoin:round}"
        ".whisker{stroke:var(--accent);stroke-width:2;opacity:.5}.dot{fill:var(--accent)}"
    )

    return (
        '<!doctype html><html lang="en"><head><meta charset="utf-8">'
        '<meta name="viewport" content="width=device-width,initial-scale=1">'
        f"<title>Android Microbenchmark Performance</title><style>{css}</style></head><body><main>"
        "<nav><a href='./'>Allure report</a><a href='./flakiness.html'>CI flakiness</a>"
        "<a href='./benchmarks.json'>benchmarks.json</a>"
        "<a href='./benchmark-history.jsonl'>benchmark-history.jsonl</a></nav>"
        "<h1>Android Microbenchmark Performance</h1>"
        f"<p class='meta'>{' · '.join(meta_items)}</p>"
        "<p class='note'>Measured on the GitHub Actions Android emulator with Jetpack Microbenchmark "
        "(<code>suppressErrors=EMULATOR</code>). Emulator timings are noisier than a clock-locked physical phone; "
        "use multi-run trends and allocation counts rather than single-run absolute numbers.</p>"
        f"{table_html}"
        f"<div class='charts'>{''.join(chart_cards)}</div>"
        "</main></body></html>\n"
    )


def write_benchmarks_page(
    output: Path,
    report: Mapping[str, Any],
    history_entries: Sequence[Mapping[str, Any]],
) -> None:
    """Write the standalone HTML performance dashboard to ``output``."""
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(render_benchmarks_html(report, history_entries), encoding="utf-8")
