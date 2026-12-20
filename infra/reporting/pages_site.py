"""Stage the unified GitHub Pages bundle (/ -> Allure 3, /view/ -> HTML artifact viewer)."""

from __future__ import annotations

import argparse
import os
import shutil
import sys
from pathlib import Path
from typing import Mapping, Optional, Sequence, Tuple

from infra.reporting.http_fetch import fetch_bytes

DEFAULT_ALLURE_REPORT_DIR = "allure-report"
DEFAULT_VIEWER_DIR = "artifact-viewer"
DEFAULT_PAGES_OUT_DIR = "pages-site"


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


def main(argv: Optional[Sequence[str]] = None) -> int:
    args = build_parser().parse_args(list(argv) if argv is not None else None)
    try:
        out_dir = stage_pages_site(
            allure_report_dir=Path(args.allure_report_dir),
            viewer_dir=Path(args.viewer_dir),
            pages_out_dir=Path(args.pages_out_dir),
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
