"""Stage the unified GitHub Pages bundle (/ -> Allure 3, /view/ -> HTML artifact viewer)."""

from __future__ import annotations

import argparse
import io
import json
import os
import shutil
import subprocess
import sys
import tarfile
import tempfile
import zipfile
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Callable, Dict, Mapping, Optional, Sequence, Tuple

from infra.reporting.daemon_traces import render_summary as render_traces_summary
from infra.reporting.daemon_traces import stage_traces
from infra.reporting.http_fetch import fetch_bytes

DEFAULT_ALLURE_REPORT_DIR = "allure-report"
DEFAULT_VIEWER_DIR = "artifact-viewer"
DEFAULT_PRIVACY_DIR = "docs/privacy"
DEFAULT_PAGES_OUT_DIR = "pages-site"
PAGES_ARTIFACT_NAME = "github-pages"
GH_CURRENT_REPO = "{owner}/{repo}"

CommandRunner = Callable[[Sequence[str]], subprocess.CompletedProcess]
BytesCommandRunner = Callable[[Sequence[str]], subprocess.CompletedProcess]


def _default_run_text(cmd: Sequence[str]) -> subprocess.CompletedProcess:
    return subprocess.run(list(cmd), capture_output=True, text=True, check=False)


def _default_run_bytes(cmd: Sequence[str]) -> subprocess.CompletedProcess:
    return subprocess.run(list(cmd), capture_output=True, check=False)


def _gh_json(path: str, run_cmd: CommandRunner) -> Any:
    proc = run_cmd(["gh", "api", path])
    if proc.returncode != 0:
        detail = (proc.stderr or proc.stdout or "").strip()
        raise RuntimeError(f"gh api {path} failed: {detail}")
    try:
        return json.loads(proc.stdout or "null")
    except json.JSONDecodeError as exc:
        raise RuntimeError(f"Invalid JSON from gh api {path}: {exc}") from exc


def _gh_download_zip(repo: str, artifact_id: int, run_bytes: BytesCommandRunner) -> bytes:
    path = f"repos/{repo}/actions/artifacts/{artifact_id}/zip"
    proc = run_bytes(["gh", "api", path])
    if proc.returncode != 0:
        stderr = proc.stderr.decode("utf-8", errors="replace") if isinstance(proc.stderr, bytes) else str(proc.stderr)
        raise RuntimeError(f"gh api {path} failed: {stderr.strip()}")
    if not isinstance(proc.stdout, bytes) or not proc.stdout:
        raise RuntimeError(f"Empty zip payload from gh api {path}")
    return proc.stdout


def download_and_unpack_pages_bundle(
    repo: str,
    pages_out_dir: Path,
    *,
    run_cmd: CommandRunner = _default_run_text,
    run_bytes: BytesCommandRunner = _default_run_bytes,
) -> Optional[int]:
    """Download and safely unpack the newest non-expired ``main`` ``github-pages`` artifact.

    Returns the unpacked artifact ID, or ``None`` if no matching artifact exists.
    """
    payload = _gh_json(f"repos/{repo}/actions/artifacts?name={PAGES_ARTIFACT_NAME}&per_page=10", run_cmd)
    artifacts = payload.get("artifacts") if isinstance(payload, Mapping) else None
    candidate = None
    for art in artifacts if isinstance(artifacts, list) else []:
        if not isinstance(art, Mapping) or art.get("expired"):
            continue
        wf_run = art.get("workflow_run")
        branch = str(wf_run.get("head_branch") or "") if isinstance(wf_run, Mapping) else ""
        if branch != "main":
            continue
        candidate = art
        break

    if candidate is None:
        return None

    art_id = int(candidate.get("id") or 0)
    raw_zip = _gh_download_zip(repo, art_id, run_bytes)

    if pages_out_dir.is_symlink() or pages_out_dir.is_file():
        pages_out_dir.unlink()
    elif pages_out_dir.exists():
        shutil.rmtree(pages_out_dir)
    pages_out_dir.mkdir(parents=True, exist_ok=True)

    with tempfile.TemporaryDirectory(prefix="agentsterm-pages-overlay-") as tmp:
        unpack_dir = Path(tmp) / "zip"
        unpack_dir.mkdir()
        with zipfile.ZipFile(io.BytesIO(raw_zip)) as zf:
            zf.extractall(unpack_dir)
        tar_path = unpack_dir / "artifact.tar"
        if tar_path.is_file():
            with tarfile.open(tar_path, "r:*") as tf:
                extract_kwargs: Dict[str, Any] = {"filter": "data"} if hasattr(tarfile, "data_filter") else {}
                tf.extractall(pages_out_dir, **extract_kwargs)
        else:
            shutil.copytree(unpack_dir, pages_out_dir, dirs_exist_ok=True)

    if not (pages_out_dir / "index.html").is_file():
        raise RuntimeError(f"Downloaded github-pages artifact {art_id} is missing index.html")
    return art_id


