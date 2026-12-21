"""Unit tests for staging the daemon's Perfetto traces into the GitHub Pages bundle."""

from __future__ import annotations

import gzip
import json
import os
import subprocess
import sys
import tempfile
import unittest
import urllib.parse
from pathlib import Path
from typing import Dict, Optional
from unittest import mock

from infra import REPO_ROOT
from infra.reporting import daemon_traces

PAGES_URL = "https://example.github.io/repo"
RUN = {
    "run_id": "200",
    "run_url": "https://github.com/o/r/actions/runs/200",
    "commit": "abcdef1234567890",
    "recorded_at": "2026-11-30T20:00:00Z",
}


def _write(path: Path, data: bytes) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)


class StageDaemonTracesTest(unittest.TestCase):
    def setUp(self) -> None:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.tmp = Path(tmp.name)
        self.artifacts = self.tmp / "artifacts"
        self.out = self.tmp / "site" / "traces"

    def _published(self, files: Dict[str, bytes], manifest: Optional[object]) -> daemon_traces.Fetcher:
        """Fake the published site: ``traces/index.json`` plus the given trace files."""
        self.fetched: list[str] = []

        def fetch(url: str) -> Optional[bytes]:
            self.fetched.append(url)
            prefix = f"{PAGES_URL}/traces/"
            if not url.startswith(prefix):
                return None
            key = urllib.parse.unquote(url[len(prefix) :])
            if key == "index.json":
                return json.dumps(manifest).encode() if manifest is not None else None
            return files.get(key)

        return fetch

    def test_stages_this_runs_traces_and_links_them_into_perfetto(self) -> None:
        rust = self.artifacts / "daemon-traces-rust-tests" / "rust-tests"
        _write(rust / "my_test" / "agentsterm-daemon-1.pftrace", b"abc")
        _write(rust / "killed early" / "agentsterm-daemon-2.pftrace", b"")
        _write(self.artifacts / "daemon-traces-docker-vm-vm-alpine-321" / "vm-alpine-321" / "d.pftrace", b"12345")
        _write(self.artifacts / "allure-results-rust-daemon" / "x.pftrace", b"not a trace artifact")
        _write(self.out / "stale" / "old.pftrace", b"left over from an earlier staging")

        manifest = daemon_traces.stage_traces(
            self.artifacts, self.out, pages_url=PAGES_URL, run=RUN, fetch=self._published({}, None)
        )

        self.assertEqual([s["suite"] for s in manifest["suites"]], ["docker-vm-vm-alpine-321", "rust-tests"])
        rust_suite = manifest["suites"][1]
        self.assertEqual(rust_suite["files"], [{"path": "my_test/agentsterm-daemon-1.pftrace", "bytes": 3}])
        self.assertEqual(rust_suite["run_id"], "200")
        self.assertEqual((self.out / "rust-tests" / "my_test" / "agentsterm-daemon-1.pftrace").read_bytes(), b"abc")
        self.assertEqual((self.out / "docker-vm-vm-alpine-321" / "d.pftrace").read_bytes(), b"12345")
        self.assertFalse((self.out / "stale").exists())
        self.assertEqual(json.loads((self.out / "index.json").read_text(encoding="utf-8")), manifest)

        page = (self.out / "index.html").read_text(encoding="utf-8")
        trace_url = f"{PAGES_URL}/traces/rust-tests/my_test/agentsterm-daemon-1.pftrace"
        self.assertIn("https://ui.perfetto.dev/#!/?url=" + urllib.parse.quote(trace_url, safe=""), page)
        self.assertIn("rust-tests/my_test/agentsterm-daemon-1.pftrace", page)
        self.assertNotIn("killed early", page)

    def test_carries_over_suites_this_run_did_not_record(self) -> None:
        _write(self.artifacts / "daemon-traces-android-e2e" / "android-e2e" / "new.pftrace", b"new")
        previous = {
            "schema_version": 1,
            "suites": [
                {
                    "suite": "android-e2e",
                    "run_id": "100",
                    "files": [{"path": "old.pftrace", "bytes": 3}],
                },
                {
                    "suite": "rust-tests",
                    "run_id": "100",
                    "run_url": "https://github.com/o/r/actions/runs/100",
                    "commit": "1111111aaaaaaa",
                    "recorded_at": "2026-11-29T10:00:00Z",
                    "files": [
                        {"path": "a test/t.pftrace", "bytes": 4},
                        {"path": "gone/missing.pftrace", "bytes": 9},
                        {"path": "../escape.pftrace", "bytes": 1},
                        {"path": "/etc/passwd", "bytes": 1},
                        {"path": "notes.txt", "bytes": 1},
                    ],
                },
                {"suite": "../evil", "run_id": "100", "files": [{"path": "x.pftrace", "bytes": 1}]},
                "garbage",
            ],
        }
        fetch = self._published({"rust-tests/a test/t.pftrace": b"prev", "android-e2e/old.pftrace": b"old"}, previous)

        manifest = daemon_traces.stage_traces(self.artifacts, self.out, pages_url=PAGES_URL, run=RUN, fetch=fetch)

        by_suite = {s["suite"]: s for s in manifest["suites"]}
        self.assertEqual(sorted(by_suite), ["android-e2e", "rust-tests"])
        # This run's suite wins over the published one.
        self.assertEqual(by_suite["android-e2e"]["run_id"], "200")
        self.assertEqual(by_suite["android-e2e"]["files"], [{"path": "new.pftrace", "bytes": 3}])
        self.assertFalse((self.out / "android-e2e" / "old.pftrace").exists())
        # The missing suite keeps its traces and the run they came from.
        self.assertEqual(by_suite["rust-tests"]["run_id"], "100")
        self.assertEqual(by_suite["rust-tests"]["commit"], "1111111aaaaaaa")
        self.assertEqual(by_suite["rust-tests"]["files"], [{"path": "a test/t.pftrace", "bytes": 4}])
        self.assertEqual((self.out / "rust-tests" / "a test" / "t.pftrace").read_bytes(), b"prev")
        self.assertIn(f"{PAGES_URL}/traces/rust-tests/a%20test/t.pftrace", self.fetched)
        self.assertFalse(any("escape" in url or "passwd" in url or "evil" in url for url in self.fetched))
        self.assertEqual(
            sorted(p.name for p in self.tmp.rglob("*.pftrace")), ["new.pftrace", "new.pftrace", "t.pftrace"]
        )

        page = (self.out / "index.html").read_text(encoding="utf-8")
        self.assertIn("https://github.com/o/r/actions/runs/100", page)
        summary = daemon_traces.render_summary(manifest, PAGES_URL, "200")
        self.assertIn("run 100", summary)
        self.assertIn(f"{PAGES_URL}/traces/", summary)

    def test_publishes_an_empty_page_when_nothing_was_ever_recorded(self) -> None:
        for manifest in (None, "not a manifest", {"suites": "nope"}):
            staged = daemon_traces.stage_traces(
                self.artifacts, self.out, pages_url=PAGES_URL, run=RUN, fetch=self._published({}, manifest)
            )
            self.assertEqual(staged["suites"], [])
            self.assertTrue((self.out / "index.html").is_file())
            self.assertNotIn("ui.perfetto.dev", (self.out / "index.html").read_text(encoding="utf-8"))

    def test_carry_over_stops_at_the_size_budget(self) -> None:
        previous = {
            "suites": [
                {
                    "suite": "rust-tests",
                    "run_id": "100",
                    "files": [{"path": "big.pftrace", "bytes": 1}, {"path": "small.pftrace", "bytes": 1}],
                }
            ]
        }
        with mock.patch.object(daemon_traces, "MAX_CARRY_OVER_BYTES", 1024):
            big = b"x" * 1025
            fetch = self._published({"rust-tests/big.pftrace": big, "rust-tests/small.pftrace": b"ok"}, previous)
            manifest = daemon_traces.stage_traces(self.artifacts, self.out, pages_url=PAGES_URL, run=RUN, fetch=fetch)
        self.assertEqual(manifest["suites"][0]["files"], [{"path": "small.pftrace", "bytes": 2}])

    def test_cli_entrypoint_writes_the_step_summary(self) -> None:
        _write(self.artifacts / "daemon-traces-rust-tests" / "rust-tests" / "t" / "a.pftrace", b"abc")
        summary = self.tmp / "summary.md"
        env = {
            **os.environ,
            "GITHUB_RUN_ID": "200",
            "GITHUB_REPOSITORY": "o/r",
            "GITHUB_SHA": "abcdef1234567890",
            "GITHUB_STEP_SUMMARY": str(summary),
        }
        proc = subprocess.run(
            [
                sys.executable,
                "-m",
                "infra",
                "stage-perfetto-traces",
                "--artifacts-dir",
                str(self.artifacts),
                "--output-dir",
                str(self.out),
                # Nothing listens here, so there is no published site to carry over from.
                "--pages-url",
                "http://127.0.0.1:9",
                "--recorded-at",
                "2026-11-30T20:00:00Z",
            ],
            cwd=REPO_ROOT,
            env=env,
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)
        self.assertTrue(summary.read_text(encoding="utf-8").strip())
        manifest = json.loads((self.out / "index.json").read_text(encoding="utf-8"))
        self.assertEqual(manifest["suites"][0]["run_url"], "https://github.com/o/r/actions/runs/200")

    def test_stages_app_traces_selects_final_iteration_and_gzips(self) -> None:
        macro = self.artifacts / "app-traces-macrobenchmark" / "macrobenchmark"
        _write(macro / "ChatScrollMacrobenchmark_heavyChatScroll_iter000_2026-11-30.perfetto-trace", b"PK\x03\x04iter0")
        _write(macro / "ChatScrollMacrobenchmark_heavyChatScroll_iter002_2026-11-30.perfetto-trace", b"PK\x03\x04iter2")
        _write(macro / "ChatScrollMacrobenchmark_heavyChatScroll_iter001_2026-11-30.perfetto-trace", b"PK\x03\x04iter1")
        _write(macro / "StartupMacrobenchmark_coldStartup_iter000.perfetto-trace", b"raw-startup0")
        _write(self.artifacts / "app-traces-android-e2e" / "android-e2e" / "android-e2e.pftrace", b"e2e-data")
        _write(self.artifacts / "daemon-traces-android-e2e" / "android-e2e" / "daemon.pftrace", b"daemon-data")

        manifest = daemon_traces.stage_traces(
            self.artifacts, self.out, pages_url=PAGES_URL, run=RUN, fetch=self._published({}, None)
        )

        by_suite = {s["suite"]: s for s in manifest["suites"]}
        self.assertEqual(sorted(by_suite), ["android-e2e", "app-android-e2e", "app-macrobenchmark"])
        macro_paths = [f["path"] for f in by_suite["app-macrobenchmark"]["files"]]
        self.assertEqual(
            macro_paths,
            [
                # Already-ZIP Jetpack Benchmark traces stay uncompressed (Perfetto UI opens ZIP natively).
                "ChatScrollMacrobenchmark_heavyChatScroll_iter002_2026-11-30.perfetto-trace",
                # Raw protobuf traces are gzipped.
                "StartupMacrobenchmark_coldStartup_iter000.perfetto-trace.gz",
            ],
        )
        zip_trace = (
            self.out
            / "app-macrobenchmark"
            / "ChatScrollMacrobenchmark_heavyChatScroll_iter002_2026-11-30.perfetto-trace"
        ).read_bytes()
        self.assertEqual(zip_trace, b"PK\x03\x04iter2")
        raw_compressed = (
            self.out / "app-macrobenchmark" / "StartupMacrobenchmark_coldStartup_iter000.perfetto-trace.gz"
        ).read_bytes()
        self.assertEqual(gzip.decompress(raw_compressed), b"raw-startup0")

        e2e_compressed = (self.out / "app-android-e2e" / "android-e2e.pftrace.gz").read_bytes()
        self.assertEqual(gzip.decompress(e2e_compressed), b"e2e-data")
        self.assertEqual((self.out / "android-e2e" / "daemon.pftrace").read_bytes(), b"daemon-data")

        page = (self.out / "index.html").read_text(encoding="utf-8")
        self.assertIn("ChatScrollMacrobenchmark_heavyChatScroll_iter002_2026-11-30.perfetto-trace", page)
        self.assertIn("android-e2e.pftrace.gz", page)
        self.assertIn("daemon.pftrace", page)

    def test_merges_sharded_benchmark_app_traces_and_replaces_carry_over(self) -> None:
        macro_bp = self.artifacts / "app-traces-macrobenchmark-baseline-profile" / "macrobenchmark-baseline-profile"
        macro_tab = self.artifacts / "app-traces-macrobenchmark-tab-switching" / "macrobenchmark-tab-switching"
        macro_rest = (
            self.artifacts
            / "app-traces-macrobenchmark-scroll-stream-pty-startup"
            / "macrobenchmark-scroll-stream-pty-startup"
        )
        _write(macro_bp / "StartupMacrobenchmark_coldStartupWithBaselineProfile_iter000.perfetto-trace", b"raw-0")
        _write(macro_bp / "StartupMacrobenchmark_coldStartupWithBaselineProfile_iter002.perfetto-trace", b"raw-2")
        _write(macro_tab / "ChatScrollMacrobenchmark_tabSwitchingAndScroll_iter002.perfetto-trace", b"PK\x03\x04tab2")
        _write(
            macro_rest / "PtyTerminalMacrobenchmark_ptyHighThroughputOutput_iter001.perfetto-trace", b"PK\x03\x04pty1"
        )

        micro_a = self.artifacts / "app-traces-microbenchmark-streaming-state" / "microbenchmark-streaming-state"
        micro_b = self.artifacts / "app-traces-microbenchmark-markdown" / "microbenchmark-markdown"
        _write(micro_a / "StreamingStateMicrobenchmark_burst.perfetto-trace", b"PK\x03\x04stream")
        _write(micro_b / "MarkdownMicrobenchmark_parse.perfetto-trace", b"raw-md")
        # Duplicate non-iter trace filename across two shards must not collide or overwrite.
        _write(micro_a / "shared.perfetto-trace", b"PK\x03\x04first")
        _write(micro_b / "shared.perfetto-trace", b"PK\x03\x04second")

        _write(self.artifacts / "app-traces-release-apk-e2e" / "release-apk-e2e" / "release.pftrace", b"rel-data")

        previous = {
            "schema_version": 1,
            "suites": [
                {
                    "suite": "app-macrobenchmark",
                    "run_id": "100",
                    "files": [{"path": "stale-macro.perfetto-trace", "bytes": 5}],
                },
                {
                    "suite": "app-microbenchmark",
                    "run_id": "100",
                    "files": [{"path": "stale-micro.perfetto-trace", "bytes": 5}],
                },
            ],
        }
        fetch = self._published(
            {
                "app-macrobenchmark/stale-macro.perfetto-trace": b"stale",
                "app-microbenchmark/stale-micro.perfetto-trace": b"stale",
            },
            previous,
        )

        manifest = daemon_traces.stage_traces(self.artifacts, self.out, pages_url=PAGES_URL, run=RUN, fetch=fetch)

        by_suite = {s["suite"]: s for s in manifest["suites"]}
        self.assertEqual(sorted(by_suite), ["app-macrobenchmark", "app-microbenchmark", "app-release-apk-e2e"])
        self.assertEqual(by_suite["app-macrobenchmark"]["run_id"], "200")
        self.assertEqual(by_suite["app-microbenchmark"]["run_id"], "200")
        self.assertEqual(
            [f["path"] for f in by_suite["app-macrobenchmark"]["files"]],
            [
                "ChatScrollMacrobenchmark_tabSwitchingAndScroll_iter002.perfetto-trace",
                "PtyTerminalMacrobenchmark_ptyHighThroughputOutput_iter001.perfetto-trace",
                "StartupMacrobenchmark_coldStartupWithBaselineProfile_iter002.perfetto-trace.gz",
            ],
        )
        self.assertFalse((self.out / "app-macrobenchmark" / "stale-macro.perfetto-trace").exists())
        self.assertEqual(
            [f["path"] for f in by_suite["app-microbenchmark"]["files"]],
            [
                "MarkdownMicrobenchmark_parse.perfetto-trace.gz",
                "StreamingStateMicrobenchmark_burst.perfetto-trace",
                "shared.perfetto-trace",
                "app-traces-microbenchmark-streaming-state-shared.perfetto-trace",
            ],
        )
        self.assertEqual(
            gzip.decompress(
                (
                    self.out
                    / "app-macrobenchmark"
                    / "StartupMacrobenchmark_coldStartupWithBaselineProfile_iter002.perfetto-trace.gz"
                ).read_bytes()
            ),
            b"raw-2",
        )
        self.assertEqual((self.out / "app-microbenchmark" / "shared.perfetto-trace").read_bytes(), b"PK\x03\x04second")
        self.assertEqual(
            (
                self.out / "app-microbenchmark" / "app-traces-microbenchmark-streaming-state-shared.perfetto-trace"
            ).read_bytes(),
            b"PK\x03\x04first",
        )
        page = (self.out / "index.html").read_text(encoding="utf-8")
        self.assertIn("Android App: Macrobenchmarks", page)
        self.assertIn("Android App: Microbenchmarks", page)
        self.assertIn("Android App: Release APK E2E", page)
        self.assertNotIn("stale-macro.perfetto-trace", page)
        self.assertNotIn("stale-micro.perfetto-trace", page)

    def test_merges_android_e2e_and_real_vm_app_traces(self) -> None:
        _write(self.artifacts / "app-traces-android-e2e" / "android-e2e" / "android-e2e.pftrace", b"mock-e2e")
        _write(
            self.artifacts / "app-traces-android-e2e-real-vm" / "android-e2e-real-vm" / "android-e2e-real-vm.pftrace",
            b"real-vm-e2e",
        )
        previous = {
            "schema_version": 1,
            "suites": [
                {
                    "suite": "app-android-e2e",
                    "run_id": "100",
                    "files": [{"path": "stale-e2e.pftrace.gz", "bytes": 5}],
                }
            ],
        }
        fetch = self._published({"app-android-e2e/stale-e2e.pftrace.gz": b"stale"}, previous)

        manifest = daemon_traces.stage_traces(self.artifacts, self.out, pages_url=PAGES_URL, run=RUN, fetch=fetch)

        self.assertEqual([s["suite"] for s in manifest["suites"]], ["app-android-e2e"])
        suite = manifest["suites"][0]
        self.assertEqual(suite["run_id"], "200")
        self.assertEqual(
            [f["path"] for f in suite["files"]],
            ["android-e2e-real-vm.pftrace.gz", "android-e2e.pftrace.gz"],
        )
        self.assertEqual(
            gzip.decompress((self.out / "app-android-e2e" / "android-e2e.pftrace.gz").read_bytes()),
            b"mock-e2e",
        )
        self.assertEqual(
            gzip.decompress((self.out / "app-android-e2e" / "android-e2e-real-vm.pftrace.gz").read_bytes()),
            b"real-vm-e2e",
        )
        self.assertFalse((self.out / "app-android-e2e" / "stale-e2e.pftrace.gz").exists())
        page = (self.out / "index.html").read_text(encoding="utf-8")
        self.assertIn("Android App: E2E instrumented tests", page)
        self.assertIn("android-e2e.pftrace.gz", page)
        self.assertIn("android-e2e-real-vm.pftrace.gz", page)
        self.assertNotIn("stale-e2e.pftrace.gz", page)

    def test_fetch_url_enforces_scheme_and_max_bytes(self) -> None:
        import http.server
        import threading

        body = b"x" * 200

        class _Handler(http.server.BaseHTTPRequestHandler):
            def do_GET(self) -> None:
                if self.path == "/with-cl":
                    self.send_response(200)
                    self.send_header("Content-Length", str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)
                elif self.path == "/chunked":
                    self.send_response(200)
                    self.end_headers()
                    self.wfile.write(body)
                else:
                    self.send_response(404)
                    self.end_headers()

            def log_message(self, format: str, *args: object) -> None:
                del format, args

        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), _Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            base = f"http://127.0.0.1:{server.server_port}"
            self.assertIsNone(daemon_traces.fetch_url("file:///etc/passwd", max_bytes=1024))
            self.assertIsNone(daemon_traces.fetch_url(f"{base}/with-cl", max_bytes=64))
            self.assertIsNone(daemon_traces.fetch_url(f"{base}/chunked", max_bytes=64))
            self.assertEqual(daemon_traces.fetch_url(f"{base}/chunked", max_bytes=1024), body)
        finally:
            server.shutdown()
            server.server_close()
            thread.join(timeout=5)

    def test_cli_source_run_id_and_local_carry_over(self) -> None:
        _write(self.artifacts / "daemon-traces-rust-tests" / "rust-tests" / "t" / "new.pftrace", b"new-data")
        prev_dir = self.tmp / "prev-traces"
        _write(prev_dir / "app-macrobenchmark" / "macro.perfetto-trace", b"prev-macro")
        outside = self.tmp / "outside.pftrace"
        _write(outside, b"secret")
        link_path = prev_dir / "app-macrobenchmark" / "escape.pftrace"
        link_path.symlink_to(outside)
        prev_index = prev_dir / "index.json"
        prev_index.write_text(
            json.dumps(
                {
                    "schema_version": 1,
                    "suites": [
                        {
                            "suite": "app-macrobenchmark",
                            "run_id": "100",
                            "run_url": "https://github.com/o/r/actions/runs/100",
                            "commit": "1111111",
                            "recorded_at": "2026-11-29T10:00:00Z",
                            "files": [
                                {"path": "macro.perfetto-trace", "bytes": 10},
                                {"path": "escape.pftrace", "bytes": 6},
                                {"path": "../outside.pftrace", "bytes": 6},
                            ],
                        },
                        {
                            "suite": "rust-tests",
                            "run_id": "100",
                            "files": [{"path": "old.pftrace", "bytes": 3}],
                        },
                    ],
                }
            ),
            encoding="utf-8",
        )
        summary = self.tmp / "source-summary.md"
        env = {
            **os.environ,
            "GITHUB_RUN_ID": "999",
            "GITHUB_REPOSITORY": "o/r",
            "GITHUB_SHA": "abcdef1234567890",
            "GITHUB_STEP_SUMMARY": str(summary),
        }

        def fail_fetch(_url: str) -> Optional[bytes]:
            raise AssertionError("HTTP fetch must not be called when local carry-over is configured")

        with mock.patch.object(daemon_traces, "fetch_url", side_effect=fail_fetch):
            manifest = daemon_traces.stage_traces(
                self.artifacts,
                self.out,
                pages_url=PAGES_URL,
                run={**RUN, "run_id": "555", "run_url": "https://github.com/o/r/actions/runs/555"},
                previous_index_file=prev_index,
                previous_traces_dir=prev_dir,
            )
        by_suite = {s["suite"]: s for s in manifest["suites"]}
        self.assertEqual(sorted(by_suite), ["app-macrobenchmark", "rust-tests"])
        self.assertEqual(by_suite["rust-tests"]["run_id"], "555")
        self.assertEqual(by_suite["app-macrobenchmark"]["run_id"], "100")
        self.assertEqual([f["path"] for f in by_suite["app-macrobenchmark"]["files"]], ["macro.perfetto-trace"])
        self.assertFalse((self.out / "app-macrobenchmark" / "escape.pftrace").exists())

        with self.assertRaises(ValueError):
            daemon_traces.stage_traces(
                self.artifacts,
                prev_dir,
                pages_url=PAGES_URL,
                run=RUN,
                previous_index_file=prev_index,
                previous_traces_dir=prev_dir,
            )

        proc = subprocess.run(
            [
                sys.executable,
                "-m",
                "infra",
                "stage-perfetto-traces",
                "--artifacts-dir",
                str(self.artifacts),
                "--output-dir",
                str(self.out),
                "--pages-url",
                PAGES_URL,
                "--recorded-at",
                "2026-11-30T20:00:00Z",
                "--source-run-id",
                "555",
                "--previous-index-file",
                str(prev_index),
            ],
            cwd=REPO_ROOT,
            env=env,
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)
        cli_manifest = json.loads((self.out / "index.json").read_text(encoding="utf-8"))
        cli_by_suite = {s["suite"]: s for s in cli_manifest["suites"]}
        self.assertEqual(cli_by_suite["rust-tests"]["run_id"], "555")
        self.assertEqual(cli_by_suite["rust-tests"]["run_url"], "https://github.com/o/r/actions/runs/555")
        self.assertEqual(cli_by_suite["app-macrobenchmark"]["run_id"], "100")
        summary_text = summary.read_text(encoding="utf-8")
        self.assertIn("this run", summary_text)
        self.assertIn("run 100", summary_text)
        page = (self.out / "index.html").read_text(encoding="utf-8")
        self.assertIn("https://github.com/o/r/actions/runs/555", page)
        self.assertEqual(page.count("carried over from an earlier run"), 1)

    def test_cli_entrypoint_creates_missing_parent_dir_for_step_summary(self) -> None:
        _write(self.artifacts / "daemon-traces-rust-tests" / "rust-tests" / "t" / "a.pftrace", b"abc")
        nested_summary = self.tmp / "nested" / "dir" / "summary.md"
        env = {
            **os.environ,
            "GITHUB_RUN_ID": "201",
            "GITHUB_REPOSITORY": "o/r",
            "GITHUB_SHA": "abcdef1234567890",
            "GITHUB_STEP_SUMMARY": str(nested_summary),
        }
        proc = subprocess.run(
            [
                sys.executable,
                "-m",
                "infra",
                "stage-perfetto-traces",
                "--artifacts-dir",
                str(self.artifacts),
                "--output-dir",
                str(self.out),
                "--pages-url",
                "http://127.0.0.1:9",
                "--recorded-at",
                "2026-11-30T20:00:00Z",
            ],
            cwd=REPO_ROOT,
            env=env,
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)
        self.assertTrue(nested_summary.is_file())
        self.assertTrue(nested_summary.read_text(encoding="utf-8").strip())


if __name__ == "__main__":
    unittest.main()
