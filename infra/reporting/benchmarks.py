"""Parse Jetpack Microbenchmark & Macrobenchmark JSON outputs, compare against baseline, and emit CI artifacts."""

from __future__ import annotations

import argparse
import json
import os
import shutil
import sys
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Dict, List, Mapping, Optional, Sequence, Tuple

from infra import REPO_ROOT
from infra.reporting.badges import render_svg_badge
from infra.reporting.benchmarks_page import (
    format_macro_metric,
    format_time_ms,
    format_time_ns,
    write_benchmarks_page,
    write_macrobenchmarks_page,
)
from infra.reporting.history import filter_valid_jsonl_lines
from infra.reporting.http_fetch import fetch_text

MAX_REMOTE_BENCHMARK_BYTES = 32 * 1024 * 1024

SCHEMA_VERSION = 1
DEFAULT_INPUT_DIR = "android/benchmarks/micro/build/outputs/connected_android_test_additional_output"
DEFAULT_OUTPUT_DIR = "microbenchmark-results"
DEFAULT_MACRO_INPUT_DIR = "android/benchmarks/macro/build/outputs/connected_android_test_additional_output"
DEFAULT_MACRO_OUTPUT_DIR = "macrobenchmark-results"
DEFAULT_HISTORY_MAX_ENTRIES = 30
BENCHMARK_JSON_GLOB = "*-benchmarkData.json"


def find_benchmark_json_files(search_dir: Path) -> List[Path]:
    """Return sorted Jetpack Benchmark JSON output files under ``search_dir``."""
    if not search_dir.is_dir():
        return []
    return sorted(path for path in search_dir.rglob(BENCHMARK_JSON_GLOB) if path.is_file())


def _is_number(val: Any) -> bool:
    return isinstance(val, (int, float)) and not isinstance(val, bool)


def _metric_summary(raw_metric: Any) -> Optional[Dict[str, float]]:
    if not isinstance(raw_metric, Mapping):
        return None
    minimum = raw_metric.get("minimum")
    median = raw_metric.get("median")
    maximum = raw_metric.get("maximum")
    if not all(_is_number(v) for v in (minimum, median, maximum)):
        return None
    return {
        "min": float(minimum),
        "median": float(median),
        "max": float(maximum),
    }


