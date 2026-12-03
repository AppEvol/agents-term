"""Render the standalone static HTML CI Test ROI & Bug-Catch dashboard (`test-roi.html`)."""

from __future__ import annotations

import html
from pathlib import Path
from typing import Any, Dict, List, Mapping, Optional

from infra.analytics.metrics import format_duration_ms

MAX_RECENT_EVENTS_RENDERED = 100
MAX_TOP_CATCHERS_RENDERED = 60
MAX_WATCHLIST_RENDERED = 40

PAGE_CSS = (
    ":root{color-scheme:light dark;--bg:#fff;--fg:#1f2328;--muted:#59636e;--border:#d0d7de;"
    "--card:#f6f8fa;--accent:#0969da;--good:#1a7f37;--warn:#9a6700;--bad:#cf222e;--purple:#8250df}"
    "@media(prefers-color-scheme:dark){:root{--bg:#0d1117;--fg:#e6edf3;--muted:#8b949e;"
    "--border:#30363d;--card:#161b22;--accent:#58a6ff;--good:#3fb950;--warn:#d29922;--bad:#f85149;--purple:#d2a8ff}}"
    "*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--fg);"
    "font:15px/1.5 system-ui,-apple-system,Segoe UI,Roboto,sans-serif}"
    "main{max-width:72rem;margin:0 auto;padding:1.25rem}"
    "nav{display:flex;flex-wrap:wrap;gap:.9rem;font-size:.9rem;margin-bottom:.75rem}"
    "a{color:var(--accent);text-decoration:none}a:hover{text-decoration:underline}"
    "h1{margin:.25rem 0 .5rem;font-size:1.6rem}h2{margin:1.5rem 0 .6rem;font-size:1.15rem}"
    ".meta{color:var(--muted);font-size:.9rem;margin:0 0 1rem}"
    ".note{background:var(--card);border:1px solid var(--border);border-radius:8px;"
    "padding:.7rem .9rem;color:var(--muted);font-size:.88rem;margin:0 0 1.25rem}"
    ".kpis{display:grid;grid-template-columns:repeat(auto-fit,minmax(160px,1fr));gap:.75rem;margin-bottom:1.25rem}"
    ".kpi{background:var(--card);border:1px solid var(--border);border-radius:10px;padding:.8rem .95rem}"
    ".kpi-val{font-size:1.45rem;font-weight:700;line-height:1.2}"
    ".kpi-label{font-size:.82rem;color:var(--muted);margin-top:.2rem}"
    ".kpi-sub{font-size:.78rem;color:var(--muted);margin-top:.15rem}"
    ".table-wrap{overflow-x:auto;margin-bottom:1.4rem}"
    "table{width:100%;border-collapse:collapse}th,td{padding:.55rem .65rem;"
    "border-bottom:1px solid var(--border);text-align:left;vertical-align:top}"
    "th.num,td.num{text-align:right;white-space:nowrap}"
    "code{font-family:ui-monospace,SFMono-Regular,Menlo,Consolas,monospace;font-size:.88em;overflow-wrap:anywhere}"
    ".sub{display:block;color:var(--muted);font-size:.82rem;margin-top:.15rem}"
    ".badge{display:inline-block;padding:.12rem .45rem;border-radius:999px;font-size:.76rem;font-weight:600;"
    "white-space:nowrap;border:1px solid transparent}"
    ".b-pr{color:var(--good);border-color:var(--good)}"
    ".b-mq{color:var(--purple);border-color:var(--purple)}"
    ".b-unconf{color:var(--warn);border-color:var(--warn)}"
    ".b-flake{color:var(--muted);border-color:var(--border)}"
    ".b-new{color:var(--accent);border-color:var(--accent);margin-left:.3rem}"
    ".msg{display:block;color:var(--muted);font-size:.8rem;margin-top:.2rem;max-width:34rem;overflow-wrap:anywhere}"
)


def _fmt_date(raw: str) -> str:
    if not raw:
        return "—"
    return raw[:16].replace("T", " ")