def _stage_privacy_policy(privacy_dir: Optional[Path], pages_out_dir: Path) -> None:
    if privacy_dir is None:
        return
    privacy_index = privacy_dir / "index.html"
    if not privacy_index.is_file():
        return
    target_dir = pages_out_dir / "privacy"
    if target_dir.is_symlink() or target_dir.is_file():
        target_dir.unlink()
    elif target_dir.exists():
        shutil.rmtree(target_dir)
    target_dir.mkdir(parents=True, exist_ok=True)
    shutil.copy2(privacy_index, target_dir / "index.html")


def overlay_pages_bundle(
    repo: str,
    pages_out_dir: Path,
    *,
    pages_url: str = "",
    microbenchmark_results_dir: Optional[Path] = None,
    macrobenchmark_results_dir: Optional[Path] = None,
    traces_artifacts_dir: Optional[Path] = None,
    privacy_dir: Optional[Path] = None,
    recorded_at: str = "",
    source_run_id: str = "",
    env: Optional[Mapping[str, str]] = None,
    run_cmd: CommandRunner = _default_run_text,
    run_bytes: BytesCommandRunner = _default_run_bytes,
) -> bool:
    """Download the latest ``main`` ``github-pages`` bundle and overlay benchmarks and/or traces."""
    art_id = download_and_unpack_pages_bundle(repo, pages_out_dir, run_cmd=run_cmd, run_bytes=run_bytes)
    if art_id is None:
        print("No existing non-expired github-pages artifact on main; skipping Pages overlay.")
        return False

    _copy_optional_suite_artifacts(
        microbenchmark_results_dir,
        pages_out_dir,
        required_file="benchmarks.json",
        optional_files=("benchmark-history.jsonl", "benchmarks.html"),
        badge_file="benchmarks.svg",
    )
    _copy_optional_suite_artifacts(
        macrobenchmark_results_dir,
        pages_out_dir,
        required_file="macrobenchmarks.json",
        optional_files=("macrobenchmark-history.jsonl", "macrobenchmarks.html"),
        badge_file="macrobenchmarks.svg",
    )

    if traces_artifacts_dir is not None and traces_artifacts_dir.is_dir() and any(traces_artifacts_dir.iterdir()):
        source_env = os.environ if env is None else env
        run_id = source_run_id.strip() or source_env.get("GITHUB_RUN_ID", "")
        repository = source_env.get("GITHUB_REPOSITORY", "") or (repo if "{" not in repo else "")
        server = (source_env.get("GITHUB_SERVER_URL") or "https://github.com").rstrip("/")
        timestamp = recorded_at or datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        run = {
            "run_id": run_id,
            "run_url": f"{server}/{repository}/actions/runs/{run_id}" if run_id and repository else "",
            "commit": source_env.get("GITHUB_SHA", ""),
            "recorded_at": timestamp,
        }
        existing_traces_dir = pages_out_dir / "traces"
        with tempfile.TemporaryDirectory(prefix="agentsterm-traces-overlay-") as tmp:
            staged_traces_dir = Path(tmp) / "traces"
            manifest = stage_traces(
                traces_artifacts_dir,
                staged_traces_dir,
                pages_url=pages_url,
                run=run,
                previous_index_file=existing_traces_dir / "index.json",
                previous_traces_dir=existing_traces_dir,
            )
            if existing_traces_dir.is_symlink() or existing_traces_dir.is_file():
                existing_traces_dir.unlink()
            elif existing_traces_dir.exists():
                shutil.rmtree(existing_traces_dir)
            shutil.move(str(staged_traces_dir), str(existing_traces_dir))
        print(render_traces_summary(manifest, pages_url, run_id))

    _stage_privacy_policy(privacy_dir, pages_out_dir)

    (pages_out_dir / ".nojekyll").write_text("", encoding="utf-8")
    print(f"Overlaid outputs onto latest github-pages artifact ({art_id}) in {pages_out_dir}.")
    return True


