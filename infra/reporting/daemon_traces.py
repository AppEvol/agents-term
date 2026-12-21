"""Stage daemon and Android app Perfetto traces for GitHub Pages, with one-click Perfetto UI links.

CI jobs upload Perfetto traces as ``daemon-traces-<suite>`` and ``app-traces-<suite>`` artifacts.
Artifacts need a GitHub sign-in and arrive zipped, so the Perfetto UI cannot open them from a link.
GitHub Pages serves plain files that any site may fetch, which is what ``ui.perfetto.dev/#!/?url=``
needs. This module copies the traces into the Pages bundle (selecting the final iteration per
macrobenchmark and gzip-compressing Android system traces) and writes an index page of links.

Pages holds one deployment, and a run whose daemon did not change records only some suites. So a
suite missing from this run is carried over from the published site, labelled with the run it
came from.
"""

from __future__ import annotations

import argparse
import gzip
import html
import json
import os
import re
import shutil
import urllib.parse
from pathlib import Path
from typing import Any, Callable, Dict, List, Mapping, Optional, Sequence, Tuple

from infra.reporting.benchmarks_page import SHARED_CSS
from infra.reporting.http_fetch import fetch_bytes

ARTIFACT_PREFIX = "daemon-traces-"
APP_ARTIFACT_PREFIX = "app-traces-"
VALID_TRACE_SUFFIXES: Tuple[str, ...] = (
    ".pftrace",
    ".pftrace.gz",
    ".perfetto-trace",
    ".perfetto-trace.gz",
)
INDEX_JSON = "index.json"
INDEX_HTML = "index.html"
PERFETTO_UI = "https://ui.perfetto.dev/#!/?url="
SCHEMA_VERSION = 1
# Carried-over traces are downloaded from the published site; keep that bounded.
MAX_CARRY_OVER_BYTES = 256 * 1024 * 1024
MAX_INDEX_JSON_BYTES = 4 * 1024 * 1024

_ZIP_MAGIC = b"PK\x03\x04"
_GZIP_MAGIC = b"\x1f\x8b"
_ITER_TRACE_RE = re.compile(r"^(?P<base>.+?)_iter(?P<iter>\d+)(?:_.*)?$")
_SHARDED_APP_SUITES: Tuple[str, ...] = ("android-e2e", "macrobenchmark", "microbenchmark")

Fetcher = Callable[[str], Optional[bytes]]


def suite_title(suite: str) -> str:
    """Return the heading shown for a suite."""
    if suite == "app-android-e2e":
        return "Android App: E2E instrumented tests"
    if suite == "app-release-apk-e2e":
        return "Android App: Release APK E2E"
    if suite == "app-macrobenchmark":
        return "Android App: Macrobenchmarks"
    if suite == "app-microbenchmark":
        return "Android App: Microbenchmarks"
    if suite.startswith("app-"):
        return f"Android App: {suite.removeprefix('app-')}"
    if suite == "rust-tests":
        return "Rust integration tests"
    if suite == "android-e2e":
        return "Android E2E (real VM daemon)"
    if suite.startswith("docker-vm-"):
        return f"Linux VM E2E: {suite.removeprefix('docker-vm-')}"
    return suite


def fetch_url(url: str, *, timeout: int = 30, max_bytes: int = MAX_CARRY_OVER_BYTES) -> Optional[bytes]:
    """Fetch ``url`` with scheme validation and byte cap, or return ``None`` on failure."""
    return fetch_bytes(url, max_bytes=max_bytes, timeout=timeout, label="Perfetto trace")


def _is_trace_filename(name: str) -> bool:
    return any(name.endswith(suffix) for suffix in VALID_TRACE_SUFFIXES)


def _strip_trace_suffix(name: str) -> str:
    for suffix in sorted(VALID_TRACE_SUFFIXES, key=len, reverse=True):
        if name.endswith(suffix):
            return name[: -len(suffix)]
    return name


def _safe_relative(path: str) -> Optional[Path]:
    """Return ``path`` as a relative trace path, or ``None`` if it could leave its folder."""
    if "\\" in path:
        return None
    candidate = Path(path)
    if candidate.is_absolute() or ".." in candidate.parts or not _is_trace_filename(candidate.name):
        return None
    return candidate


