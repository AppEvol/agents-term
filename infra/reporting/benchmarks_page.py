"""Render standalone static HTML Android microbenchmark and macrobenchmark performance dashboards."""

from __future__ import annotations

import functools
import html
from pathlib import Path
from typing import Any, Callable, Dict, List, Mapping, Optional, Sequence, Tuple

CHART_WIDTH = 640
CHART_HEIGHT = 180
PAD_LEFT = 72
PAD_RIGHT = 18
PAD_TOP = 16
PAD_BOTTOM = 28
NOISE_THRESHOLD_PCT = 5.0
OVERRUN_NOISE_THRESHOLD_MS = 0.5

SHARED_CSS = (
    ":root{color-scheme:light dark;--bg:#fff;--fg:#1f2328;--muted:#59636e;--border:#d0d7de;"
    "--card:#f6f8fa;--accent:#0969da;--accent2:#8250df;--band:rgba(9,105,218,.16);--good:#1a7f37;--bad:#cf222e}"
    "@media(prefers-color-scheme:dark){:root{--bg:#0d1117;--fg:#e6edf3;--muted:#8b949e;"
    "--border:#30363d;--card:#161b22;--accent:#58a6ff;--accent2:#d2a8ff;--band:rgba(88,166,255,.18);"
    "--good:#3fb950;--bad:#f85149}}"
    "*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--fg);"
    "font:15px/1.5 system-ui,-apple-system,Segoe UI,Roboto,sans-serif}"
    "main{max-width:68rem;margin:0 auto;padding:1.25rem}"
    "nav{display:flex;flex-wrap:wrap;gap:.9rem;font-size:.9rem;margin-bottom:.75rem}"
    "a{color:var(--accent);text-decoration:none}a:hover{text-decoration:underline}"
    "h1{margin:.25rem 0 .5rem;font-size:1.6rem}h2{margin:0;font-size:1rem}"
    "h3{margin:1.25rem 0 .5rem;font-size:1.1rem}"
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
    ".line-secondary{stroke:var(--accent2);stroke-width:1.8;stroke-dasharray:5 4;"
    "stroke-linecap:round;stroke-linejoin:round}"
    ".whisker{stroke:var(--accent);stroke-width:2;opacity:.5}.dot{fill:var(--accent)}"
)


def format_time_ns(value_ns: float) -> str:
    """Format a nanosecond duration into a readable unit (ns, µs, ms, or s)."""
    if value_ns < 1_000.0:
        return f"{value_ns:.0f} ns"
    if value_ns < 1_000_000.0:
        return f"{value_ns / 1_000.0:.1f} µs"
    if value_ns < 1_000_000_000.0:
        return f"{value_ns / 1_000_000.0:.2f} ms"
    return f"{value_ns / 1_000_000_000.0:.2f} s"


def format_time_ms(value_ms: float) -> str:
    """Format a millisecond duration (including signed overrun values) into ms or s."""
    abs_val = abs(value_ms)
    if abs_val >= 1_000.0:
        return f"{value_ms / 1_000.0:.2f} s"
    return f"{value_ms:.1f} ms"


def format_macro_metric(metric_name: str, value: float) -> str:
    """Format a macrobenchmark metric according to its unit suffix (Ms, Ns, or count)."""
    if metric_name.endswith("Ms"):
        return format_time_ms(value)
    if metric_name.endswith("Ns"):
        return format_time_ns(value)
    return f"{value:.0f}"


def _is_latency_metric(metric_name: str) -> bool:
    return metric_name.endswith(("Ms", "Ns"))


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


def _format_signed_ms_delta(current: float, previous: Optional[float]) -> Tuple[str, str]:
    if previous is None:
        return "—", "delta-flat"
    diff = current - previous
    sign = "+" if diff >= 0.0 else ""
    label = f"{sign}{diff:.1f} ms"
    if diff <= -OVERRUN_NOISE_THRESHOLD_MS:
        return label, "delta-good"
    if diff >= OVERRUN_NOISE_THRESHOLD_MS:
        return label, "delta-bad"
    return label, "delta-flat"


def _build_meta_items(report: Mapping[str, Any], history_count: int) -> List[str]:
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
    meta_items.append(f"{history_count} retained run(s)")
    return meta_items