def _sampled_metric_summary(raw_metric: Any) -> Optional[Dict[str, float]]:
    if not isinstance(raw_metric, Mapping):
        return None
    p50 = raw_metric.get("P50", raw_metric.get("p50"))
    p90 = raw_metric.get("P90", raw_metric.get("p90"))
    p95 = raw_metric.get("P95", raw_metric.get("p95"))
    p99 = raw_metric.get("P99", raw_metric.get("p99"))
    if not all(_is_number(v) for v in (p50, p90, p95, p99)):
        return None
    return {
        "p50": float(p50),
        "p90": float(p90),
        "p95": float(p95),
        "p99": float(p99),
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


def parse_macrobenchmark_file(path: Path) -> Tuple[Dict[str, Any], List[Dict[str, Any]]]:
    """Parse a single Jetpack Macrobenchmark ``*-benchmarkData.json`` file."""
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
            raise ValueError(f"Macrobenchmark entry missing className/name in {path}")

        scalar_metrics: Dict[str, Dict[str, float]] = {}
        raw_metrics = entry.get("metrics")
        if isinstance(raw_metrics, Mapping):
            for metric_key, metric_val in sorted(raw_metrics.items()):
                if not isinstance(metric_key, str):
                    continue
                summary = _metric_summary(metric_val)
                if summary is not None:
                    scalar_metrics[metric_key] = summary

        sampled_metrics: Dict[str, Dict[str, float]] = {}
        raw_sampled = entry.get("sampledMetrics")
        if isinstance(raw_sampled, Mapping):
            for metric_key, metric_val in sorted(raw_sampled.items()):
                if not isinstance(metric_key, str):
                    continue
                summary = _sampled_metric_summary(metric_val)
                if summary is not None:
                    sampled_metrics[metric_key] = summary

        if not scalar_metrics and not sampled_metrics:
            raise ValueError(f"Macrobenchmark {class_name}.{name} missing metrics and sampledMetrics in {path}")

        record: Dict[str, Any] = {
            "id": f"{class_name}.{name}",
            "class_name": class_name,
            "name": name,
        }
        if scalar_metrics:
            record["metrics"] = scalar_metrics
        if sampled_metrics:
            record["sampled_metrics"] = sampled_metrics
        for dst_key, src_key in (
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


def collect_macrobenchmarks(
    search_dir: Path,
    *,
    commit_sha: str = "",
    ref_name: str = "",
    run_url: str = "",
    updated_at: Optional[str] = None,
) -> Tuple[Dict[str, Any], List[Path]]:
    """Collect and normalize all Jetpack Macrobenchmark JSON files under ``search_dir``."""
    files = find_benchmark_json_files(search_dir)
    if not files:
        raise ValueError(f"No {BENCHMARK_JSON_GLOB} files found under {search_dir}")

    device: Dict[str, Any] = {}
    by_id: Dict[str, Dict[str, Any]] = {}
    for file_path in files:
        file_device, entries = parse_macrobenchmark_file(file_path)
        if not device and file_device:
            device = file_device
        for entry in entries:
            by_id[entry["id"]] = entry

    if not by_id:
        raise ValueError(f"Macrobenchmark JSON files under {search_dir} contained zero benchmarks")

    benchmarks = sorted(by_id.values(), key=lambda item: (item["class_name"], item["name"]))
    timestamp = updated_at or datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    report: Dict[str, Any] = {
        "schema_version": SCHEMA_VERSION,
        "kind": "macro",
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


def _format_signed_ms_delta(current: float, baseline: Optional[float]) -> str:
    if baseline is None:
        return "—"
    diff = current - baseline
    sign = "+" if diff >= 0.0 else ""
    return f"{sign}{diff:.1f} ms"


def _short_benchmark_name(entry: Mapping[str, Any]) -> str:
    cls = str(entry.get("class_name", "")).rsplit(".", 1)[-1]
    name = str(entry.get("name", ""))
    return f"{cls}.{name}" if cls else name


def _format_device_line(report: Mapping[str, Any]) -> Optional[str]:
    device = report.get("device")
    if not isinstance(device, Mapping) or not device:
        return None
    parts: List[str] = []
    if device.get("model"):
        parts.append(f"`{device['model']}`")
    if device.get("sdk"):
        parts.append(f"API {device['sdk']}")
    if "cpu_locked" in device:
        parts.append(f"cpuLocked={str(device['cpu_locked']).lower()}")
    if not parts:
        return None
    return "Device: " + " · ".join(parts)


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
                if _is_number(med):
                    baseline_medians[item_id] = float(med)

    has_allocs = any(isinstance(b.get("allocation_count"), Mapping) for b in report.get("benchmarks", ()))
    lines: List[str] = ["### Android Microbenchmarks", ""]

    device_line = _format_device_line(report)
    if device_line:
        lines.append(device_line)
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


def build_macrobenchmark_markdown(
    report: Mapping[str, Any],
    *,
    baseline: Optional[Mapping[str, Any]] = None,
    dashboard_url: str = "",
) -> str:
    """Render a compact Markdown summary of macrobenchmark startup & frame timings."""
    baseline_scalars: Dict[Tuple[str, str], float] = {}
    baseline_sampled: Dict[Tuple[str, str], float] = {}
    if baseline and isinstance(baseline.get("benchmarks"), list):
        for item in baseline["benchmarks"]:
            if not isinstance(item, Mapping):
                continue
            item_id = item.get("id")
            if not isinstance(item_id, str):
                continue
            raw_metrics = item.get("metrics")
            if isinstance(raw_metrics, Mapping):
                for m_name, stat in raw_metrics.items():
                    if isinstance(m_name, str) and isinstance(stat, Mapping) and _is_number(stat.get("median")):
                        baseline_scalars[(item_id, m_name)] = float(stat["median"])
            raw_sampled = item.get("sampled_metrics")
            if isinstance(raw_sampled, Mapping):
                for m_name, stat in raw_sampled.items():
                    if isinstance(m_name, str) and isinstance(stat, Mapping) and _is_number(stat.get("p95")):
                        baseline_sampled[(item_id, m_name)] = float(stat["p95"])

    lines: List[str] = ["### Android Macrobenchmarks", ""]
    device_line = _format_device_line(report)
    if device_line:
        lines.append(device_line)
        lines.append("")

    sampled_rows: List[str] = []
    scalar_rows: List[str] = []
    for entry in report.get("benchmarks", ()):
        short_name = _short_benchmark_name(entry)
        entry_id = str(entry["id"])

        raw_sampled = entry.get("sampled_metrics")
        if isinstance(raw_sampled, Mapping):
            for m_name, stat in sorted(raw_sampled.items()):
                if not isinstance(stat, Mapping):
                    continue
                base_p95 = baseline_sampled.get((entry_id, m_name))
                delta = (
                    _format_signed_ms_delta(float(stat["p95"]), base_p95)
                    if "overrun" in m_name.lower()
                    else _format_delta_pct(float(stat["p95"]), base_p95)
                )
                sampled_rows.append(
                    f"| `{short_name}` | `{m_name}` | {format_time_ms(float(stat['p50']))} | "
                    f"{format_time_ms(float(stat['p90']))} | {format_time_ms(float(stat['p95']))} | "
                    f"{format_time_ms(float(stat['p99']))} | {delta} |"
                )

        raw_metrics = entry.get("metrics")
        if isinstance(raw_metrics, Mapping):
            for m_name, stat in sorted(raw_metrics.items()):
                if not isinstance(stat, Mapping):
                    continue
                delta = _format_delta_pct(float(stat["median"]), baseline_scalars.get((entry_id, m_name)))
                scalar_rows.append(
                    f"| `{short_name}` | `{m_name}` | {format_macro_metric(m_name, float(stat['median']))} | "
                    f"{format_macro_metric(m_name, float(stat['min']))} | "
                    f"{format_macro_metric(m_name, float(stat['max']))} | {delta} |"
                )

    if sampled_rows:
        lines.append("| Benchmark | Metric | P50 | P90 | P95 | P99 | P95 vs main |")
        lines.append("| --- | --- | ---: | ---: | ---: | ---: | ---: |")
        lines.extend(sampled_rows)
        lines.append("")

    if scalar_rows:
        lines.append("| Benchmark | Metric | Median | Min | Max | vs main |")
        lines.append("| --- | --- | ---: | ---: | ---: | ---: |")
        lines.extend(scalar_rows)
        lines.append("")

    if dashboard_url:
        lines.append(f"Dashboard: [Macrobenchmark Dashboard]({dashboard_url})")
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
        if isinstance(alloc, Mapping) and _is_number(alloc.get("median")):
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


def build_macro_history_entry(report: Mapping[str, Any]) -> Dict[str, Any]:
    """Build a compact single-line JSONL record for ``macrobenchmark-history.jsonl``."""
    compact_benchmarks: Dict[str, Dict[str, Any]] = {}
    for entry in report.get("benchmarks", ()):
        item: Dict[str, Any] = {}
        raw_metrics = entry.get("metrics")
        if isinstance(raw_metrics, Mapping) and raw_metrics:
            item["metrics"] = {
                str(k): {
                    "min": float(v["min"]),
                    "median": float(v["median"]),
                    "max": float(v["max"]),
                }
                for k, v in sorted(raw_metrics.items())
                if isinstance(v, Mapping)
            }
        raw_sampled = entry.get("sampled_metrics")
        if isinstance(raw_sampled, Mapping) and raw_sampled:
            item["sampled_metrics"] = {
                str(k): {
                    "p50": float(v["p50"]),
                    "p90": float(v["p90"]),
                    "p95": float(v["p95"]),
                    "p99": float(v["p99"]),
                }
                for k, v in sorted(raw_sampled.items())
                if isinstance(v, Mapping)
            }
        compact_benchmarks[str(entry["id"])] = item
    return {
        "schema_version": SCHEMA_VERSION,
        "kind": "macro",
        "commit": str(report.get("commit") or ""),
        "ref": str(report.get("ref") or ""),
        "run_url": str(report.get("run_url") or ""),
        "updated_at": str(report.get("updated_at") or ""),
        "device": dict(report.get("device") or {}),
        "benchmarks": compact_benchmarks,
    }


def _fetch_remote_text(
    url: str,
    *,
    timeout: int = 15,
    max_bytes: int = MAX_REMOTE_BENCHMARK_BYTES,
) -> Optional[str]:
    return fetch_text(url, max_bytes=max_bytes, timeout=timeout, label="benchmark data")


def fetch_remote_baseline(pages_url: str, *, filename: str = "benchmarks.json") -> Optional[Dict[str, Any]]:
    """Fetch the last published benchmark JSON from GitHub Pages (best-effort)."""
    if not pages_url:
        return None
    url = f"{pages_url.rstrip('/')}/{filename}"
    raw = _fetch_remote_text(url)
    if not raw:
        return None
    try:
        parsed = json.loads(raw)
    except ValueError:
        return None
    return parsed if isinstance(parsed, dict) else None


def fetch_remote_history_lines(
    pages_url: str,
    *,
    max_entries: int = DEFAULT_HISTORY_MAX_ENTRIES,
    filename: str = "benchmark-history.jsonl",
) -> List[str]:
    """Fetch and validate a benchmark history JSONL file from GitHub Pages (best-effort)."""
    if not pages_url or max_entries <= 0:
        return []
    url = f"{pages_url.rstrip('/')}/{filename}"
    raw = _fetch_remote_text(url)
    if not raw:
        return []
    return filter_valid_jsonl_lines(raw, max_entries=max_entries)


def _copy_raw_files(raw_files: Sequence[Path], output_dir: Path) -> None:
    if not raw_files:
        return
    raw_dir = output_dir / "raw"
    raw_dir.mkdir(parents=True, exist_ok=True)
    for idx, src in enumerate(raw_files):
        dst = raw_dir / src.name
        if dst.exists():
            dst = raw_dir / f"{idx}-{src.name}"
        shutil.copy2(src, dst)


def copy_baseline_profiles(
    search_dir: Path,
    output_dir: Path,
    *,
    staged_dir: Optional[Path] = None,
) -> List[Path]:
    """Copy generated or staged ``baseline-prof.txt`` / ``startup-prof.txt`` files into ``baseline-profile/``."""
    profiles: List[Path] = []
    if staged_dir is not None and staged_dir.is_dir():
        profiles = sorted(
            p
            for p in staged_dir.iterdir()
            if p.is_file() and p.stat().st_size > 0 and p.name in ("baseline-prof.txt", "startup-prof.txt")
        )
    if not profiles and search_dir.is_dir():
        profiles = sorted(
            p
            for p in search_dir.rglob("*.txt")
            if p.is_file()
            and p.stat().st_size > 0
            and (
                p.name in ("baseline-prof.txt", "startup-prof.txt")
                or p.name.endswith(("-baseline-prof.txt", "-startup-prof.txt"))
            )
        )
    if not profiles:
        return []
    dest_dir = output_dir / "baseline-profile"
    if dest_dir.is_dir():
        shutil.rmtree(dest_dir)
    dest_dir.mkdir(parents=True, exist_ok=True)
    copied: List[Path] = []
    for src in profiles:
        dst = dest_dir / src.name
        shutil.copy2(src, dst)
        copied.append(dst)
    return copied


def _update_history_lines(
    history_lines: Sequence[str],
    new_entry: Mapping[str, Any],
    *,
    append_history: bool,
    max_history_entries: int,
) -> Tuple[List[str], List[Dict[str, Any]]]:
    lines = list(history_lines)
    if append_history:
        new_line = json.dumps(new_entry, separators=(",", ":"), sort_keys=True)
        if not lines or lines[-1] != new_line:
            lines.append(new_line)
    lines = lines[-max_history_entries:] if max_history_entries > 0 else []
    parsed_history: List[Dict[str, Any]] = []
    for raw_line in lines:
        try:
            item = json.loads(raw_line)
        except ValueError:
            continue
        if isinstance(item, dict):
            parsed_history.append(item)
    return lines, parsed_history


def write_benchmark_outputs(
    report: Mapping[str, Any],
    output_dir: Path,
    *,
    raw_files: Sequence[Path] = (),
    history_lines: Sequence[str] = (),
    append_history: bool = True,
    max_history_entries: int = DEFAULT_HISTORY_MAX_ENTRIES,
) -> None:
    """Write ``benchmarks.json``, ``benchmark-history.jsonl``, HTML dashboard, badge, and raw JSON."""
    output_dir.mkdir(parents=True, exist_ok=True)
    (output_dir / "benchmarks.json").write_text(
        json.dumps(report, indent=2, sort_keys=True) + "\n",
        encoding="utf-8",
    )
    _copy_raw_files(raw_files, output_dir)

    lines, parsed_history = _update_history_lines(
        history_lines,
        build_history_entry(report),
        append_history=append_history,
        max_history_entries=max_history_entries,
    )
    (output_dir / "benchmark-history.jsonl").write_text(
        "\n".join(lines) + ("\n" if lines else ""),
        encoding="utf-8",
    )
    write_benchmarks_page(output_dir / "benchmarks.html", report, parsed_history)

    count = int(report.get("benchmark_count") or len(report.get("benchmarks") or ()))
    badge_value = f"{count} tracked" if count > 0 else "no results"
    badge_color = "#0969da" if count > 0 else "#6e7781"
    (output_dir / "benchmarks.svg").write_text(
        render_svg_badge("benchmarks", badge_value, badge_color),
        encoding="utf-8",
    )


def write_macrobenchmark_outputs(
    report: Mapping[str, Any],
    output_dir: Path,
    *,
    raw_files: Sequence[Path] = (),
    history_lines: Sequence[str] = (),
    append_history: bool = True,
    max_history_entries: int = DEFAULT_HISTORY_MAX_ENTRIES,
) -> None:
    """Write ``macrobenchmarks.json``, ``macrobenchmark-history.jsonl``, HTML dashboard, badge, and raw JSON."""
    output_dir.mkdir(parents=True, exist_ok=True)
    (output_dir / "macrobenchmarks.json").write_text(
        json.dumps(report, indent=2, sort_keys=True) + "\n",
        encoding="utf-8",
    )
    _copy_raw_files(raw_files, output_dir)

    lines, parsed_history = _update_history_lines(
        history_lines,
        build_macro_history_entry(report),
        append_history=append_history,
        max_history_entries=max_history_entries,
    )
    (output_dir / "macrobenchmark-history.jsonl").write_text(
        "\n".join(lines) + ("\n" if lines else ""),
        encoding="utf-8",
    )
    write_macrobenchmarks_page(output_dir / "macrobenchmarks.html", report, parsed_history)

    count = int(report.get("benchmark_count") or len(report.get("benchmarks") or ()))
    badge_value = f"{count} tracked" if count > 0 else "no results"
    badge_color = "#0969da" if count > 0 else "#6e7781"
    (output_dir / "macrobenchmarks.svg").write_text(
        render_svg_badge("macrobenchmarks", badge_value, badge_color),
        encoding="utf-8",
    )


def _resolve_path(raw: str, repo_root: Path) -> Path:
    path = Path(raw)
    return path if path.is_absolute() else repo_root / path


def process_ci_benchmarks(
    env: Optional[Mapping[str, str]] = None,
    *,
    repo_root: Path = REPO_ROOT,
    kind: str = "micro",
) -> int:
    """Collect microbenchmark or macrobenchmark outputs, write CI artifacts/history, and append step summary."""
    if kind not in ("micro", "macro"):
        raise ValueError(f"Unsupported benchmark kind: {kind!r}")

    cfg = dict(os.environ if env is None else env)
    is_macro = kind == "macro"
    default_in = DEFAULT_MACRO_INPUT_DIR if is_macro else DEFAULT_INPUT_DIR
    default_out = DEFAULT_MACRO_OUTPUT_DIR if is_macro else DEFAULT_OUTPUT_DIR
    input_dir = _resolve_path(cfg.get("BENCHMARK_INPUT_DIR") or default_in, repo_root)
    output_dir = _resolve_path(cfg.get("BENCHMARK_OUTPUT_DIR") or default_out, repo_root)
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

    should_fetch_history = cfg.get("BENCHMARK_FETCH_HISTORY") or ""
    if not should_fetch_history:
        should_fetch_history = (
            "true"
            if (gh_ref == "refs/heads/main" and gh_event in ("push", "workflow_dispatch", "schedule"))
            else "false"
        )

    if is_macro:
        report, raw_files = collect_macrobenchmarks(
            input_dir,
            commit_sha=gh_sha,
            ref_name=gh_ref_name,
            run_url=run_url,
        )
        baseline = fetch_remote_baseline(pages_url, filename="macrobenchmarks.json")
        history_lines = (
            fetch_remote_history_lines(
                pages_url,
                max_entries=max_history,
                filename="macrobenchmark-history.jsonl",
            )
            if should_fetch_history == "true"
            else []
        )
        write_macrobenchmark_outputs(
            report,
            output_dir,
            raw_files=raw_files,
            history_lines=history_lines,
            append_history=True,
            max_history_entries=max_history,
        )
        staged_profile_dir = _resolve_path(
            cfg.get("BASELINE_PROFILE_DIR") or "android/app/build/generated/ci-baseline-profile",
            repo_root,
        )
        copy_baseline_profiles(input_dir, output_dir, staged_dir=staged_profile_dir)
        dashboard_url = f"{pages_url.rstrip('/')}/macrobenchmarks.html" if pages_url else ""
        markdown = build_macrobenchmark_markdown(report, baseline=baseline, dashboard_url=dashboard_url)
    else:
        report, raw_files = collect_benchmarks(
            input_dir,
            commit_sha=gh_sha,
            ref_name=gh_ref_name,
            run_url=run_url,
        )
        baseline = fetch_remote_baseline(pages_url)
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
    parser.add_argument(
        "--kind",
        choices=("micro", "macro"),
        default="micro",
        help="Benchmark suite kind to process (default: micro).",
    )
    parser.add_argument("--input-dir", help="Directory containing Jetpack *-benchmarkData.json files.")
    parser.add_argument("--output-dir", help="Output directory for normalized benchmark JSON and history.")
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
        return process_ci_benchmarks(env, kind=args.kind)
    except ValueError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1