def _parse_artifact_suite(artifact_name: str) -> Optional[Tuple[str, bool]]:
    """Return ``(suite_key, is_app_suite)`` for recognized trace artifact directories."""
    if artifact_name.startswith(ARTIFACT_PREFIX):
        return artifact_name.removeprefix(ARTIFACT_PREFIX), False
    if artifact_name.startswith(APP_ARTIFACT_PREFIX):
        raw_suite = artifact_name.removeprefix(APP_ARTIFACT_PREFIX)
        for canonical in _SHARDED_APP_SUITES:
            if raw_suite == canonical or raw_suite.startswith(f"{canonical}-"):
                return f"app-{canonical}", True
        return f"app-{raw_suite}", True
    return None


def _select_representative_entries(
    entries: Sequence[Tuple[Path, Path, str]],
) -> List[Tuple[Path, Path, str]]:
    """Keep the final iteration trace per benchmark when ``_iterNNN`` files are present."""
    grouped: Dict[Tuple[Path, str], Tuple[int, Path, Path, str]] = {}
    passthrough: List[Tuple[Path, Path, str]] = []
    for relative, src, artifact_name in entries:
        stem = _strip_trace_suffix(relative.name)
        match = _ITER_TRACE_RE.match(stem)
        if not match:
            passthrough.append((relative, src, artifact_name))
            continue
        key = (relative.parent, match.group("base"))
        iteration = int(match.group("iter"))
        prev = grouped.get(key)
        if prev is None or iteration >= prev[0]:
            grouped[key] = (iteration, relative, src, artifact_name)
    selected = passthrough + [(relative, src, artifact_name) for _, relative, src, artifact_name in grouped.values()]
    return sorted(selected, key=lambda item: (item[0].as_posix(), item[1].as_posix()))


def _unique_relative_path(relative: Path, seen: set[str], suffix_hint: str) -> Path:
    """Disambiguate duplicate relative paths when merging multiple shard artifacts into one suite."""
    posix = relative.as_posix()
    if posix not in seen:
        seen.add(posix)
        return relative
    prefix = suffix_hint or "shard"
    candidate = relative.with_name(f"{prefix}-{relative.name}")
    counter = 2
    while candidate.as_posix() in seen:
        candidate = relative.with_name(f"{prefix}-{counter}-{relative.name}")
        counter += 1
    seen.add(candidate.as_posix())
    return candidate


def _is_already_compressed(path: Path) -> bool:
    """Return True if ``path`` starts with ZIP or gzip magic bytes (Perfetto UI reads both natively)."""
    with path.open("rb") as fh:
        header = fh.read(4)
    return header.startswith((_ZIP_MAGIC, _GZIP_MAGIC))


def collect_current_suites(artifacts_dir: Path, output_dir: Path, run: Mapping[str, str]) -> List[Dict[str, Any]]:
    """Copy this run's traces into ``output_dir/<suite>/`` and describe each suite."""
    suites: List[Dict[str, Any]] = []
    if not artifacts_dir.is_dir():
        return suites

    grouped_entries: Dict[str, Tuple[bool, List[Tuple[Path, Path, str]]]] = {}
    for artifact in sorted(p for p in artifacts_dir.iterdir() if p.is_dir()):
        parsed = _parse_artifact_suite(artifact.name)
        if parsed is None:
            continue
        suite, is_app = parsed
        raw_sources = [
            src
            for src in sorted(artifact.rglob("*"))
            if src.is_file() and _is_trace_filename(src.name) and src.stat().st_size > 0
        ]
        if not raw_sources:
            continue
        _, bucket = grouped_entries.setdefault(suite, (is_app, []))
        for src in raw_sources:
            relative = src.relative_to(artifact)
            # Every artifact holds one folder named after its suite; drop that level.
            if len(relative.parts) > 1:
                relative = Path(*relative.parts[1:])
            bucket.append((relative, src, artifact.name))

    for suite in sorted(grouped_entries):
        is_app, raw_entries = grouped_entries[suite]
        entries = _select_representative_entries(raw_entries) if is_app else raw_entries
        files: List[Dict[str, Any]] = []
        seen_paths: set[str] = set()
        for relative, src, artifact_name in entries:
            needs_gzip = is_app and not relative.name.endswith(".gz") and not _is_already_compressed(src)
            target_rel = relative.with_name(relative.name + ".gz") if needs_gzip else relative
            target_rel = _unique_relative_path(target_rel, seen_paths, artifact_name)
            dst = output_dir / suite / target_rel
            dst.parent.mkdir(parents=True, exist_ok=True)
            if needs_gzip:
                compressed = gzip.compress(src.read_bytes(), compresslevel=6, mtime=0)
                dst.write_bytes(compressed)
                size = len(compressed)
            else:
                shutil.copyfile(src, dst)
                size = dst.stat().st_size
            files.append({"path": target_rel.as_posix(), "bytes": size})
        if files:
            suites.append({"suite": suite, **run, "files": files})
    return suites