def _render_band_svg_chart(
    title: str,
    points: Sequence[Mapping[str, Any]],
    *,
    value_formatter: Callable[[float], str],
    allow_negative: bool = False,
) -> str:
    if not points:
        return "<p class='muted'>No historical samples recorded yet.</p>"

    plot_w = CHART_WIDTH - PAD_LEFT - PAD_RIGHT
    plot_h = CHART_HEIGHT - PAD_TOP - PAD_BOTTOM
    all_vals = [float(p["low"]) for p in points] + [float(p["high"]) for p in points]
    for point in points:
        all_vals.append(float(point["primary"]))
        if point.get("secondary") is not None:
            all_vals.append(float(point["secondary"]))
    y_min = min(all_vals)
    y_max = max(all_vals)
    if y_max <= y_min:
        pad = max(abs(y_max) * 0.15, 1.0)
        y_min = y_min - pad if allow_negative else max(0.0, y_min - pad)
        y_max = y_max + pad
    else:
        margin = (y_max - y_min) * 0.12
        y_min = y_min - margin if allow_negative else max(0.0, y_min - margin)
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
            f"{html.escape(value_formatter(val))}</text>"
        )

    primary_coords = [(x_for(i), y_for(float(p["primary"]))) for i, p in enumerate(points)]
    upper_coords = [(x_for(i), y_for(float(p["high"]))) for i, p in enumerate(points)]
    lower_coords = [(x_for(i), y_for(float(p["low"]))) for i, p in enumerate(points)]
    has_secondary = all(p.get("secondary") is not None for p in points)
    secondary_coords = [(x_for(i), y_for(float(p["secondary"]))) for i, p in enumerate(points)] if has_secondary else []

    band_svg = ""
    line_svg = ""
    secondary_svg = ""
    if len(points) >= 2:
        polygon_pts = " ".join(f"{x:.1f},{y:.1f}" for x, y in [*upper_coords, *reversed(lower_coords)])
        band_svg = f'<polygon points="{polygon_pts}" class="band"/>'
        polyline_pts = " ".join(f"{x:.1f},{y:.1f}" for x, y in primary_coords)
        line_svg = f'<polyline points="{polyline_pts}" fill="none" class="line"/>'
        if secondary_coords:
            sec_pts = " ".join(f"{x:.1f},{y:.1f}" for x, y in secondary_coords)
            secondary_svg = f'<polyline points="{sec_pts}" fill="none" class="line-secondary"/>'
    else:
        x0, y_lo = lower_coords[0]
        _, y_hi = upper_coords[0]
        band_svg = f'<line x1="{x0:.1f}" y1="{y_hi:.1f}" x2="{x0:.1f}" y2="{y_lo:.1f}" class="whisker"/>'

    dots_svg: List[str] = []
    for i, point in enumerate(points):
        cx, cy = primary_coords[i]
        dots_svg.append(
            f'<circle cx="{cx:.1f}" cy="{cy:.1f}" r="3.5" class="dot">'
            f"<title>{html.escape(str(point['tip']))}</title></circle>"
        )

    first_label = str(points[0]["commit"] or "run 1")
    last_label = str(points[-1]["commit"] or f"run {len(points)}")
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
        f'aria-label="{html.escape(title)} trend">'
        f"{''.join(grid_lines)}{band_svg}{secondary_svg}{line_svg}{''.join(dots_svg)}{x_labels}</svg>"
    )


def _extract_series(
    benchmark_id: str,
    history_entries: Sequence[Mapping[str, Any]],
) -> List[Dict[str, Any]]:
    points: List[Dict[str, Any]] = []
    for idx, run in enumerate(history_entries):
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
        alloc_val = float(alloc) if isinstance(alloc, (int, float)) and not isinstance(alloc, bool) else None
        commit = str(run.get("commit") or "")[:7]
        date_str = str(run.get("updated_at") or "").replace("T", " ").replace("Z", " UTC")
        alloc_part = f" | allocs {alloc_val:.0f}" if alloc_val is not None else ""
        label = commit or f"run {idx + 1}"
        tip = (
            f"{label} ({date_str}): median {format_time_ns(float(median))} "
            f"[min {format_time_ns(float(minimum))}, max {format_time_ns(float(maximum))}]{alloc_part}"
        )
        points.append(
            {
                "commit": commit,
                "primary": float(median),
                "low": float(minimum),
                "high": float(maximum),
                "tip": tip,
            }
        )
    return points


