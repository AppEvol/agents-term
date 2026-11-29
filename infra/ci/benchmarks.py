"""Parse Jetpack Microbenchmark JSON outputs, compare against baseline, and emit CI artifacts."""

from __future__ import annotations

import argparse
import json
import os
import shutil
import sys
import urllib.error
import urllib.request
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Dict, List, Mapping, Optional, Sequence, Tuple

from infra import REPO_ROOT
from infra.analytics.badges import render_svg_badge
from infra.analytics.history import filter_valid_jsonl_lines
from infra.reporters.benchmarks_page import format_time_ns, write_benchmarks_page

SCHEMA_VERSION = 1
DEFAULT_INPUT_DIR = "microbenchmark/build/outputs/connected_android_test_additional_output"
DEFAULT_OUTPUT_DIR = "benchmark-results"
DEFAULT_HISTORY_MAX_ENTRIES = 30
BENCHMARK_JSON_GLOB = "*-benchmarkData.json"


def find_benchmark_json_files(search_dir: Path) -> List[Path]:
    """Return sorted Jetpack Microbenchmark JSON output files under ``search_dir``."""
    if not search_dir.is_dir():
        return []
    return sorted(path for path in search_dir.rglob(BENCHMARK_JSON_GLOB) if path.is_file())


def _metric_summary(raw_metric: Any) -> Optional[Dict[str, float]]:
    if not isinstance(raw_metric, Mapping):
        return None
    minimum = raw_metric.get("minimum")
    median = raw_metric.get("median")
    maximum = raw_metric.get("maximum")
    if not all(isinstance(v, (int, float)) and not isinstance(v, bool) for v in (minimum, median, maximum)):
        return None
    return {
        "min": float(minimum),
        "median": float(median),
        "max": float(maximum),
    }


def _extract_device_context(raw_context: Any) -> Dict[str, Any]:
    if not isinstance(raw_context, Mapping):
        return {}
    build = raw_context.get("build")
    build_map = build if isinstance(build, Mapping) else {}
    version = build_map.get("version")
    version_map = version if isinstance(version, Mapping) else {}
    context: Dict[str, Any] = {}
    for key, src_key in (("brand", "brand"), ("device", "device"), ("model", "model"), ("type", "type")):
        val = build_map.get(src_key)
        if isinstance(val, str) and val:
            context[key] = val
    sdk = version_map.get("sdk")
    if isinstance(sdk, int) and not isinstance(sdk, bool):
        context["sdk"] = sdk
    cpu_cores = raw_context.get("cpuCoreCount")
    if isinstance(cpu_cores, int) and not isinstance(cpu_cores, bool):
        context["cpu_core_count"] = cpu_cores
    cpu_locked = raw_context.get("cpuLocked")
    if isinstance(cpu_locked, bool):
        context["cpu_locked"] = cpu_locked
    return context


def parse_benchmark_file(path: Path) -> Tuple[Dict[str, Any], List[Dict[str, Any]]]:
    """Parse a single Jetpack Microbenchmark ``*-benchmarkData.json`` file."""
    data = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(data, Mapping):
        raise ValueError(f"Expected top-level JSON object in {path}")
    device = _extract_device_context(data.get("context"))
    raw_benchmarks = data.get("benchmarks")
    if not isinstance(raw_benchmarks, list):
        raise ValueError(f"Missing 'benchmarks' list in {path}")

    parsed: List[Dict[str, Any]] = []
    for entry in raw_benchmarks:
        if not isinstance(entry, Mapping):
            continue
        name = entry.get("name")
        class_name = entry.get("className")
        if not isinstance(name, str) or not name or not isinstance(class_name, str) or not class_name:
            raise ValueError(f"Benchmark entry missing className/name in {path}")
        metrics = entry.get("metrics")
        metrics_map = metrics if isinstance(metrics, Mapping) else {}
        time_ns = _metric_summary(metrics_map.get("timeNs"))
        if time_ns is None:
            raise ValueError(f"Benchmark {class_name}.{name} missing timeNs metrics in {path}")
        record: Dict[str, Any] = {
            "id": f"{class_name}.{name}",
            "class_name": class_name,
            "name": name,
            "time_ns": time_ns,
        }
        allocs = _metric_summary(metrics_map.get("allocationCount"))
        if allocs is not None:
            record["allocation_count"] = allocs
        for dst_key, src_key in (
            ("warmup_iterations", "warmupIterations"),
            ("repeat_iterations", "repeatIterations"),
            ("total_run_time_ns", "totalRunTimeNs"),
            ("thermal_throttle_sleep_seconds", "thermalThrottleSleepSeconds"),
        ):
            val = entry.get(src_key)
            if isinstance(val, int) and not isinstance(val, bool):
                record[dst_key] = val
        parsed.append(record)
    return device, parsed