def _fmt_minutes_per_catch(val: Optional[float]) -> str:
    if val is None:
        return "—"
    if val < 1.0:
        return f"{val * 60.0:.0f}s"
    if val < 60.0:
        return f"{val:.1f}m"
    return f"{val / 60.0:.1f}h"


def _fmt_verdict(ev: Mapping[str, Any]) -> str:
    cls = str(ev.get("classification") or "")
    is_existing = bool(ev.get("is_existing_test"))
    if cls == "confirmed_pr_catch":
        primary = '<span class="badge b-pr">PR catch</span>'
    elif cls == "merge_queue_catch":
        primary = '<span class="badge b-mq">Merge queue</span>'
    elif cls == "unconfirmed_pr_failure":
        primary = '<span class="badge b-unconf">Unconfirmed</span>'
    elif cls == "rerun_flake":
        primary = '<span class="badge b-flake">Rerun flake</span>'
    else:
        primary = f'<span class="badge b-flake">{html.escape(cls or "unknown")}</span>'
    if cls in ("confirmed_pr_catch", "merge_queue_catch") and not is_existing:
        primary += '<span class="badge b-new">new test</span>'
    return primary


def _fmt_context(ev: Mapping[str, Any], repo_url: str) -> str:
    pr_num = ev.get("pr_number")
    branch = str(ev.get("branch") or "")
    event = str(ev.get("event") or "")
    parts: List[str] = []
    if isinstance(pr_num, int) and pr_num > 0:
        label = f"PR #{pr_num}"
        if repo_url:
            parts.append(f'<a href="{html.escape(repo_url)}/pull/{pr_num}">{label}</a>')
        else:
            parts.append(label)
    elif branch:
        parts.append(f"<code>{html.escape(branch)}</code>")
    if event == "merge_group":
        parts.append('<span class="sub">merge_group</span>')
    elif branch and isinstance(pr_num, int) and pr_num > 0:
        parts.append(f'<span class="sub"><code>{html.escape(branch)}</code></span>')
    return "".join(parts) or "—"


def _fmt_runs(ev: Mapping[str, Any]) -> str:
    fail_sha = str(ev.get("failing_head_sha") or ev.get("failing_merge_sha") or "")[:7]
    fail_url = str(ev.get("failing_run_url") or "")
    fix_sha = str(ev.get("fixing_sha") or "")[:7]
    fix_url = str(ev.get("fixing_run_url") or "")
    fail_runs = int(ev.get("failing_runs") or 1)

    fail_part = (
        f'<a href="{html.escape(fail_url)}"><code>{html.escape(fail_sha or "fail")}</code></a>'
        if fail_url
        else f"<code>{html.escape(fail_sha or '—')}</code>"
    )
    if fail_runs > 1:
        fail_part += f" (&times;{fail_runs})"

    if fix_url or fix_sha:
        fix_part = (
            f'<a href="{html.escape(fix_url)}"><code>{html.escape(fix_sha or "pass")}</code></a>'
            if fix_url
            else f"<code>{html.escape(fix_sha)}</code>"
        )
        return f"{fail_part} → {fix_part}"
    return fail_part