def _copy_optional_suite_artifacts(
    source_dir: Optional[Path],
    out_dir: Path,
    *,
    required_file: str,
    optional_files: Tuple[str, ...],
    badge_file: Optional[str] = None,
    pages_url: str = "",
) -> None:
    if source_dir is not None and (source_dir / required_file).is_file():
        shutil.copy2(source_dir / required_file, out_dir / required_file)
        for name in optional_files:
            src = source_dir / name
            if src.is_file():
                shutil.copy2(src, out_dir / name)
        if badge_file is not None:
            badge_src = source_dir / badge_file
            if badge_src.is_file():
                badges_dir = out_dir / "badges"
                badges_dir.mkdir(parents=True, exist_ok=True)
                shutil.copy2(badge_src, badges_dir / badge_file)
        return

    base_url = pages_url.rstrip("/")
    if not base_url:
        return

    primary_bytes = fetch_bytes(f"{base_url}/{required_file}", label=required_file)
    if primary_bytes is None:
        print(f"Warning: could not carry forward {required_file} from {base_url}; skipping.", file=sys.stderr)
        return
    (out_dir / required_file).write_bytes(primary_bytes)
    for name in optional_files:
        data = fetch_bytes(f"{base_url}/{name}", label=name)
        if data is not None:
            (out_dir / name).write_bytes(data)
    if badge_file is not None:
        badge_bytes = fetch_bytes(f"{base_url}/badges/{badge_file}", label=badge_file)
        if badge_bytes is not None:
            badges_dir = out_dir / "badges"
            badges_dir.mkdir(parents=True, exist_ok=True)
            (badges_dir / badge_file).write_bytes(badge_bytes)


def stage_pages_site(
    *,
    allure_report_dir: Path,
    viewer_dir: Path,
    pages_out_dir: Path,
    privacy_dir: Optional[Path] = None,
    microbenchmark_results_dir: Optional[Path] = None,
    macrobenchmark_results_dir: Optional[Path] = None,
    test_roi_results_dir: Optional[Path] = None,
    ci_runtime_results_dir: Optional[Path] = None,
    pages_url: str = "",
) -> Path:
    """Assemble the GitHub Pages output directory from Allure, viewer, and optional dashboard inputs."""
    allure_index = allure_report_dir / "index.html"
    if not allure_index.is_file():
        raise FileNotFoundError(f"Allure report index not found at {allure_index}")

    viewer_index = viewer_dir / "index.html"
    if not viewer_index.is_file():
        raise FileNotFoundError(f"HTML artifact viewer not found at {viewer_index}")

    if pages_out_dir.is_symlink() or pages_out_dir.is_file():
        pages_out_dir.unlink()
    elif pages_out_dir.exists():
        shutil.rmtree(pages_out_dir)

    shutil.copytree(allure_report_dir, pages_out_dir, symlinks=True)

    view_dir = pages_out_dir / "view"
    if view_dir.is_symlink() or view_dir.is_file():
        view_dir.unlink()
    elif view_dir.exists():
        shutil.rmtree(view_dir)
    view_dir.mkdir(parents=True, exist_ok=True)
    shutil.copy2(viewer_index, view_dir / "index.html")

    _stage_privacy_policy(privacy_dir, pages_out_dir)

    _copy_optional_suite_artifacts(
        microbenchmark_results_dir,
        pages_out_dir,
        required_file="benchmarks.json",
        optional_files=("benchmark-history.jsonl", "benchmarks.html"),
        badge_file="benchmarks.svg",
        pages_url=pages_url,
    )
    _copy_optional_suite_artifacts(
        macrobenchmark_results_dir,
        pages_out_dir,
        required_file="macrobenchmarks.json",
        optional_files=("macrobenchmark-history.jsonl", "macrobenchmarks.html"),
        badge_file="macrobenchmarks.svg",
        pages_url=pages_url,
    )
    _copy_optional_suite_artifacts(
        test_roi_results_dir,
        pages_out_dir,
        required_file="test-roi.json",
        optional_files=("test-roi-state.json", "bug-catches.jsonl", "test-roi.html"),
        badge_file="bug-catches.svg",
    )
    _copy_optional_suite_artifacts(
        ci_runtime_results_dir,
        pages_out_dir,
        required_file="ci-runtime.json",
        optional_files=("ci-runtime.html",),
        badge_file="ci-runtime.svg",
    )

    (pages_out_dir / ".nojekyll").touch()

    staged_index = pages_out_dir / "index.html"
    staged_viewer = view_dir / "index.html"
    if (
        not staged_index.is_file()
        or staged_index.stat().st_size == 0
        or not staged_viewer.is_file()
        or staged_viewer.stat().st_size == 0
    ):
        raise RuntimeError(f"Staged GitHub Pages bundle is incomplete under {pages_out_dir}")

    return pages_out_dir