def collect_benchmarks(
    search_dir: Path,
    *,
    commit_sha: str = "",
    ref_name: str = "",
    run_url: str = "",
    updated_at: Optional[str] = None,
) -> Tuple[Dict[str, Any], List[Path]]:
    """Collect and normalize all Jetpack Microbenchmark JSON files under ``search_dir``."""
    files = find_benchmark_json_files(search_dir)
    if not files:
        raise ValueError(f"No {BENCHMARK_JSON_GLOB} files found under {search_dir}")

    device: Dict[str, Any] = {}
    by_id: Dict[str, Dict[str, Any]] = {}
    for file_path in files:
        file_device, entries = parse_benchmark_file(file_path)
        if not device and file_device:
            device = file_device
        for entry in entries:
            by_id[entry["id"]] = entry

    if not by_id:
        raise ValueError(f"Benchmark JSON files under {search_dir} contained zero benchmarks")

    benchmarks = sorted(by_id.values(), key=lambda item: (item["class_name"], item["name"]))
    timestamp = updated_at or datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    report: Dict[str, Any] = {
        "schema_version": SCHEMA_VERSION,
        "commit": commit_sha,
        "ref": ref_name,
        "run_url": run_url,
        "updated_at": timestamp,
        "device": device,
        "benchmark_count": len(benchmarks),
        "benchmarks": benchmarks,
    }
    return report, files


def _format_delta_pct(current: float, baseline: Optional[float]) -> str:
    if baseline is None or baseline <= 0.0:
        return "—"
    pct = ((current - baseline) / baseline) * 100.0
    sign = "+" if pct >= 0.0 else ""
    return f"{sign}{pct:.1f}%"


def _short_benchmark_name(entry: Mapping[str, Any]) -> str:
    cls = str(entry.get("class_name", "")).rsplit(".", 1)[-1]
    name = str(entry.get("name", ""))
    return f"{cls}.{name}" if cls else name


def build_benchmark_markdown(
    report: Mapping[str, Any],
    *,
    baseline: Optional[Mapping[str, Any]] = None,
    dashboard_url: str = "",
) -> str:
    """Render a compact Markdown summary table for ``$GITHUB_STEP_SUMMARY``."""
    baseline_medians: Dict[str, float] = {}
    if baseline and isinstance(baseline.get("benchmarks"), list):
        for item in baseline["benchmarks"]:
            if not isinstance(item, Mapping):
                continue
            item_id = item.get("id")
            time_ns = item.get("time_ns")
            if isinstance(item_id, str) and isinstance(time_ns, Mapping):
                med = time_ns.get("median")
                if isinstance(med, (int, float)) and not isinstance(med, bool):
                    baseline_medians[item_id] = float(med)

    has_allocs = any(isinstance(b.get("allocation_count"), Mapping) for b in report.get("benchmarks", ()))
    lines: List[str] = ["### Android Microbenchmarks", ""]

    device = report.get("device")
    if isinstance(device, Mapping) and device:
        parts: List[str] = []
        if device.get("model"):
            parts.append(f"`{device['model']}`")
        if device.get("sdk"):
            parts.append(f"API {device['sdk']}")
        if "cpu_locked" in device:
            parts.append(f"cpuLocked={str(device['cpu_locked']).lower()}")
        if parts:
            lines.append("Device: " + " · ".join(parts))
            lines.append("")

    if has_allocs:
        lines.append("| Benchmark | Median | Min | Max | Allocs | vs main |")
        lines.append("| --- | ---: | ---: | ---: | ---: | ---: |")
    else:
        lines.append("| Benchmark | Median | Min | Max | vs main |")
        lines.append("| --- | ---: | ---: | ---: | ---: |")

    for entry in report.get("benchmarks", ()):
        short_name = _short_benchmark_name(entry)
        t = entry["time_ns"]
        med_str = format_time_ns(t["median"])
        min_str = format_time_ns(t["min"])
        max_str = format_time_ns(t["max"])
        delta_str = _format_delta_pct(t["median"], baseline_medians.get(entry["id"]))
        if has_allocs:
            alloc = entry.get("allocation_count")
            alloc_str = f"{alloc['median']:.0f}" if isinstance(alloc, Mapping) else "—"
            lines.append(f"| `{short_name}` | {med_str} | {min_str} | {max_str} | {alloc_str} | {delta_str} |")
        else:
            lines.append(f"| `{short_name}` | {med_str} | {min_str} | {max_str} | {delta_str} |")

    lines.append("")
    if dashboard_url:
        lines.append(f"Dashboard: [Performance Dashboard]({dashboard_url})")
        lines.append("")
    lines.append("_CI emulator timings are noisy; use trends across runs rather than single-run absolute values._")
    lines.append("")
    return "\n".join(lines)