def carry_over_suites(
    previous: Optional[Mapping[str, Any]],
    have: Sequence[str],
    output_dir: Path,
    pages_url: str,
    fetch: Fetcher,
) -> List[Dict[str, Any]]:
    """Download the suites this run did not record from the published site."""
    carried: List[Dict[str, Any]] = []
    budget = MAX_CARRY_OVER_BYTES
    entries = previous.get("suites") if isinstance(previous, Mapping) else None
    for entry in entries if isinstance(entries, list) else []:
        if not isinstance(entry, dict):
            continue
        suite = str(entry.get("suite") or "")
        if not suite or suite in have or "/" in suite or "\\" in suite or suite in (".", ".."):
            continue
        files: List[Dict[str, Any]] = []
        for item in entry.get("files") if isinstance(entry.get("files"), list) else []:
            relative = _safe_relative(str(item.get("path") or "")) if isinstance(item, dict) else None
            if relative is None:
                continue
            url = f"{pages_url.rstrip('/')}/traces/{urllib.parse.quote(f'{suite}/{relative.as_posix()}')}"
            body = fetch_url(url, max_bytes=budget) if fetch is fetch_url else fetch(url)
            if not body or len(body) > budget:
                continue
            budget -= len(body)
            dst = output_dir / suite / relative
            dst.parent.mkdir(parents=True, exist_ok=True)
            dst.write_bytes(body)
            files.append({"path": relative.as_posix(), "bytes": len(body)})
        if files:
            carried.append(
                {
                    "suite": suite,
                    "run_id": str(entry.get("run_id") or ""),
                    "run_url": str(entry.get("run_url") or ""),
                    "commit": str(entry.get("commit") or ""),
                    "recorded_at": str(entry.get("recorded_at") or ""),
                    "files": files,
                }
            )
    return carried


def perfetto_link(pages_url: str, suite: str, path: str) -> str:
    """Return the Perfetto UI link that opens one published trace."""
    trace_url = f"{pages_url.rstrip('/')}/traces/{urllib.parse.quote(f'{suite}/{path}')}"
    return PERFETTO_UI + urllib.parse.quote(trace_url, safe="")


def _format_size(size: int) -> str:
    if size < 1024:
        return f"{size} B"
    if size < 1024 * 1024:
        return f"{size / 1024:.1f} KB"
    return f"{size / (1024 * 1024):.1f} MB"


def render_index_html(suites: Sequence[Mapping[str, Any]], pages_url: str, current_run_id: str) -> str:
    """Render the index page: one table of traces per suite, each with an "Open in Perfetto" link."""
    parts = [
        "<!doctype html><html lang='en'><head><meta charset='utf-8'>"
        '<meta name="viewport" content="width=device-width,initial-scale=1">'
        f"<title>Perfetto Traces</title><style>{SHARED_CSS}</style></head><body><main>"
        "<nav><a href='../'>Allure report</a><a href='../flakiness.html'>CI flakiness</a>"
        "<a href='../benchmarks.html'>Microbenchmarks</a><a href='../macrobenchmarks.html'>Macrobenchmarks</a>"
        f"<a href='./{INDEX_JSON}'>{INDEX_JSON}</a></nav>"
        "<h1>Perfetto Traces</h1>"
        "<p class='note'>Perfetto traces of the Android app (E2E tests and benchmarks) and VM daemons "
        "recorded by the latest runs on <code>main</code>. "
        "<b>Open</b> loads a trace directly in the Perfetto UI in your browser; nothing is uploaded. "
        "A suite that the latest run did not record keeps the traces of the last run that did.</p>"
    ]
    if not suites:
        parts.append("<p class='meta'>No traces have been published yet.</p>")
    for suite in suites:
        name = str(suite.get("suite") or "")
        run_id = str(suite.get("run_id") or "")
        meta = []
        if run_id:
            label = f"run {html.escape(run_id)}"
            run_url = str(suite.get("run_url") or "")
            meta.append(f"<a href='{html.escape(run_url, quote=True)}'>{label}</a>" if run_url else label)
        if suite.get("commit"):
            meta.append(f"commit <code>{html.escape(str(suite['commit'])[:7])}</code>")
        if suite.get("recorded_at"):
            meta.append(html.escape(str(suite["recorded_at"])))
        if run_id != current_run_id:
            meta.append("carried over from an earlier run")
        parts.append(f"<h3>{html.escape(suite_title(name))}</h3><p class='meta'>{' · '.join(meta)}</p>")
        parts.append(
            "<div class='table-wrap'><table><thead><tr><th>Trace</th><th class='num'>Size</th>"
            "<th>Perfetto</th><th>File</th></tr></thead><tbody>"
        )
        for item in suite.get("files") or []:
            path = str(item.get("path") or "")
            file_href = html.escape(f"./{urllib.parse.quote(f'{name}/{path}')}", quote=True)
            open_href = html.escape(perfetto_link(pages_url, name, path), quote=True)
            parts.append(
                f"<tr><td><code>{html.escape(path)}</code></td>"
                f"<td class='num'>{_format_size(int(item.get('bytes') or 0))}</td>"
                f"<td><a href='{open_href}' target='_blank' rel='noopener'>Open</a></td>"
                f"<td><a href='{file_href}' download>Download</a></td></tr>"
            )
        parts.append("</tbody></table></div>")
    parts.append("</main></body></html>")
    return "".join(parts)