def _extract_macro_scalar_series(
    benchmark_id: str,
    metric_name: str,
    history_entries: Sequence[Mapping[str, Any]],
) -> List[Dict[str, Any]]:
    points: List[Dict[str, Any]] = []
    for idx, run in enumerate(history_entries):
        benches = run.get("benchmarks")
        if not isinstance(benches, Mapping):
            continue
        entry = benches.get(benchmark_id)
        if not isinstance(entry, Mapping):
            continue
        metrics = entry.get("metrics")
        if not isinstance(metrics, Mapping):
            continue
        stat = metrics.get(metric_name)
        if not isinstance(stat, Mapping):
            continue
        median = stat.get("median")
        minimum = stat.get("min", median)
        maximum = stat.get("max", median)
        if not all(isinstance(v, (int, float)) and not isinstance(v, bool) for v in (median, minimum, maximum)):
            continue
        commit = str(run.get("commit") or "")[:7]
        date_str = str(run.get("updated_at") or "").replace("T", " ").replace("Z", " UTC")
        label = commit or f"run {idx + 1}"
        tip = (
            f"{label} ({date_str}): median {format_macro_metric(metric_name, float(median))} "
            f"[min {format_macro_metric(metric_name, float(minimum))}, "
            f"max {format_macro_metric(metric_name, float(maximum))}]"
        )
        points.append(
            {
                "commit": commit,
                "primary": float(median),
                "low": float(minimum),
                "high": float(maximum),
                "tip": tip,
            }
        )
    return points


def _extract_macro_sampled_series(
    benchmark_id: str,
    metric_name: str,
    history_entries: Sequence[Mapping[str, Any]],
) -> List[Dict[str, Any]]:
    points: List[Dict[str, Any]] = []
    for idx, run in enumerate(history_entries):
        benches = run.get("benchmarks")
        if not isinstance(benches, Mapping):
            continue
        entry = benches.get(benchmark_id)
        if not isinstance(entry, Mapping):
            continue
        sampled = entry.get("sampled_metrics")
        if not isinstance(sampled, Mapping):
            continue
        stat = sampled.get(metric_name)
        if not isinstance(stat, Mapping):
            continue
        p50 = stat.get("p50")
        p90 = stat.get("p90")
        p95 = stat.get("p95")
        p99 = stat.get("p99")
        if not all(isinstance(v, (int, float)) and not isinstance(v, bool) for v in (p50, p90, p95, p99)):
            continue
        commit = str(run.get("commit") or "")[:7]
        date_str = str(run.get("updated_at") or "").replace("T", " ").replace("Z", " UTC")
        label = commit or f"run {idx + 1}"
        tip = (
            f"{label} ({date_str}): P50 {format_time_ms(float(p50))}, "
            f"P90 {format_time_ms(float(p90))}, P95 {format_time_ms(float(p95))}, "
            f"P99 {format_time_ms(float(p99))}"
        )
        points.append(
            {
                "commit": commit,
                "primary": float(p95),
                "secondary": float(p50),
                "low": float(p50),
                "high": float(p99),
                "tip": tip,
            }
        )
    return points