def build_history_entry(report: Mapping[str, Any]) -> Dict[str, Any]:
    """Build a compact single-line JSONL record for ``benchmark-history.jsonl``."""
    compact_benchmarks: Dict[str, Dict[str, float]] = {}
    for entry in report.get("benchmarks", ()):
        item: Dict[str, float] = {
            "median_ns": float(entry["time_ns"]["median"]),
            "min_ns": float(entry["time_ns"]["min"]),
            "max_ns": float(entry["time_ns"]["max"]),
        }
        alloc = entry.get("allocation_count")
        if isinstance(alloc, Mapping) and isinstance(alloc.get("median"), (int, float)):
            item["allocation_median"] = float(alloc["median"])
        compact_benchmarks[str(entry["id"])] = item
    return {
        "schema_version": SCHEMA_VERSION,
        "commit": str(report.get("commit") or ""),
        "ref": str(report.get("ref") or ""),
        "run_url": str(report.get("run_url") or ""),
        "updated_at": str(report.get("updated_at") or ""),
        "device": dict(report.get("device") or {}),
        "benchmarks": compact_benchmarks,
    }


def _fetch_remote_text(url: str, *, timeout: int = 15) -> Optional[str]:
    try:
        with urllib.request.urlopen(url, timeout=timeout) as resp:
            return resp.read().decode("utf-8", errors="replace")
    except (urllib.error.URLError, OSError, ValueError):
        return None


def fetch_remote_baseline(pages_url: str) -> Optional[Dict[str, Any]]:
    """Fetch the last published ``benchmarks.json`` from GitHub Pages (best-effort)."""
    if not pages_url:
        return None
    url = f"{pages_url.rstrip('/')}/benchmarks.json"
    raw = _fetch_remote_text(url)
    if not raw:
        return None
    try:
        parsed = json.loads(raw)
    except ValueError:
        return None
    return parsed if isinstance(parsed, dict) else None


def fetch_remote_history_lines(pages_url: str, *, max_entries: int = DEFAULT_HISTORY_MAX_ENTRIES) -> List[str]:
    """Fetch and validate ``benchmark-history.jsonl`` from GitHub Pages (best-effort)."""
    if not pages_url or max_entries <= 0:
        return []
    url = f"{pages_url.rstrip('/')}/benchmark-history.jsonl"
    raw = _fetch_remote_text(url)
    if not raw:
        return []
    return filter_valid_jsonl_lines(raw, max_entries=max_entries)


def write_benchmark_outputs(
    report: Mapping[str, Any],
    output_dir: Path,
    *,
    raw_files: Sequence[Path] = (),
    history_lines: Sequence[str] = (),
    append_history: bool = True,
    max_history_entries: int = DEFAULT_HISTORY_MAX_ENTRIES,
) -> None:
    """Write ``benchmarks.json``, ``benchmark-history.jsonl``, and copy raw JSON files."""
    output_dir.mkdir(parents=True, exist_ok=True)
    (output_dir / "benchmarks.json").write_text(
        json.dumps(report, indent=2, sort_keys=True) + "\n",
        encoding="utf-8",
    )

    if raw_files:
        raw_dir = output_dir / "raw"
        raw_dir.mkdir(parents=True, exist_ok=True)
        for idx, src in enumerate(raw_files):
            dst = raw_dir / src.name
            if dst.exists():
                dst = raw_dir / f"{idx}-{src.name}"
            shutil.copy2(src, dst)

    lines = list(history_lines)
    if append_history:
        new_entry = build_history_entry(report)
        new_line = json.dumps(new_entry, separators=(",", ":"), sort_keys=True)
        # Avoid duplicate consecutive entries for the exact same commit and run URL.
        if not lines or lines[-1] != new_line:
            lines.append(new_line)
    lines = lines[-max_history_entries:] if max_history_entries > 0 else []
    (output_dir / "benchmark-history.jsonl").write_text(
        "\n".join(lines) + ("\n" if lines else ""),
        encoding="utf-8",
    )

    parsed_history: List[Dict[str, Any]] = []
    for raw_line in lines:
        try:
            item = json.loads(raw_line)
        except ValueError:
            continue
        if isinstance(item, dict):
            parsed_history.append(item)
    write_benchmarks_page(output_dir / "benchmarks.html", report, parsed_history)

    count = int(report.get("benchmark_count") or len(report.get("benchmarks") or ()))
    badge_value = f"{count} tracked" if count > 0 else "no results"
    badge_color = "#0969da" if count > 0 else "#6e7781"
    (output_dir / "benchmarks.svg").write_text(
        render_svg_badge("benchmarks", badge_value, badge_color),
        encoding="utf-8",
    )