def carry_over_local_suites(
    previous: Optional[Mapping[str, Any]],
    have: Sequence[str],
    previous_traces_dir: Path,
    output_dir: Path,
) -> List[Dict[str, Any]]:
    """Copy suites this run did not record from a local unpacked ``traces/`` directory."""
    carried: List[Dict[str, Any]] = []
    if not previous_traces_dir.is_dir():
        return carried
    base_dir = previous_traces_dir.resolve()
    entries = previous.get("suites") if isinstance(previous, Mapping) else None
    for entry in entries if isinstance(entries, list) else []:
        if not isinstance(entry, dict):
            continue
        suite = str(entry.get("suite") or "")
        if not suite or suite in have or "/" in suite or "\\" in suite or suite in (".", ".."):
            continue
        files: List[Dict[str, Any]] = []
        for item in entry.get("files") if isinstance(entry.get("files"), list) else []:
            relative = _safe_relative(str(item.get("path") or "")) if isinstance(item, dict) else None
            if relative is None:
                continue
            src = previous_traces_dir / suite / relative
            if not src.is_file() or src.is_symlink():
                continue
            if not src.resolve().is_relative_to(base_dir):
                continue
            dst = output_dir / suite / relative
            dst.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(src, dst)
            files.append({"path": relative.as_posix(), "bytes": dst.stat().st_size})
        if files:
            carried.append(
                {
                    "suite": suite,
                    "run_id": str(entry.get("run_id") or ""),
                    "run_url": str(entry.get("run_url") or ""),
                    "commit": str(entry.get("commit") or ""),
                    "recorded_at": str(entry.get("recorded_at") or ""),
                    "files": files,
                }
            )
    return carried


def stage_traces(
    artifacts_dir: Path,
    output_dir: Path,
    *,
    pages_url: str,
    run: Mapping[str, str],
    fetch: Fetcher = fetch_url,
    previous_index_file: Optional[Path] = None,
    previous_traces_dir: Optional[Path] = None,
) -> Dict[str, Any]:
    """Build ``output_dir`` (the site's ``traces/`` folder) and return the manifest written to it."""
    use_local_carry_over = previous_index_file is not None or previous_traces_dir is not None
    local_traces_dir: Optional[Path] = None
    if use_local_carry_over:
        local_traces_dir = (
            previous_traces_dir
            if previous_traces_dir is not None
            else (previous_index_file.parent if previous_index_file is not None else None)
        )
        if local_traces_dir is not None and local_traces_dir.resolve() == output_dir.resolve():
            raise ValueError("previous_traces_dir must be distinct from output_dir")

    if output_dir.exists():
        shutil.rmtree(output_dir)
    output_dir.mkdir(parents=True)
    suites = collect_current_suites(artifacts_dir, output_dir, run)
    have = [s["suite"] for s in suites]

    previous: Optional[Dict[str, Any]] = None
    if use_local_carry_over:
        index_path = (
            previous_index_file
            if previous_index_file is not None
            else (local_traces_dir / INDEX_JSON if local_traces_dir is not None else None)
        )
        if index_path is not None and index_path.is_file():
            try:
                parsed = json.loads(index_path.read_text(encoding="utf-8"))
            except ValueError:
                parsed = None
            previous = parsed if isinstance(parsed, dict) else None
        if local_traces_dir is not None:
            suites += carry_over_local_suites(previous, have, local_traces_dir, output_dir)
    else:
        if pages_url:
            index_url = f"{pages_url.rstrip('/')}/traces/{INDEX_JSON}"
            raw = fetch_url(index_url, max_bytes=MAX_INDEX_JSON_BYTES) if fetch is fetch_url else fetch(index_url)
            try:
                parsed = json.loads(raw) if raw else None
            except ValueError:
                parsed = None
            previous = parsed if isinstance(parsed, dict) else None
        suites += carry_over_suites(previous, have, output_dir, pages_url, fetch)

    suites.sort(key=lambda s: str(s["suite"]))
    manifest = {"schema_version": SCHEMA_VERSION, "suites": suites}
    (output_dir / INDEX_JSON).write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    (output_dir / INDEX_HTML).write_text(
        render_index_html(suites, pages_url, str(run.get("run_id") or "")), encoding="utf-8"
    )
    return manifest


