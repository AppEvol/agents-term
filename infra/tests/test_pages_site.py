"""Unit tests for infra.reporting.pages_site."""

from __future__ import annotations

import contextlib
import io
import json
import os
import subprocess
import sys
import tarfile
import tempfile
import unittest
import zipfile
from pathlib import Path
from typing import Dict, Optional, Sequence, Tuple
from unittest import mock

from infra import REPO_ROOT
from infra.reporting import daemon_traces
from infra.reporting.pages_site import main, overlay_pages_main


class StagePagesSiteTest(unittest.TestCase):
    def _run_stage(
        self,
        allure_dir: Path,
        viewer_dir: Path,
        out_dir: Path,
        *,
        microbenchmark_dir: Optional[Path] = None,
        macrobenchmark_dir: Optional[Path] = None,
        test_roi_dir: Optional[Path] = None,
        ci_runtime_dir: Optional[Path] = None,
        pages_url: str = "",
        argv: Sequence[str] = (),
    ) -> Tuple[int, str, str]:
        env: Dict[str, str] = {
            **os.environ,
            "ALLURE_REPORT_DIR": str(allure_dir),
            "VIEWER_DIR": str(viewer_dir),
            "PAGES_OUT_DIR": str(out_dir),
            "MICROBENCHMARK_RESULTS_DIR": str(microbenchmark_dir) if microbenchmark_dir is not None else "",
            "MACROBENCHMARK_RESULTS_DIR": str(macrobenchmark_dir) if macrobenchmark_dir is not None else "",
            "TEST_ROI_RESULTS_DIR": str(test_roi_dir) if test_roi_dir is not None else "",
            "CI_RUNTIME_RESULTS_DIR": str(ci_runtime_dir) if ci_runtime_dir is not None else "",
            "PAGES_URL": pages_url,
        }
        stdout_buf = io.StringIO()
        stderr_buf = io.StringIO()
        with contextlib.ExitStack() as stack:
            stack.enter_context(mock.patch.dict(os.environ, env, clear=True))
            stack.enter_context(contextlib.redirect_stdout(stdout_buf))
            stack.enter_context(contextlib.redirect_stderr(stderr_buf))
            code = main(argv)
        return code, stdout_buf.getvalue(), stderr_buf.getvalue()

    def test_stages_allure_root_and_viewer_subpath_without_tests(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            allure_dir = root / "allure-report"
            viewer_dir = root / "viewer"
            out_dir = root / "pages-site"

            allure_dir.mkdir()
            (allure_dir / "index.html").write_text("<html>Allure</html>", encoding="utf-8")
            (allure_dir / ".nojekyll").write_text("", encoding="utf-8")
            (allure_dir / "history.jsonl").write_text('{"id":1}\n', encoding="utf-8")
            (allure_dir / "metrics.json").write_text('{"passed":1}\n', encoding="utf-8")
            badges = allure_dir / "badges"
            badges.mkdir()
            (badges / "tests.svg").write_text("<svg/>", encoding="utf-8")

            viewer_dir.mkdir()
            (viewer_dir / "index.html").write_text("<html>Viewer</html>", encoding="utf-8")
            tests_dir = viewer_dir / "tests"
            tests_dir.mkdir()
            (tests_dir / "test_viewer.py").write_text("# should not be published\n", encoding="utf-8")

            # Seed stale file in out_dir to verify clean rebuild.
            out_dir.mkdir()
            (out_dir / "stale.txt").write_text("old", encoding="utf-8")

            code, stdout, stderr = self._run_stage(allure_dir, viewer_dir, out_dir)
            self.assertEqual(code, 0, msg=stderr)
            self.assertIn("Staged GitHub Pages bundle", stdout)

            self.assertEqual((out_dir / "index.html").read_text(encoding="utf-8"), "<html>Allure</html>")
            self.assertTrue((out_dir / ".nojekyll").is_file())
            self.assertEqual((out_dir / "history.jsonl").read_text(encoding="utf-8"), '{"id":1}\n')
            self.assertEqual((out_dir / "metrics.json").read_text(encoding="utf-8"), '{"passed":1}\n')
            self.assertEqual((out_dir / "badges" / "tests.svg").read_text(encoding="utf-8"), "<svg/>")
            self.assertEqual((out_dir / "view" / "index.html").read_text(encoding="utf-8"), "<html>Viewer</html>")
            self.assertFalse((out_dir / "view" / "tests").exists())
            self.assertFalse((out_dir / "stale.txt").exists())

    def test_stages_privacy_policy_in_stage_and_overlay(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            allure_dir = root / "allure-report"
            viewer_dir = root / "viewer"
            privacy_dir = root / "privacy"
            out_dir = root / "pages-site"

            allure_dir.mkdir()
            (allure_dir / "index.html").write_text("<html>Allure</html>", encoding="utf-8")
            viewer_dir.mkdir()
            (viewer_dir / "index.html").write_text("<html>Viewer</html>", encoding="utf-8")
            privacy_dir.mkdir()
            (privacy_dir / "index.html").write_text("<html>Privacy Policy</html>", encoding="utf-8")

            code, _stdout, stderr = self._run_stage(
                allure_dir,
                viewer_dir,
                out_dir,
                argv=("--privacy-dir", str(privacy_dir)),
            )
            self.assertEqual(code, 0, msg=stderr)
            self.assertEqual(
                (out_dir / "privacy" / "index.html").read_text(encoding="utf-8"),
                "<html>Privacy Policy</html>",
            )

            # Overlay also refreshes /privacy/index.html from --privacy-dir.
            overlay_out = root / "overlay-site"
            base_zip = _make_pages_zip({"index.html": b"<html>Allure</html>"})
            payload = {
                "artifacts": [
                    {
                        "id": 42,
                        "name": "github-pages",
                        "expired": False,
                        "workflow_run": {"head_branch": "main"},
                    }
                ]
            }
            rc = overlay_pages_main(
                [
                    "--repo",
                    "AppEvol/agents-term",
                    "--output-dir",
                    str(overlay_out),
                    "--privacy-dir",
                    str(privacy_dir),
                ],
                run_cmd=lambda cmd: subprocess.CompletedProcess(list(cmd), 0, json.dumps(payload), ""),
                run_bytes=lambda cmd: subprocess.CompletedProcess(list(cmd), 0, base_zip, b""),
            )
            self.assertEqual(rc, 0)
            self.assertEqual(
                (overlay_out / "privacy" / "index.html").read_text(encoding="utf-8"),
                "<html>Privacy Policy</html>",
            )

    def test_fails_when_allure_index_missing(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            allure_dir = root / "allure-report"
            viewer_dir = root / "viewer"
            out_dir = root / "pages-site"
            allure_dir.mkdir()
            viewer_dir.mkdir()
            (viewer_dir / "index.html").write_text("<html>Viewer</html>", encoding="utf-8")

            code, _stdout, stderr = self._run_stage(allure_dir, viewer_dir, out_dir)
            self.assertNotEqual(code, 0)
            self.assertIn("Allure report index not found", stderr)

    def test_fails_when_viewer_index_missing(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            allure_dir = root / "allure-report"
            viewer_dir = root / "viewer"
            out_dir = root / "pages-site"
            allure_dir.mkdir()
            (allure_dir / "index.html").write_text("<html>Allure</html>", encoding="utf-8")
            viewer_dir.mkdir()

            code, _stdout, stderr = self._run_stage(allure_dir, viewer_dir, out_dir)
            self.assertNotEqual(code, 0)
            self.assertIn("HTML artifact viewer not found", stderr)

    def test_fails_when_index_or_viewer_is_empty(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            allure_dir = root / "allure-report"
            viewer_dir = root / "viewer"
            out_dir = root / "pages-site"
            allure_dir.mkdir()
            (allure_dir / "index.html").write_text("", encoding="utf-8")
            viewer_dir.mkdir()
            (viewer_dir / "index.html").write_text("<html>Viewer</html>", encoding="utf-8")

            code, _stdout, stderr = self._run_stage(allure_dir, viewer_dir, out_dir)
            self.assertNotEqual(code, 0)
            self.assertIn("Staged GitHub Pages bundle is incomplete", stderr)

            (allure_dir / "index.html").write_text("<html>Allure</html>", encoding="utf-8")
            (viewer_dir / "index.html").write_text("", encoding="utf-8")
            code, _stdout, stderr = self._run_stage(allure_dir, viewer_dir, out_dir)
            self.assertNotEqual(code, 0)
            self.assertIn("Staged GitHub Pages bundle is incomplete", stderr)

    def test_stages_optional_benchmark_outputs_when_present(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            allure_dir = root / "allure-report"
            viewer_dir = root / "viewer"
            bench_dir = root / "microbenchmark-results"
            macro_dir = root / "macrobenchmark-results"
            out_dir = root / "pages-site"

            allure_dir.mkdir()
            (allure_dir / "index.html").write_text("<html>Allure</html>", encoding="utf-8")
            viewer_dir.mkdir()
            (viewer_dir / "index.html").write_text("<html>Viewer</html>", encoding="utf-8")
            bench_dir.mkdir()
            (bench_dir / "benchmarks.json").write_text('{"schema_version":1}\n', encoding="utf-8")
            (bench_dir / "benchmark-history.jsonl").write_text('{"commit":"abc"}\n', encoding="utf-8")
            (bench_dir / "benchmarks.html").write_text("<html>Benchmarks</html>", encoding="utf-8")
            (bench_dir / "benchmarks.svg").write_text("<svg>bench</svg>", encoding="utf-8")
            macro_dir.mkdir()
            (macro_dir / "macrobenchmarks.json").write_text('{"schema_version":1,"kind":"macro"}\n', encoding="utf-8")
            (macro_dir / "macrobenchmark-history.jsonl").write_text('{"commit":"def"}\n', encoding="utf-8")
            (macro_dir / "macrobenchmarks.html").write_text("<html>Macro</html>", encoding="utf-8")
            (macro_dir / "macrobenchmarks.svg").write_text("<svg>macro</svg>", encoding="utf-8")

            code, _stdout, stderr = self._run_stage(
                allure_dir,
                viewer_dir,
                out_dir,
                microbenchmark_dir=bench_dir,
                macrobenchmark_dir=macro_dir,
            )
            self.assertEqual(code, 0, msg=stderr)
            self.assertEqual((out_dir / "benchmarks.json").read_text(encoding="utf-8"), '{"schema_version":1}\n')
            self.assertEqual((out_dir / "benchmark-history.jsonl").read_text(encoding="utf-8"), '{"commit":"abc"}\n')
            self.assertEqual((out_dir / "benchmarks.html").read_text(encoding="utf-8"), "<html>Benchmarks</html>")
            self.assertEqual((out_dir / "badges" / "benchmarks.svg").read_text(encoding="utf-8"), "<svg>bench</svg>")
            self.assertEqual(
                (out_dir / "macrobenchmarks.json").read_text(encoding="utf-8"),
                '{"schema_version":1,"kind":"macro"}\n',
            )
            self.assertEqual(
                (out_dir / "macrobenchmark-history.jsonl").read_text(encoding="utf-8"),
                '{"commit":"def"}\n',
            )
            self.assertEqual((out_dir / "macrobenchmarks.html").read_text(encoding="utf-8"), "<html>Macro</html>")
            self.assertEqual(
                (out_dir / "badges" / "macrobenchmarks.svg").read_text(encoding="utf-8"),
                "<svg>macro</svg>",
            )

    def test_stages_optional_test_roi_outputs_when_present(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            allure_dir = root / "allure-report"
            viewer_dir = root / "viewer"
            roi_dir = root / "test-roi-results"
            out_dir = root / "pages-site"

            allure_dir.mkdir()
            (allure_dir / "index.html").write_text("<html>Allure</html>", encoding="utf-8")
            viewer_dir.mkdir()
            (viewer_dir / "index.html").write_text("<html>Viewer</html>", encoding="utf-8")
            roi_dir.mkdir()
            (roi_dir / "test-roi.json").write_text('{"schema_version":1}\n', encoding="utf-8")
            (roi_dir / "test-roi-state.json").write_text('{"schema_version":1}\n', encoding="utf-8")
            (roi_dir / "bug-catches.jsonl").write_text('{"id":"ev1"}\n', encoding="utf-8")
            (roi_dir / "test-roi.html").write_text("<html>ROI</html>", encoding="utf-8")
            (roi_dir / "bug-catches.svg").write_text("<svg>roi</svg>", encoding="utf-8")

            code, _stdout, stderr = self._run_stage(allure_dir, viewer_dir, out_dir, test_roi_dir=roi_dir)
            self.assertEqual(code, 0, msg=stderr)
            self.assertEqual((out_dir / "test-roi.json").read_text(encoding="utf-8"), '{"schema_version":1}\n')
            self.assertEqual((out_dir / "test-roi-state.json").read_text(encoding="utf-8"), '{"schema_version":1}\n')
            self.assertEqual((out_dir / "bug-catches.jsonl").read_text(encoding="utf-8"), '{"id":"ev1"}\n')
            self.assertEqual((out_dir / "test-roi.html").read_text(encoding="utf-8"), "<html>ROI</html>")
            self.assertEqual((out_dir / "badges" / "bug-catches.svg").read_text(encoding="utf-8"), "<svg>roi</svg>")

    def test_stages_optional_ci_runtime_outputs_when_present(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            allure_dir = root / "allure-report"
            viewer_dir = root / "viewer"
            runtime_dir = root / "ci-runtime-results"
            out_dir = root / "pages-site"

            allure_dir.mkdir()
            (allure_dir / "index.html").write_text("<html>Allure</html>", encoding="utf-8")
            viewer_dir.mkdir()
            (viewer_dir / "index.html").write_text("<html>Viewer</html>", encoding="utf-8")
            runtime_dir.mkdir()
            (runtime_dir / "ci-runtime.json").write_text('{"schema_version":1}\n', encoding="utf-8")
            (runtime_dir / "ci-runtime.html").write_text("<html>CI Runtime</html>", encoding="utf-8")
            (runtime_dir / "ci-runtime.svg").write_text("<svg>runtime</svg>", encoding="utf-8")

            code, _stdout, stderr = self._run_stage(allure_dir, viewer_dir, out_dir, ci_runtime_dir=runtime_dir)
            self.assertEqual(code, 0, msg=stderr)
            self.assertEqual((out_dir / "ci-runtime.json").read_text(encoding="utf-8"), '{"schema_version":1}\n')
            self.assertEqual((out_dir / "ci-runtime.html").read_text(encoding="utf-8"), "<html>CI Runtime</html>")
            self.assertEqual(
                (out_dir / "badges" / "ci-runtime.svg").read_text(encoding="utf-8"),
                "<svg>runtime</svg>",
            )

    def test_cli_flags_override_environment_defaults(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            allure_dir = root / "cli-allure"
            viewer_dir = root / "cli-viewer"
            out_dir = root / "cli-out"
            bench_dir = root / "cli-bench"
            runtime_dir = root / "cli-runtime"
            allure_dir.mkdir()
            (allure_dir / "index.html").write_text("<html>CLI Allure</html>", encoding="utf-8")
            viewer_dir.mkdir()
            (viewer_dir / "index.html").write_text("<html>CLI Viewer</html>", encoding="utf-8")
            bench_dir.mkdir()
            (bench_dir / "benchmarks.json").write_text('{"schema_version":1}\n', encoding="utf-8")
            runtime_dir.mkdir()
            (runtime_dir / "ci-runtime.json").write_text('{"schema_version":1,"avg":720}\n', encoding="utf-8")
            (runtime_dir / "ci-runtime.svg").write_text("<svg>cli-rt</svg>", encoding="utf-8")

            code, _stdout, stderr = self._run_stage(
                root / "missing-env-allure",
                root / "missing-env-viewer",
                root / "unused-env-out",
                argv=[
                    "--allure-report-dir",
                    str(allure_dir),
                    "--viewer-dir",
                    str(viewer_dir),
                    "--microbenchmark-results-dir",
                    str(bench_dir),
                    "--ci-runtime-results-dir",
                    str(runtime_dir),
                    "--pages-out-dir",
                    str(out_dir),
                ],
            )
            self.assertEqual(code, 0, msg=stderr)
            self.assertEqual((out_dir / "index.html").read_text(encoding="utf-8"), "<html>CLI Allure</html>")
            self.assertEqual((out_dir / "view" / "index.html").read_text(encoding="utf-8"), "<html>CLI Viewer</html>")
            self.assertEqual((out_dir / "benchmarks.json").read_text(encoding="utf-8"), '{"schema_version":1}\n')
            self.assertEqual(
                (out_dir / "ci-runtime.json").read_text(encoding="utf-8"),
                '{"schema_version":1,"avg":720}\n',
            )
            self.assertEqual(
                (out_dir / "badges" / "ci-runtime.svg").read_text(encoding="utf-8"),
                "<svg>cli-rt</svg>",
            )

    def test_carries_forward_missing_benchmark_dashboards_from_pages_url(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            allure_dir = root / "allure-report"
            viewer_dir = root / "viewer"
            out_dir = root / "pages-site"
            local_macro = root / "macrobenchmark-results"
            allure_dir.mkdir()
            (allure_dir / "index.html").write_text("<html>Allure</html>", encoding="utf-8")
            viewer_dir.mkdir()
            (viewer_dir / "index.html").write_text("<html>Viewer</html>", encoding="utf-8")
            local_macro.mkdir()
            (local_macro / "macrobenchmarks.json").write_text('{"local":true}\n', encoding="utf-8")

            remote_payloads = {
                "https://example.test/pages/benchmarks.json": b'{"remote":true}\n',
                "https://example.test/pages/benchmark-history.jsonl": b'{"commit":"abc"}\n',
                "https://example.test/pages/benchmarks.html": b"<html>Remote Bench</html>",
                "https://example.test/pages/badges/benchmarks.svg": b"<svg>remote</svg>",
            }
            seen_urls = []

            def fake_fetch(url: str, **_kwargs: object) -> Optional[bytes]:
                seen_urls.append(url)
                return remote_payloads.get(url)

            with mock.patch("infra.reporting.pages_site.fetch_bytes", side_effect=fake_fetch):
                code, _stdout, stderr = self._run_stage(
                    allure_dir,
                    viewer_dir,
                    out_dir,
                    macrobenchmark_dir=local_macro,
                    pages_url="https://example.test/pages/",
                )

            self.assertEqual(code, 0, msg=stderr)
            self.assertEqual((out_dir / "benchmarks.json").read_text(encoding="utf-8"), '{"remote":true}\n')
            self.assertEqual((out_dir / "benchmark-history.jsonl").read_text(encoding="utf-8"), '{"commit":"abc"}\n')
            self.assertEqual((out_dir / "benchmarks.html").read_text(encoding="utf-8"), "<html>Remote Bench</html>")
            self.assertEqual((out_dir / "badges" / "benchmarks.svg").read_text(encoding="utf-8"), "<svg>remote</svg>")
            self.assertEqual((out_dir / "macrobenchmarks.json").read_text(encoding="utf-8"), '{"local":true}\n')
            self.assertFalse(any("macrobenchmark" in url for url in seen_urls))

    def test_failed_carry_forward_warns_without_failing_stage(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            allure_dir = root / "allure-report"
            viewer_dir = root / "viewer"
            out_dir = root / "pages-site"
            allure_dir.mkdir()
            (allure_dir / "index.html").write_text("<html>Allure</html>", encoding="utf-8")
            viewer_dir.mkdir()
            (viewer_dir / "index.html").write_text("<html>Viewer</html>", encoding="utf-8")

            with mock.patch("infra.reporting.pages_site.fetch_bytes", return_value=None):
                code, _stdout, stderr = self._run_stage(
                    allure_dir,
                    viewer_dir,
                    out_dir,
                    pages_url="https://example.test/pages",
                )

            self.assertEqual(code, 0)
            self.assertIn("could not carry forward benchmarks.json", stderr)
            self.assertFalse((out_dir / "benchmarks.json").exists())


def _make_pages_zip(entries: Dict[str, bytes]) -> bytes:
    tar_buf = io.BytesIO()
    with tarfile.open(fileobj=tar_buf, mode="w") as tf:
        for name, data in entries.items():
            info = tarfile.TarInfo(name=name)
            info.size = len(data)
            tf.addfile(info, io.BytesIO(data))
    zip_buf = io.BytesIO()
    with zipfile.ZipFile(zip_buf, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("artifact.tar", tar_buf.getvalue())
    return zip_buf.getvalue()


class OverlayPagesSiteTest(unittest.TestCase):
    def test_overlay_returns_false_when_no_main_artifact_exists(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            gh_output = root / "gh_output.txt"
            payload = {
                "artifacts": [
                    {
                        "id": 1,
                        "name": "github-pages",
                        "expired": True,
                        "workflow_run": {"head_branch": "main"},
                    },
                    {
                        "id": 2,
                        "name": "github-pages",
                        "expired": False,
                        "workflow_run": {"head_branch": "feat/other"},
                    },
                ]
            }
            rc = overlay_pages_main(
                [
                    "--repo",
                    "AppEvol/agents-term",
                    "--output-dir",
                    str(root / "pages-site"),
                    "--github-output",
                    str(gh_output),
                ],
                run_cmd=lambda cmd: subprocess.CompletedProcess(list(cmd), 0, json.dumps(payload), ""),
                run_bytes=lambda cmd: subprocess.CompletedProcess(list(cmd), 1, b"", b""),
            )
            self.assertEqual(rc, 0)
            self.assertEqual(gh_output.read_text(encoding="utf-8"), "has_pages=false\n")

    def test_overlay_updates_benchmarks_and_traces_preserving_existing_suites(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            existing_traces_index = {
                "schema_version": 1,
                "suites": [
                    {
                        "suite": "rust-tests",
                        "run_id": "100",
                        "run_url": "https://github.com/AppEvol/agents-term/actions/runs/100",
                        "commit": "1111111",
                        "recorded_at": "2026-12-01T00:00:00Z",
                        "files": [{"path": "daemon.pftrace", "bytes": 6}],
                    },
                    {
                        "suite": "app-macrobenchmark",
                        "run_id": "100",
                        "files": [{"path": "old.perfetto-trace", "bytes": 3}],
                    },
                ],
            }
            pages_zip = _make_pages_zip(
                {
                    "index.html": b"<html>Allure Root</html>",
                    "benchmarks.json": b'{"existing":"micro"}\n',
                    "traces/index.json": json.dumps(existing_traces_index).encode("utf-8"),
                    "traces/rust-tests/daemon.pftrace": b"daemon",
                    "traces/app-macrobenchmark/old.perfetto-trace": b"old",
                }
            )
            macro_dir = root / "macro"
            macro_dir.mkdir()
            (macro_dir / "macrobenchmarks.json").write_text('{"updated":"macro"}\n', encoding="utf-8")
            (macro_dir / "macrobenchmark-history.jsonl").write_text('{"id":2}\n', encoding="utf-8")
            (macro_dir / "macrobenchmarks.html").write_text("<html>Macro</html>", encoding="utf-8")
            (macro_dir / "macrobenchmarks.svg").write_text("<svg>macro</svg>", encoding="utf-8")

            traces_artifacts = root / "trace-artifacts"
            macro_trace = traces_artifacts / "app-traces-macrobenchmark" / "macrobenchmark" / "new.perfetto-trace"
            macro_trace.parent.mkdir(parents=True)
            macro_trace.write_bytes(b"PK\x03\x04new-trace")

            out_dir = root / "pages-site"
            gh_output = root / "gh_output.txt"

            def fake_run_text(cmd: Sequence[str]) -> subprocess.CompletedProcess:
                payload = {
                    "artifacts": [
                        {
                            "id": 4242,
                            "name": "github-pages",
                            "expired": False,
                            "workflow_run": {"head_branch": "main"},
                        }
                    ]
                }
                return subprocess.CompletedProcess(list(cmd), 0, json.dumps(payload), "")

            def fake_run_bytes(cmd: Sequence[str]) -> subprocess.CompletedProcess:
                return subprocess.CompletedProcess(list(cmd), 0, pages_zip, b"")

            def fail_fetch(_url: str) -> Optional[bytes]:
                raise AssertionError("overlay-pages must carry over traces locally without HTTP fetches")

            with mock.patch.object(daemon_traces, "fetch_url", side_effect=fail_fetch):
                rc = overlay_pages_main(
                    [
                        "--repo",
                        "AppEvol/agents-term",
                        "--output-dir",
                        str(out_dir),
                        "--pages-url",
                        "https://appevol.github.io/agents-term",
                        "--macrobenchmark-results-dir",
                        str(macro_dir),
                        "--traces-artifacts-dir",
                        str(traces_artifacts),
                        "--recorded-at",
                        "2026-12-20T00:00:00Z",
                        "--source-run-id",
                        "888",
                        "--github-output",
                        str(gh_output),
                    ],
                    run_cmd=fake_run_text,
                    run_bytes=fake_run_bytes,
                )

            self.assertEqual(rc, 0)
            self.assertEqual(gh_output.read_text(encoding="utf-8"), "has_pages=true\n")
            self.assertEqual((out_dir / "index.html").read_text(encoding="utf-8"), "<html>Allure Root</html>")
            self.assertTrue((out_dir / ".nojekyll").is_file())
            # Existing microbenchmarks kept because no --microbenchmark-results-dir was passed.
            self.assertEqual((out_dir / "benchmarks.json").read_text(encoding="utf-8"), '{"existing":"micro"}\n')
            # Macrobenchmarks overlaid.
            self.assertEqual((out_dir / "macrobenchmarks.json").read_text(encoding="utf-8"), '{"updated":"macro"}\n')
            self.assertEqual(
                (out_dir / "badges" / "macrobenchmarks.svg").read_text(encoding="utf-8"), "<svg>macro</svg>"
            )
            # Traces updated with new app-macrobenchmark and existing rust-tests preserved.
            manifest = json.loads((out_dir / "traces" / "index.json").read_text(encoding="utf-8"))
            by_suite = {s["suite"]: s for s in manifest["suites"]}
            self.assertEqual(sorted(by_suite), ["app-macrobenchmark", "rust-tests"])
            self.assertEqual(by_suite["app-macrobenchmark"]["run_id"], "888")
            self.assertEqual(
                by_suite["app-macrobenchmark"]["run_url"],
                "https://github.com/AppEvol/agents-term/actions/runs/888",
            )
            self.assertEqual(by_suite["rust-tests"]["run_id"], "100")
            self.assertEqual((out_dir / "traces" / "rust-tests" / "daemon.pftrace").read_bytes(), b"daemon")
            self.assertFalse((out_dir / "traces" / "app-macrobenchmark" / "old.perfetto-trace").exists())
            self.assertEqual(
                (out_dir / "traces" / "app-macrobenchmark" / "new.perfetto-trace").read_bytes(),
                b"PK\x03\x04new-trace",
            )

    def test_overlay_fails_when_artifact_missing_index_html(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            bad_zip = _make_pages_zip({"other.html": b"nope"})
            payload = {
                "artifacts": [
                    {
                        "id": 99,
                        "name": "github-pages",
                        "expired": False,
                        "workflow_run": {"head_branch": "main"},
                    }
                ]
            }
            stderr_buf = io.StringIO()
            with contextlib.redirect_stderr(stderr_buf):
                rc = overlay_pages_main(
                    ["--repo", "AppEvol/agents-term", "--output-dir", str(root / "out")],
                    run_cmd=lambda cmd: subprocess.CompletedProcess(list(cmd), 0, json.dumps(payload), ""),
                    run_bytes=lambda cmd: subprocess.CompletedProcess(list(cmd), 0, bad_zip, b""),
                )
            self.assertEqual(rc, 1)
            self.assertIn("missing index.html", stderr_buf.getvalue())

    def test_overlay_cli_subcommand_help(self) -> None:
        proc = subprocess.run(
            [sys.executable, "-m", "infra", "overlay-pages", "--help"],
            cwd=REPO_ROOT,
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)
        for flag in (
            "--repo",
            "--output-dir",
            "--pages-url",
            "--microbenchmark-results-dir",
            "--macrobenchmark-results-dir",
            "--traces-artifacts-dir",
            "--recorded-at",
            "--source-run-id",
            "--github-output",
        ):
            self.assertIn(flag, proc.stdout)


if __name__ == "__main__":
    unittest.main()
