"""Unit tests for infra.reporting.pages_site."""

from __future__ import annotations

import contextlib
import io
import os
import tempfile
import unittest
from pathlib import Path
from typing import Dict, Optional, Sequence, Tuple
from unittest import mock

from infra.reporting.pages_site import main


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


if __name__ == "__main__":
    unittest.main()