def build_parser(env: Optional[Mapping[str, str]] = None) -> argparse.ArgumentParser:
    source_env = os.environ if env is None else env
    parser = argparse.ArgumentParser(
        description="Stage the unified GitHub Pages bundle (/ -> Allure 3, /view/ -> HTML artifact viewer)."
    )
    parser.add_argument(
        "--allure-report-dir",
        default=source_env.get("ALLURE_REPORT_DIR") or DEFAULT_ALLURE_REPORT_DIR,
        help="Allure 3 HTML report directory (default: $ALLURE_REPORT_DIR or allure-report).",
    )
    parser.add_argument(
        "--viewer-dir",
        default=source_env.get("VIEWER_DIR") or DEFAULT_VIEWER_DIR,
        help="HTML artifact viewer directory containing index.html (default: $VIEWER_DIR or artifact-viewer).",
    )
    parser.add_argument(
        "--privacy-dir",
        default=source_env.get("PRIVACY_DIR") or DEFAULT_PRIVACY_DIR,
        help="Static privacy policy directory containing index.html (default: $PRIVACY_DIR or docs/privacy).",
    )
    parser.add_argument(
        "--microbenchmark-results-dir",
        default=source_env.get("MICROBENCHMARK_RESULTS_DIR") or "",
        help="Optional microbenchmark output directory (default: $MICROBENCHMARK_RESULTS_DIR).",
    )
    parser.add_argument(
        "--macrobenchmark-results-dir",
        default=source_env.get("MACROBENCHMARK_RESULTS_DIR") or "",
        help="Optional macrobenchmark output directory (default: $MACROBENCHMARK_RESULTS_DIR).",
    )
    parser.add_argument(
        "--test-roi-results-dir",
        default=source_env.get("TEST_ROI_RESULTS_DIR") or "",
        help="Optional Test ROI output directory (default: $TEST_ROI_RESULTS_DIR).",
    )
    parser.add_argument(
        "--ci-runtime-results-dir",
        default=source_env.get("CI_RUNTIME_RESULTS_DIR") or "",
        help="Optional CI Runtime output directory (default: $CI_RUNTIME_RESULTS_DIR).",
    )
    parser.add_argument(
        "--pages-out-dir",
        default=source_env.get("PAGES_OUT_DIR") or DEFAULT_PAGES_OUT_DIR,
        help="Output directory for the staged Pages bundle (default: $PAGES_OUT_DIR or pages-site).",
    )
    parser.add_argument(
        "--pages-url",
        default=source_env.get("PAGES_URL") or "",
        help="GitHub Pages base URL used to carry forward skipped benchmark dashboards (default: $PAGES_URL).",
    )
    return parser