def render_test_roi_html(report: Mapping[str, Any], *, repo_url: str = "") -> str:
    """Render the complete standalone HTML page for ``test-roi.html``."""
    raw_summary = report.get("summary")
    summary: Mapping[str, Any] = raw_summary if isinstance(raw_summary, Mapping) else {}
    suites: List[Dict[str, Any]] = list(report.get("suites") or [])
    top_catchers: List[Dict[str, Any]] = list(report.get("top_catchers") or [])
    watchlist: List[Dict[str, Any]] = list(report.get("low_roi_watchlist") or [])
    recent_events: List[Dict[str, Any]] = list(report.get("recent_events") or [])
    infra_outages: List[Dict[str, Any]] = list(report.get("infra_outages") or [])

    clean_repo = repo_url.rstrip("/")
    updated_at = str(report.get("updated_at") or "")
    oldest_at = str(summary.get("oldest_run_at") or "")
    newest_at = str(summary.get("newest_run_at") or "")
    window_desc = (
        f"Window: {_fmt_date(oldest_at)} → {_fmt_date(newest_at)} UTC"
        if oldest_at and newest_at
        else "No runs ingested yet"
    )

    total_catches = int(summary.get("total_bug_catches") or 0)
    pr_catches = int(summary.get("confirmed_pr_catches") or 0)
    mq_catches = int(summary.get("merge_queue_catches") or 0)
    reg_catches = int(summary.get("regression_catches") or 0)
    new_catches = int(summary.get("new_test_catches") or 0)
    unconfirmed = int(summary.get("unconfirmed_pr_failures") or 0)
    rerun_flakes = int(summary.get("rerun_flakes") or 0)
    outage_events = int(summary.get("infra_outage_events") or 0)
    runs_total = int(summary.get("runs_analyzed") or 0)
    pr_runs = int(summary.get("pr_runs") or 0)
    mq_runs = int(summary.get("merge_group_runs") or 0)
    main_runs = int(summary.get("main_runs") or 0)
    total_dur_ms = int(summary.get("total_test_duration_ms") or 0)

    kpis_html = (
        '<section class="kpis">'
        f'<div class="kpi"><div class="kpi-val">{total_catches}</div>'
        f'<div class="kpi-label">Confirmed bug catches</div>'
        f'<div class="kpi-sub">{pr_catches} PR · {mq_catches} merge queue</div></div>'
        f'<div class="kpi"><div class="kpi-val">{reg_catches}</div>'
        f'<div class="kpi-label">Regression catches</div>'
        f'<div class="kpi-sub">{new_catches} new-test catches · {unconfirmed} unconfirmed</div></div>'
        f'<div class="kpi"><div class="kpi-val">{runs_total}</div>'
        f'<div class="kpi-label">CI runs analyzed</div>'
        f'<div class="kpi-sub">{pr_runs} PR · {mq_runs} MQ · {main_runs} main</div></div>'
        f'<div class="kpi"><div class="kpi-val">{format_duration_ms(total_dur_ms)}</div>'
        f'<div class="kpi-label">Cumulative test time</div>'
        f'<div class="kpi-sub">{rerun_flakes} rerun flakes · {outage_events} suite outages</div></div>'
        "</section>"
    )

    if suites:
        suite_trs = []
        for s in suites:
            suite_trs.append(
                "<tr>"
                f"<td><strong>{html.escape(str(s['suite']))}</strong>"
                f"<span class='sub'>{s['runs']} runs · {s['executions']} test runs</span></td>"
                f"<td class='num'><strong>{s['total_bug_catches']}</strong>"
                f"<span class='sub'>{s['confirmed_pr_catches']} PR · {s['merge_queue_catches']} MQ</span></td>"
                f"<td class='num'>{s['regression_catches']}</td>"
                f"<td class='num'>{s['unconfirmed_pr_failures']}</td>"
                f"<td class='num'>{s['flake_rate_pct']:.2f}%"
                f"<span class='sub'>{s['retry_recoveries']} retry · {s['rerun_flakes']} rerun</span></td>"
                f"<td class='num'>{format_duration_ms(int(s['total_duration_ms']))}"
                f"<span class='sub'>avg {format_duration_ms(int(s['avg_run_duration_ms']))}/run</span></td>"
                f"<td class='num'>{_fmt_minutes_per_catch(s.get('minutes_per_catch'))}</td>"
                "</tr>"
            )
        suites_section = (
            "<h2>Suite ROI Overview</h2>"
            '<div class="table-wrap"><table><thead><tr>'
            "<th>Suite</th><th class='num'>Bug catches</th><th class='num'>Regressions</th>"
            "<th class='num'>Unconfirmed</th><th class='num'>Flake rate</th>"
            "<th class='num'>Test time</th><th class='num'>Time / catch</th>"
            "</tr></thead><tbody>" + "".join(suite_trs) + "</tbody></table></div>"
        )
    else:
        suites_section = "<h2>Suite ROI Overview</h2><p class='meta'>No suite execution data recorded yet.</p>"

    if recent_events:
        ev_trs = []
        for ev in recent_events[:MAX_RECENT_EVENTS_RENDERED]:
            msg = str(ev.get("message") or "")
            msg_html = f'<span class="msg">{html.escape(msg)}</span>' if msg else ""
            ev_trs.append(
                "<tr>"
                f"<td style='white-space:nowrap'>{html.escape(_fmt_date(str(ev.get('failed_at') or '')))}</td>"
                f"<td>{_fmt_context(ev, clean_repo)}</td>"
                f"<td><code>{html.escape(str(ev.get('full_name') or ''))}</code>"
                f"<span class='sub'>{html.escape(str(ev.get('suite') or ''))}</span>{msg_html}</td>"
                f"<td>{_fmt_verdict(ev)}</td>"
                f"<td style='white-space:nowrap'>{_fmt_runs(ev)}</td>"
                "</tr>"
            )
        events_section = (
            "<h2>Recent Bug Catches &amp; PR / Merge-Queue Failures</h2>"
            '<div class="table-wrap"><table><thead><tr>'
            "<th>When (UTC)</th><th>PR / Branch</th><th>Test</th><th>Verdict</th><th>Fail → Fix</th>"
            "</tr></thead><tbody>" + "".join(ev_trs) + "</tbody></table></div>"
        )
    else:
        events_section = (
            "<h2>Recent Bug Catches &amp; PR / Merge-Queue Failures</h2>"
            "<p class='meta'>No unresolved PR or merge-queue test failures recorded yet.</p>"
        )

    if top_catchers:
        top_trs = []
        for row in top_catchers[:MAX_TOP_CATCHERS_RENDERED]:
            top_trs.append(
                "<tr>"
                f"<td><code>{html.escape(str(row['full_name']))}</code>"
                f"<span class='sub'>{html.escape(str(row['suite']))}</span></td>"
                f"<td class='num'><strong>{row['total_bug_catches']}</strong>"
                f"<span class='sub'>{row['confirmed_pr_catches']} PR · {row['merge_queue_catches']} MQ</span></td>"
                f"<td class='num'>{row['regression_catches']}</td>"
                f"<td class='num'>{format_duration_ms(int(row['avg_duration_ms']))}</td>"
                f"<td class='num'>{row['total_flakes']}</td>"
                f"<td style='white-space:nowrap'>{html.escape(_fmt_date(str(row.get('last_catch_at') or '')))}</td>"
                "</tr>"
            )
        top_section = (
            "<h2>Top Bug-Catching Tests</h2>"
            '<div class="table-wrap"><table><thead><tr>'
            "<th>Test</th><th class='num'>Catches</th><th class='num'>Regressions</th>"
            "<th class='num'>Avg time</th><th class='num'>Flakes</th><th>Last catch</th>"
            "</tr></thead><tbody>" + "".join(top_trs) + "</tbody></table></div>"
        )
    else:
        top_section = "<h2>Top Bug-Catching Tests</h2><p class='meta'>No confirmed bug-catching tests recorded yet.</p>"

    if watchlist:
        watch_trs = []
        for row in watchlist[:MAX_WATCHLIST_RENDERED]:
            watch_trs.append(
                "<tr>"
                f"<td><code>{html.escape(str(row['full_name']))}</code>"
                f"<span class='sub'>{html.escape(str(row['suite']))}</span></td>"
                f"<td class='num'>{row['executions']}</td>"
                f"<td class='num'>{format_duration_ms(int(row['total_duration_ms']))}</td>"
                f"<td class='num'>{format_duration_ms(int(row['avg_duration_ms']))}</td>"
                f"<td class='num'>{row['total_flakes']}"
                f"<span class='sub'>{row['retry_recoveries']} retry · {row['rerun_flakes']} rerun</span></td>"
                "</tr>"
            )
        watch_section = (
            "<h2>Zero-Catch Cost &amp; Flake Watchlist</h2>"
            "<p class='meta'>Tests with 0 confirmed catches so far that either spent ≥30s cumulative CI time or flaked ≥2 times (min 5 executions).</p>"
            '<div class="table-wrap"><table><thead><tr>'
            "<th>Test</th><th class='num'>Runs</th><th class='num'>Total CI time</th>"
            "<th class='num'>Avg time</th><th class='num'>Flakes</th>"
            "</tr></thead><tbody>" + "".join(watch_trs) + "</tbody></table></div>"
        )
    else:
        watch_section = ""

    outage_section = ""
    if infra_outages:
        out_trs = []
        for item in infra_outages[:20]:
            url = str(item.get("run_url") or "")
            run_label = f"#{item.get('run_id')}"
            run_cell = f'<a href="{html.escape(url)}">{html.escape(run_label)}</a>' if url else html.escape(run_label)
            out_trs.append(
                "<tr>"
                f"<td style='white-space:nowrap'>{html.escape(_fmt_date(str(item.get('recorded_at') or '')))}</td>"
                f"<td>{html.escape(str(item.get('suite') or ''))}</td>"
                f"<td>{html.escape(str(item.get('event') or ''))}</td>"
                f"<td class='num'>{item.get('unresolved')}/{item.get('executed')}</td>"
                f"<td>{run_cell}</td>"
                "</tr>"
            )
        outage_section = (
            "<h2>Filtered Suite Outages</h2>"
            "<p class='meta'>Runs where ≥50% (and ≥5) tests in a suite failed together — excluded from bug-catch credit.</p>"
            '<div class="table-wrap"><table><thead><tr>'
            "<th>When (UTC)</th><th>Suite</th><th>Event</th><th class='num'>Failed / Executed</th><th>Run</th>"
            "</tr></thead><tbody>" + "".join(out_trs) + "</tbody></table></div>"
        )

    nav = (
        "<nav>"
        "<a href='./'>Allure report</a>"
        "<a href='./flakiness.html'>Flakiness</a>"
        "<strong>Test ROI</strong>"
        "<a href='./benchmarks.html'>Microbenchmarks</a>"
        "<a href='./macrobenchmarks.html'>Macrobenchmarks</a>"
        "<a href='./traces/'>Traces</a>"
        "<a href='./test-roi.json'>JSON</a>"
        "<a href='./bug-catches.jsonl'>JSONL</a>"
        "</nav>"
    )

    return (
        '<!doctype html><html lang="en"><head><meta charset="utf-8">'
        '<meta name="viewport" content="width=device-width, initial-scale=1">'
        "<title>CI Test ROI &amp; Bug Catches</title>"
        f"<style>{PAGE_CSS}</style></head><body><main>"
        f"{nav}"
        "<h1>CI Test ROI &amp; Bug Catches</h1>"
        f"<p class='meta'>{html.escape(window_desc)} · Updated {html.escape(_fmt_date(updated_at))} UTC</p>"
        "<div class='note'>"
        "<strong>How catches are classified:</strong> Only <em>unresolved</em> test failures (still failing after "
        "isolated retries) are counted. A <strong>PR catch</strong> fails on commit A and passes cleanly on a newer "
        "commit B on the same PR (deduplicated per PR/test). A <strong>Merge queue</strong> catch fails in "
        "<code>merge_group</code>. Passing on a rerun of the same commit is downgraded to <strong>Rerun flake</strong>; "
        "mass suite outages (≥50% and ≥5 failures) are excluded from bug-catch credit."
        "</div>"
        f"{kpis_html}"
        f"{suites_section}"
        f"{events_section}"
        f"{top_section}"
        f"{watch_section}"
        f"{outage_section}"
        "</main></body></html>\n"
    )


def write_test_roi_page(output: Path, report: Mapping[str, Any], *, repo_url: str = "") -> None:
    """Write ``test-roi.html`` to ``output``."""
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(render_test_roi_html(report, repo_url=repo_url), encoding="utf-8")
