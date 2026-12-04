"""Unit tests for scripts/ci/stage_pages_site.sh and CI Pages/viewer wiring."""

from __future__ import annotations

import os
import subprocess
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
STAGE_SCRIPT = REPO_ROOT / "scripts" / "ci" / "stage_pages_site.sh"
CI_WORKFLOW = REPO_ROOT / ".github" / "workflows" / "ci.yml"


class StagePagesSiteTest(unittest.TestCase):
    def _run_stage(
        self,
        allure_dir: Path,
        viewer_dir: Path,
        out_dir: Path,
        *,
        benchmark_dir: Path | None = None,
        macrobenchmark_dir: Path | None = None,
        test_roi_dir: Path | None = None,
    ) -> subprocess.CompletedProcess:
        env = {
            **os.environ,
            "ALLURE_REPORT_DIR": str(allure_dir),
            "VIEWER_DIR": str(viewer_dir),
            "PAGES_OUT_DIR": str(out_dir),
        }
        if benchmark_dir is not None:
            env["BENCHMARK_RESULTS_DIR"] = str(benchmark_dir)
        if macrobenchmark_dir is not None:
            env["MACROBENCHMARK_RESULTS_DIR"] = str(macrobenchmark_dir)
        if test_roi_dir is not None:
            env["TEST_ROI_RESULTS_DIR"] = str(test_roi_dir)
        return subprocess.run([str(STAGE_SCRIPT)], env=env, capture_output=True, text=True)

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

            proc = self._run_stage(allure_dir, viewer_dir, out_dir)
            self.assertEqual(proc.returncode, 0, msg=proc.stderr)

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

            proc = self._run_stage(allure_dir, viewer_dir, out_dir)
            self.assertNotEqual(proc.returncode, 0)
            self.assertIn("Allure report index not found", proc.stderr)

    def test_fails_when_viewer_index_missing(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            allure_dir = root / "allure-report"
            viewer_dir = root / "viewer"
            out_dir = root / "pages-site"
            allure_dir.mkdir()
            (allure_dir / "index.html").write_text("<html>Allure</html>", encoding="utf-8")
            viewer_dir.mkdir()

            proc = self._run_stage(allure_dir, viewer_dir, out_dir)
            self.assertNotEqual(proc.returncode, 0)
            self.assertIn("HTML artifact viewer not found", proc.stderr)

    def test_stages_optional_benchmark_outputs_when_present(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            allure_dir = root / "allure-report"
            viewer_dir = root / "viewer"
            bench_dir = root / "benchmark-results"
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

            proc = self._run_stage(
                allure_dir,
                viewer_dir,
                out_dir,
                benchmark_dir=bench_dir,
                macrobenchmark_dir=macro_dir,
            )
            self.assertEqual(proc.returncode, 0, msg=proc.stderr)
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

            proc = self._run_stage(allure_dir, viewer_dir, out_dir, test_roi_dir=roi_dir)
            self.assertEqual(proc.returncode, 0, msg=proc.stderr)
            self.assertEqual((out_dir / "test-roi.json").read_text(encoding="utf-8"), '{"schema_version":1}\n')
            self.assertEqual((out_dir / "test-roi-state.json").read_text(encoding="utf-8"), '{"schema_version":1}\n')
            self.assertEqual((out_dir / "bug-catches.jsonl").read_text(encoding="utf-8"), '{"id":"ev1"}\n')
            self.assertEqual((out_dir / "test-roi.html").read_text(encoding="utf-8"), "<html>ROI</html>")
            self.assertEqual((out_dir / "badges" / "bug-catches.svg").read_text(encoding="utf-8"), "<svg>roi</svg>")

    def test_ci_workflow_wires_viewer_tests_and_pages_staging(self) -> None:
        workflow = CI_WORKFLOW.read_text(encoding="utf-8")
        self.assertIn("--start-dir artifact-viewer/tests", workflow)
        self.assertIn("name: allure-results-viewer", workflow)
        self.assertIn("scripts/ci/stage_pages_site.sh", workflow)
        self.assertIn("path: pages-site", workflow)
        self.assertIn("scripts/ci/run_android_microbenchmark.py", workflow)
        self.assertIn("scripts/ci/run_android_macrobenchmark.py", workflow)
        self.assertIn("scripts/ci/process_benchmarks.py", workflow)
        self.assertIn("scripts/ci/process_benchmarks.py --kind macro", workflow)
        self.assertIn("name: microbenchmark-results", workflow)
        self.assertIn("name: macrobenchmark-results", workflow)
        self.assertIn("name: test-outcomes", workflow)
        self.assertIn("scripts/ci/sync_test_roi.py", workflow)
        self.assertIn("TEST_ROI_RESULTS_DIR: test-roi-results", workflow)
        sync_workflow = (REPO_ROOT / ".github" / "workflows" / "sync-test-roi.yml").read_text(encoding="utf-8")
        self.assertIn("scripts/ci/sync_test_roi.py", sync_workflow)
        self.assertIn("--overlay-pages-dir pages-site", sync_workflow)
        self.assertIn("backfill_allure", sync_workflow)


if __name__ == "__main__":
    unittest.main()