def build_overlay_parser(env: Optional[Mapping[str, str]] = None) -> argparse.ArgumentParser:
    source_env = os.environ if env is None else env
    parser = argparse.ArgumentParser(
        description="Download the latest main github-pages bundle and overlay benchmarks and/or Perfetto traces."
    )
    parser.add_argument(
        "--repo",
        default=source_env.get("GITHUB_REPOSITORY") or GH_CURRENT_REPO,
        help="owner/repo (defaults to $GITHUB_REPOSITORY or current checkout).",
    )
    parser.add_argument(
        "--output-dir",
        default=DEFAULT_PAGES_OUT_DIR,
        help=f"Output directory for the overlaid Pages bundle (default: {DEFAULT_PAGES_OUT_DIR}).",
    )
    parser.add_argument(
        "--pages-url",
        default=source_env.get("PAGES_URL") or "",
        help="Published GitHub Pages base URL used for Perfetto links (default: $PAGES_URL).",
    )
    parser.add_argument(
        "--microbenchmark-results-dir",
        default="",
        help="Optional microbenchmark output directory containing benchmarks.json.",
    )
    parser.add_argument(
        "--macrobenchmark-results-dir",
        default="",
        help="Optional macrobenchmark output directory containing macrobenchmarks.json.",
    )
    parser.add_argument(
        "--traces-artifacts-dir",
        default="",
        help="Optional folder holding downloaded app-traces-* / daemon-traces-* artifacts.",
    )
    parser.add_argument(
        "--privacy-dir",
        default=source_env.get("PRIVACY_DIR") or DEFAULT_PRIVACY_DIR,
        help="Optional static privacy policy directory containing index.html (default: $PRIVACY_DIR or docs/privacy).",
    )
    parser.add_argument(
        "--recorded-at",
        default="",
        help="Optional UTC ISO-8601 timestamp for staged Perfetto trace metadata.",
    )
    parser.add_argument(
        "--source-run-id",
        default="",
        help="Optional workflow run ID that recorded the staged Perfetto traces.",
    )
    parser.add_argument(
        "--github-output",
        default=source_env.get("GITHUB_OUTPUT") or "",
        help="Path to $GITHUB_OUTPUT (writes has_pages=true or has_pages=false).",
    )
    return parser


def overlay_pages_main(
    argv: Optional[Sequence[str]] = None,
    *,
    run_cmd: CommandRunner = _default_run_text,
    run_bytes: BytesCommandRunner = _default_run_bytes,
) -> int:
    args = build_overlay_parser().parse_args(list(argv) if argv is not None else None)
    try:
        has_pages = overlay_pages_bundle(
            args.repo,
            Path(args.output_dir),
            pages_url=args.pages_url,
            microbenchmark_results_dir=(
                Path(args.microbenchmark_results_dir) if args.microbenchmark_results_dir else None
            ),
            macrobenchmark_results_dir=(
                Path(args.macrobenchmark_results_dir) if args.macrobenchmark_results_dir else None
            ),
            traces_artifacts_dir=Path(args.traces_artifacts_dir) if args.traces_artifacts_dir else None,
            privacy_dir=Path(args.privacy_dir) if args.privacy_dir else None,
            recorded_at=args.recorded_at,
            source_run_id=args.source_run_id,
            run_cmd=run_cmd,
            run_bytes=run_bytes,
        )
    except RuntimeError as exc:
        print(f"ERROR: failed overlaying github-pages bundle: {exc}", file=sys.stderr)
        return 1

    if args.github_output:
        gh_out = Path(args.github_output)
        gh_out.parent.mkdir(parents=True, exist_ok=True)
        with gh_out.open("a", encoding="utf-8") as fh:
            fh.write(f"has_pages={'true' if has_pages else 'false'}\n")
    return 0


def main(argv: Optional[Sequence[str]] = None) -> int:
    args = build_parser().parse_args(list(argv) if argv is not None else None)
    try:
        out_dir = stage_pages_site(
            allure_report_dir=Path(args.allure_report_dir),
            viewer_dir=Path(args.viewer_dir),
            pages_out_dir=Path(args.pages_out_dir),
            privacy_dir=Path(args.privacy_dir) if args.privacy_dir else None,
            microbenchmark_results_dir=(
                Path(args.microbenchmark_results_dir) if args.microbenchmark_results_dir else None
            ),
            macrobenchmark_results_dir=(
                Path(args.macrobenchmark_results_dir) if args.macrobenchmark_results_dir else None
            ),
            test_roi_results_dir=Path(args.test_roi_results_dir) if args.test_roi_results_dir else None,
            ci_runtime_results_dir=Path(args.ci_runtime_results_dir) if args.ci_runtime_results_dir else None,
            pages_url=args.pages_url,
        )
    except (FileNotFoundError, RuntimeError) as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1

    print(f"Staged GitHub Pages bundle in {out_dir} (/ -> Allure 3, /view/ -> HTML artifact viewer).")
    return 0