def _resolve_path(raw: str, repo_root: Path) -> Path:
    path = Path(raw)
    return path if path.is_absolute() else repo_root / path


def process_ci_benchmarks(
    env: Optional[Mapping[str, str]] = None,
    *,
    repo_root: Path = REPO_ROOT,
) -> int:
    """Collect microbenchmark outputs, write CI artifacts/history, and append step summary."""
    cfg = dict(os.environ if env is None else env)
    input_dir = _resolve_path(cfg.get("BENCHMARK_INPUT_DIR") or DEFAULT_INPUT_DIR, repo_root)
    output_dir = _resolve_path(cfg.get("BENCHMARK_OUTPUT_DIR") or DEFAULT_OUTPUT_DIR, repo_root)
    pages_url = cfg.get("BENCHMARK_PAGES_URL") or ""
    max_history = int(cfg.get("BENCHMARK_HISTORY_MAX_ENTRIES") or str(DEFAULT_HISTORY_MAX_ENTRIES))

    gh_server = cfg.get("GITHUB_SERVER_URL") or ""
    gh_repo = cfg.get("GITHUB_REPOSITORY") or ""
    gh_run_id = cfg.get("GITHUB_RUN_ID") or ""
    gh_ref = cfg.get("GITHUB_REF") or ""
    gh_ref_name = cfg.get("GITHUB_REF_NAME") or ""
    gh_sha = cfg.get("GITHUB_SHA") or ""
    gh_event = cfg.get("GITHUB_EVENT_NAME") or ""
    step_summary = Path(cfg["GITHUB_STEP_SUMMARY"]) if cfg.get("GITHUB_STEP_SUMMARY") else None
    run_url = f"{gh_server}/{gh_repo}/actions/runs/{gh_run_id}" if (gh_server and gh_repo and gh_run_id) else ""

    report, raw_files = collect_benchmarks(
        input_dir,
        commit_sha=gh_sha,
        ref_name=gh_ref_name,
        run_url=run_url,
    )

    baseline = fetch_remote_baseline(pages_url)
    should_fetch_history = cfg.get("BENCHMARK_FETCH_HISTORY") or ""
    if not should_fetch_history:
        should_fetch_history = (
            "true" if (gh_ref == "refs/heads/main" and gh_event in ("push", "workflow_dispatch")) else "false"
        )
    history_lines = (
        fetch_remote_history_lines(pages_url, max_entries=max_history) if should_fetch_history == "true" else []
    )

    write_benchmark_outputs(
        report,
        output_dir,
        raw_files=raw_files,
        history_lines=history_lines,
        append_history=True,
        max_history_entries=max_history,
    )

    dashboard_url = f"{pages_url.rstrip('/')}/benchmarks.html" if pages_url else ""
    markdown = build_benchmark_markdown(report, baseline=baseline, dashboard_url=dashboard_url)
    sys.stdout.write(markdown)
    if step_summary is not None:
        step_summary.parent.mkdir(parents=True, exist_ok=True)
        with step_summary.open("a", encoding="utf-8") as fh:
            fh.write(markdown)
    return 0


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--input-dir", help="Directory containing Jetpack *-benchmarkData.json files.")
    parser.add_argument("--output-dir", help="Output directory for normalized benchmarks.json and history.")
    parser.add_argument("--pages-url", help="Published GitHub Pages base URL for baseline comparison and history.")
    args = parser.parse_args(list(argv) if argv is not None else None)

    env = dict(os.environ)
    if args.input_dir:
        env["BENCHMARK_INPUT_DIR"] = args.input_dir
    if args.output_dir:
        env["BENCHMARK_OUTPUT_DIR"] = args.output_dir
    if args.pages_url:
        env["BENCHMARK_PAGES_URL"] = args.pages_url
    try:
        return process_ci_benchmarks(env)
    except ValueError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1