def render_summary(manifest: Mapping[str, Any], pages_url: str, current_run_id: str) -> str:
    """Render the Markdown step summary: where the traces are and which suites this run recorded."""
    lines = [
        "### Perfetto traces",
        "",
        f"Open any trace in the Perfetto UI with one click: {pages_url.rstrip('/')}/traces/",
        "",
        "| Suite | Traces | From |",
        "| --- | ---: | --- |",
    ]
    for suite in manifest.get("suites") or []:
        origin = "this run" if str(suite.get("run_id") or "") == current_run_id else f"run {suite.get('run_id')}"
        lines.append(f"| {suite_title(str(suite.get('suite')))} | {len(suite.get('files') or [])} | {origin} |")
    return "\n".join(lines) + "\n"


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument(
        "--artifacts-dir",
        required=True,
        help="Folder holding downloaded daemon-traces-* and app-traces-* artifacts.",
    )
    parser.add_argument("--output-dir", required=True, help="The traces/ folder of the GitHub Pages bundle.")
    parser.add_argument("--pages-url", required=True, help="Published GitHub Pages base URL.")
    parser.add_argument("--recorded-at", required=True, help="When this run's traces were recorded (UTC, ISO-8601).")
    parser.add_argument(
        "--source-run-id",
        default="",
        help="Optional workflow run ID that recorded these traces (overrides GITHUB_RUN_ID for run_id and run_url).",
    )
    parser.add_argument(
        "--previous-index-file",
        default="",
        help="Optional local traces/index.json to carry over unrecorded suites from (disables HTTP carry-over).",
    )
    parser.add_argument(
        "--previous-traces-dir",
        default="",
        help="Optional local traces directory matching --previous-index-file (defaults to its parent directory).",
    )
    args = parser.parse_args(argv)

    env = os.environ
    source_run_id = args.source_run_id.strip()
    run_id = source_run_id or env.get("GITHUB_RUN_ID", "")
    repository = env.get("GITHUB_REPOSITORY", "")
    server = env.get("GITHUB_SERVER_URL", "https://github.com").rstrip("/")
    run = {
        "run_id": run_id,
        "run_url": f"{server}/{repository}/actions/runs/{run_id}" if run_id and repository else "",
        "commit": env.get("GITHUB_SHA", ""),
        "recorded_at": args.recorded_at,
    }
    previous_index = Path(args.previous_index_file) if args.previous_index_file else None
    previous_traces = (
        Path(args.previous_traces_dir)
        if args.previous_traces_dir
        else (previous_index.parent if previous_index is not None else None)
    )
    manifest = stage_traces(
        Path(args.artifacts_dir),
        Path(args.output_dir),
        pages_url=args.pages_url,
        run=run,
        previous_index_file=previous_index,
        previous_traces_dir=previous_traces,
    )
    summary = render_summary(manifest, args.pages_url, run_id)
    print(summary)
    summary_path = env.get("GITHUB_STEP_SUMMARY")
    if summary_path:
        target = Path(summary_path)
        target.parent.mkdir(parents=True, exist_ok=True)
        with target.open("a", encoding="utf-8") as handle:
            handle.write(summary)
    return 0
