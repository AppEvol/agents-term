"""Render GitHub-Flavored Markdown test summaries from merged Allure results."""

from __future__ import annotations

import re
from pathlib import Path
from typing import Dict, List, Optional, Tuple

from infra.reporting.metrics import collect_metrics, format_duration_ms

_BACKTICK_RUN_RE = re.compile(r"`+")


def _collapse_single_line(value: str) -> str:
    return value.replace("\r\n", " ").replace("\r", " ").replace("\n", " ").strip()


def _escape_md_cell(value: str) -> str:
    return (
        _collapse_single_line(value).replace("|", "\\|").replace("`", "\\`").replace("<", "&lt;").replace(">", "&gt;")
    )


def _format_md_code(value: str) -> str:
    """Format `value` as a single-line GFM inline code span that cannot break out or emit raw HTML."""
    cleaned = _collapse_single_line(value).replace("<", "&lt;").replace(">", "&gt;")
    max_run = max((len(match.group(0)) for match in _BACKTICK_RUN_RE.finditer(cleaned)), default=0)
    fence = "`" * (max_run + 1)
    if cleaned.startswith("`") or cleaned.endswith("`"):
        return f"{fence} {cleaned} {fence}"
    return f"{fence}{cleaned}{fence}"


def build_markdown_summary(
    results_dir: Path,
    *,
    artifact_name: str = "allure-report",
    report_url: str = "",
    dashboard_url: str = "",
) -> Tuple[str, int]:
    """Build a GitHub-Flavored Markdown summary table from merged Allure results."""
    metrics = collect_metrics(results_dir)
    total_count = metrics["total"]
    if total_count == 0:
        lines = [
            "## Allure 3 Test Report",
            "",
            (
                "No test results were collected in this run "
                "(for example, a documentation-only change where test jobs were skipped)."
            ),
            "",
        ]
        return "\n".join(lines), 0

    suites: Dict[str, Dict[str, int]] = metrics["suites"]
    failures: List[Tuple[str, str, str, str]] = metrics["failures"]
    lines = [
        "## Allure 3 Test Report",
        "",
        "| Test Suite | Passed | Failed | Broken | Skipped | Total | Duration |",
        "| --- | ---: | ---: | ---: | ---: | ---: | ---: |",
    ]
    for suite_name in sorted(suites):
        s = suites[suite_name]
        suite_total = s["passed"] + s["failed"] + s["broken"] + s["skipped"]
        lines.append(
            f"| {_escape_md_cell(suite_name)} | {s['passed']} | {s['failed']} | {s['broken']} | "
            f"{s['skipped']} | {suite_total} | {format_duration_ms(s['duration_ms'])} |"
        )
    lines.append(
        f"| **Total** | **{metrics['passed']}** | **{metrics['failed']}** | **{metrics['broken']}** | "
        f"**{metrics['skipped']}** | **{total_count}** | **{metrics['duration_human']}** |"
    )
    lines.append("")

    lines.append(
        f"{metrics['first_passed']} passed first try · {metrics['recovered']} recovered on retry · "
        f"{metrics['unresolved']} unresolved · {metrics['attempts']} executed attempts."
    )
    if metrics["recovered_tests"]:
        lines.extend(["", "### Recovered on Retry", ""])
        lines.extend(f"- {_format_md_code(name)}" for name in metrics["recovered_tests"])
    lines.append("")

    artifact_code = _format_md_code(artifact_name)
    if report_url:
        lines.append(
            f"- Full interactive Allure 3 Awesome report artifact: **{artifact_code}** ([workflow run]({report_url}))"
        )
    else:
        lines.append(f"- Full interactive Allure 3 Awesome report artifact: **{artifact_code}**")

    if dashboard_url:
        lines.append(f"- Hosted `main` Allure 3 Dashboard (GitHub Pages): {dashboard_url}")
        lines.append(f"- [Per-test flakiness history on main]({dashboard_url.rstrip('/')}/flakiness.html)")
        lines.append(f"- [CI Test ROI & bug catches]({dashboard_url.rstrip('/')}/test-roi.html)")

    if failures:
        lines.extend(["", "### Failures & Broken Tests", ""])
        for status, suite_label, name, msg in failures[:30]:
            suffix = f" — {_format_md_code(msg)}" if msg else ""
            lines.append(
                f"- **[{_escape_md_cell(status.upper())}]** "
                f"{_format_md_code(suite_label)} :: {_format_md_code(name)}{suffix}"
            )
        if len(failures) > 30:
            lines.append(f"- ... and {len(failures) - 30} more (see the {artifact_code} HTML report)")

    lines.append("")
    return "\n".join(lines), total_count


def write_summary_outputs(
    markdown: str,
    count: int,
    *,
    step_summary: Optional[Path] = None,
    github_output: Optional[Path] = None,
) -> None:
    """Append rendered summary markdown and result count to GitHub Actions files if configured."""
    if step_summary is not None:
        step_summary.parent.mkdir(parents=True, exist_ok=True)
        with step_summary.open("a", encoding="utf-8") as fh:
            fh.write(markdown)
    if github_output is not None:
        github_output.parent.mkdir(parents=True, exist_ok=True)
        with github_output.open("a", encoding="utf-8") as fh:
            fh.write(f"result_count={count}\n")