def render_benchmarks_html(
    report: Mapping[str, Any],
    history_entries: Sequence[Mapping[str, Any]],
) -> str:
    """Render the complete standalone HTML page for ``benchmarks.html``."""
    benchmarks_list = list(report.get("benchmarks") or ())
    has_allocs = any(isinstance(b.get("allocation_count"), Mapping) for b in benchmarks_list)
    meta_items = _build_meta_items(report, len(history_entries))

    table_rows: List[str] = []
    chart_cards: List[str] = []
    for entry in benchmarks_list:
        bench_id = str(entry["id"])
        short_label = _short_name(entry)
        t = entry["time_ns"]
        series = _extract_series(bench_id, history_entries)
        prev_median = float(series[-2]["primary"]) if len(series) >= 2 else None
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
            f"{_render_band_svg_chart(short_label, series, value_formatter=format_time_ns)}"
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

    return (
        '<!doctype html><html lang="en"><head><meta charset="utf-8">'
        '<meta name="viewport" content="width=device-width,initial-scale=1">'
        f"<title>Android Microbenchmark Performance</title><style>{SHARED_CSS}</style></head><body><main>"
        "<nav><a href='./'>Allure report</a><a href='./flakiness.html'>CI flakiness</a>"
        "<a href='./macrobenchmarks.html'>Macrobenchmarks</a>"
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


def render_macrobenchmarks_html(
    report: Mapping[str, Any],
    history_entries: Sequence[Mapping[str, Any]],
) -> str:
    """Render the standalone HTML dashboard for ``macrobenchmarks.html``."""
    benchmarks_list = list(report.get("benchmarks") or ())
    meta_items = _build_meta_items(report, len(history_entries))

    scalar_rows: List[str] = []
    sampled_rows: List[str] = []
    chart_cards: List[str] = []

    for entry in benchmarks_list:
        bench_id = str(entry["id"])
        short_label = _short_name(entry)

        raw_metrics = entry.get("metrics")
        if isinstance(raw_metrics, Mapping):
            for metric_name, stat in sorted(raw_metrics.items()):
                if not isinstance(stat, Mapping):
                    continue
                series = _extract_macro_scalar_series(bench_id, metric_name, history_entries)
                prev_med = float(series[-2]["primary"]) if len(series) >= 2 else None
                delta_text, delta_cls = _format_delta(float(stat["median"]), prev_med)
                if not _is_latency_metric(metric_name):
                    delta_cls = "delta-flat"
                fmt_val = functools.partial(format_macro_metric, metric_name)
                scalar_rows.append(
                    "<tr>"
                    f"<td><code>{html.escape(short_label)}</code></td>"
                    f"<td><code>{html.escape(metric_name)}</code></td>"
                    f"<td class='num'><strong>{html.escape(fmt_val(float(stat['median'])))}</strong></td>"
                    f"<td class='num'>{html.escape(fmt_val(float(stat['min'])))}</td>"
                    f"<td class='num'>{html.escape(fmt_val(float(stat['max'])))}</td>"
                    f"<td class='num {delta_cls}'>{html.escape(delta_text)}</td>"
                    "</tr>"
                )
                card_title = f"{short_label} · {metric_name}"
                card_note = (
                    "1 run recorded so far — trend line appears after the next main run."
                    if len(series) == 1
                    else f"{len(series)} runs · solid line = median, shaded band = min-max"
                )
                chart_cards.append(
                    "<section class='card'>"
                    f"<div class='card-head'><h2><code>{html.escape(card_title)}</code></h2>"
                    f"<span class='pill'>{html.escape(fmt_val(float(stat['median'])))}</span></div>"
                    f"<p class='card-sub'>{html.escape(card_note)}</p>"
                    f"{_render_band_svg_chart(card_title, series, value_formatter=fmt_val)}"
                    "</section>"
                )

        raw_sampled = entry.get("sampled_metrics")
        if isinstance(raw_sampled, Mapping):
            for metric_name, stat in sorted(raw_sampled.items()):
                if not isinstance(stat, Mapping):
                    continue
                series = _extract_macro_sampled_series(bench_id, metric_name, history_entries)
                prev_p95 = float(series[-2]["primary"]) if len(series) >= 2 else None
                is_overrun = "overrun" in metric_name.lower()
                if is_overrun:
                    delta_text, delta_cls = _format_signed_ms_delta(float(stat["p95"]), prev_p95)
                else:
                    delta_text, delta_cls = _format_delta(float(stat["p95"]), prev_p95)
                sampled_rows.append(
                    "<tr>"
                    f"<td><code>{html.escape(short_label)}</code></td>"
                    f"<td><code>{html.escape(metric_name)}</code></td>"
                    f"<td class='num'>{html.escape(format_time_ms(float(stat['p50'])))}</td>"
                    f"<td class='num'>{html.escape(format_time_ms(float(stat['p90'])))}</td>"
                    f"<td class='num'><strong>{html.escape(format_time_ms(float(stat['p95'])))}</strong></td>"
                    f"<td class='num'>{html.escape(format_time_ms(float(stat['p99'])))}</td>"
                    f"<td class='num {delta_cls}'>{html.escape(delta_text)}</td>"
                    "</tr>"
                )
                card_title = f"{short_label} · {metric_name}"
                card_note = (
                    "1 run recorded so far — trend line appears after the next main run."
                    if len(series) == 1
                    else f"{len(series)} runs · solid = P95, dashed = P50, band = P50-P99"
                )
                pill = f"P50 {format_time_ms(float(stat['p50']))} · P95 {format_time_ms(float(stat['p95']))}"
                chart_svg = _render_band_svg_chart(
                    card_title,
                    series,
                    value_formatter=format_time_ms,
                    allow_negative=is_overrun,
                )
                chart_cards.append(
                    "<section class='card'>"
                    f"<div class='card-head'><h2><code>{html.escape(card_title)}</code></h2>"
                    f"<span class='pill'>{html.escape(pill)}</span></div>"
                    f"<p class='card-sub'>{html.escape(card_note)}</p>"
                    f"{chart_svg}"
                    "</section>"
                )

    sections: List[str] = []
    if sampled_rows:
        sections.append(
            "<h3>UI Frame Timing (Scroll, Tab Switching &amp; Streaming)</h3>"
            "<div class='table-wrap'><table><thead><tr>"
            "<th>Benchmark</th><th>Metric</th><th class='num'>P50</th><th class='num'>P90</th>"
            "<th class='num'>P95</th><th class='num'>P99</th><th class='num'>P95 vs prev</th>"
            f"</tr></thead><tbody>{''.join(sampled_rows)}</tbody></table></div>"
        )
    if scalar_rows:
        sections.append(
            "<h3>Startup &amp; Duration Metrics</h3>"
            "<div class='table-wrap'><table><thead><tr>"
            "<th>Benchmark</th><th>Metric</th><th class='num'>Median</th><th class='num'>Min</th>"
            "<th class='num'>Max</th><th class='num'>vs prev</th>"
            f"</tr></thead><tbody>{''.join(scalar_rows)}</tbody></table></div>"
        )
    if not sections:
        sections.append("<p>No macrobenchmark results recorded yet.</p>")

    return (
        '<!doctype html><html lang="en"><head><meta charset="utf-8">'
        '<meta name="viewport" content="width=device-width,initial-scale=1">'
        f"<title>Android Macrobenchmark Performance</title><style>{SHARED_CSS}</style></head><body><main>"
        "<nav><a href='./'>Allure report</a><a href='./flakiness.html'>CI flakiness</a>"
        "<a href='./benchmarks.html'>Microbenchmarks</a>"
        "<a href='./macrobenchmarks.json'>macrobenchmarks.json</a>"
        "<a href='./macrobenchmark-history.jsonl'>macrobenchmark-history.jsonl</a></nav>"
        "<h1>Android Macrobenchmark Performance</h1>"
        f"<p class='meta'>{' · '.join(meta_items)}</p>"
        "<p class='note'>Measured on the GitHub Actions Android emulator with Jetpack Macrobenchmark "
        "(<code>benchmark</code> non-debuggable buildType, <code>suppressErrors=EMULATOR,LOW-BATTERY</code>). "
        "Negative <code>frameOverrunMs</code> values indicate headroom under the 16.6 ms vsync budget; "
        "positive values indicate frame jank. Track P50/P95/P99 trends across runs.</p>"
        f"{''.join(sections)}"
        f"<div class='charts'>{''.join(chart_cards)}</div>"
        "</main></body></html>\n"
    )


def write_benchmarks_page(
    output: Path,
    report: Mapping[str, Any],
    history_entries: Sequence[Mapping[str, Any]],
) -> None:
    """Write the standalone HTML microbenchmark performance dashboard to ``output``."""
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(render_benchmarks_html(report, history_entries), encoding="utf-8")


def write_macrobenchmarks_page(
    output: Path,
    report: Mapping[str, Any],
    history_entries: Sequence[Mapping[str, Any]],
) -> None:
    """Write the standalone HTML macrobenchmark performance dashboard to ``output``."""
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(render_macrobenchmarks_html(report, history_entries), encoding="utf-8")
