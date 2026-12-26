"""Build, install, and run host-driven E2E verification against the R8-minified non-debuggable APK."""

from __future__ import annotations

import argparse
import http.server
import os
import re
import shutil
import subprocess
import sys
import tempfile
import threading
from pathlib import Path
from typing import Dict, List, Optional, Sequence, Tuple

from infra.gradle_retry import run_gradle_with_429_retry
from infra.process import acquire_file_lock, stream_command
from infra.runners.android_microbenchmark import EMULATOR_LOCK_NAME, wait_for_device
from infra.runners.android_perfetto import AndroidPerfettoRecorder, resolve_app_trace_dir
from infra.runners.emulator_diagnostics import (
    capture_failure_diagnostics,
    clean_diagnostics_dir,
    diagnostics_dir_for,
    safe_capture_baseline,
)

RELEASE_E2E_DIAGNOSTICS_SUITE = "release-apk-e2e"
APP_TRACE_DIR_ENV = "APP_TRACE_DIR"
DEFAULT_APP_TRACE_DIR = Path("app-traces/release-apk-e2e")
TRACE_FILENAME = "release-apk-e2e.pftrace"

TARGET_APP_PACKAGE = "com.appevol.agentsterm"
HELPER_TEST_PACKAGE = "com.appevol.agentsterm.releasee2e"
HELPER_TEST_RUNNER = f"{HELPER_TEST_PACKAGE}/androidx.test.runner.AndroidJUnitRunner"

DEFAULT_APP_APK = Path("android/app/build/outputs/apk/releaseE2e/app-releaseE2e.apk")
DEFAULT_MAPPING_FILE = Path("android/app/build/outputs/mapping/releaseE2e/mapping.txt")
DEFAULT_HELPER_APK = Path("android/release-e2e/build/outputs/apk/releaseE2e/release-e2e-releaseE2e.apk")
DEFAULT_ALLURE_DIR = Path("allure-results/release-apk-e2e")
DEFAULT_DAEMON_BINARY = Path("dist-daemon/agentsterm-daemon-linux-x86_64")

DEFAULT_SSH_PORT = 2222
DEFAULT_DAEMON_PORT = 7591
DEFAULT_UPDATE_SERVER_PORT = 18082
DEFAULT_CONTAINER_NAME = "agentsterm-ci-vm"

DEFAULT_APP_VERSION_NAME = "0.5.100-0000001"
DEFAULT_APP_VERSION_CODE = 100
DEFAULT_MOCK_OFFICIAL_TAG = "v99.0.1-1234567"

# Critical R8 audit expectations verified against mapping.txt before running emulator tests.
# KSP-generated Moshi adapters keep sealed wire envelope subtypes (`Outer$Inner`) and their
# `*JsonAdapter` classes un-obfuscated via merged `META-INF/proguard/moshi-*.pro` rules.
# Closed `@JsonClass(generateAdapter = false)` wire enums (e.g. `TabStatus`) intentionally have
# obfuscated class names in mapping.txt while `moshi.pro` preserves their enum constant fields.
REQUIRED_KEPT_CLASSES: Tuple[str, ...] = (
    "com.appevol.agentsterm.terminal.GhosttyVtNative",
    "com.appevol.agentsterm.terminal.GhosttyVtSelectionNative",
    "com.appevol.agentsterm.data.WsServerEvent$Snapshot",
    "com.appevol.agentsterm.data.WsServerEvent_SnapshotJsonAdapter",
    "com.appevol.agentsterm.data.WsClientMessage$TabSubscribe",
    "com.appevol.agentsterm.data.WsClientMessage_TabSubscribeJsonAdapter",
    "com.appevol.agentsterm.data.PtyServerControl$Ready",
    "com.appevol.agentsterm.data.PtyServerControl_ReadyJsonAdapter",
    "com.appevol.agentsterm.data.PtyClientCommand$Resize",
    "com.appevol.agentsterm.data.PtyClientCommand_ResizeJsonAdapter",
    "com.appevol.agentsterm.data.DebugEvent",
    "com.appevol.agentsterm.data.DebugEventJsonAdapter",
    "com.appevol.agentsterm.data.DaemonUpdateStatus",
    "com.appevol.agentsterm.data.DaemonUpdateStatusJsonAdapter",
    "com.jcraft.jsch.JSch",
    "com.jcraft.jsch.jce.SignatureEd25519",
)
REQUIRED_OBFUSCATED_CLASSES: Tuple[str, ...] = (
    "com.appevol.agentsterm.debug.AppStateReporter",
    "com.appevol.agentsterm.debug.AppUiController",
)

BEST_EFFORT_ADB_COMMANDS: Tuple[Tuple[str, ...], ...] = (
    ("adb", "shell", "settings", "put", "global", "hide_error_dialogs", "1"),
    ("adb", "shell", "settings", "put", "secure", "anr_show_background", "0"),
    ("adb", "shell", "wm", "dismiss-keyguard"),
)

_CLASS_MAP_LINE_RE = re.compile(r"^([^\s].*?) -> ([^\s]+):$")


def parse_r8_class_mapping(mapping_path: Path) -> Dict[str, str]:
    """Parse top-level ``original -> obfuscated:`` class entries from an R8 ``mapping.txt``."""
    result: Dict[str, str] = {}
    with mapping_path.open("r", encoding="utf-8", errors="replace") as handle:
        for raw_line in handle:
            if raw_line.startswith((" ", "\t", "#")):
                continue
            match = _CLASS_MAP_LINE_RE.match(raw_line.rstrip("\r\n"))
            if match:
                result[match.group(1)] = match.group(2)
    return result


def verify_r8_mapping_invariants(
    mapping_path: Path,
    *,
    required_kept: Sequence[str] = REQUIRED_KEPT_CLASSES,
    required_obfuscated: Sequence[str] = REQUIRED_OBFUSCATED_CLASSES,
) -> List[str]:
    """Return a list of invariant errors found in ``mapping_path`` (empty means valid)."""
    if not mapping_path.is_file():
        return [f"R8 mapping file does not exist: {mapping_path}"]
    class_map = parse_r8_class_mapping(mapping_path)
    if not class_map:
        return [f"R8 mapping file contains no class entries: {mapping_path}"]

    errors: List[str] = []
    for cls in required_kept:
        mapped = class_map.get(cls)
        if mapped != cls:
            errors.append(f"Expected R8 to keep '{cls}' un-obfuscated, found '{mapped}'")
    for cls in required_obfuscated:
        mapped = class_map.get(cls)
        if mapped is None:
            errors.append(f"Expected R8-obfuscated class '{cls}' to appear in mapping.txt, but it was absent")
        elif mapped == cls:
            errors.append(f"Expected '{cls}' to be obfuscated by R8, but it remained un-obfuscated")
    return errors


def build_gradle_assemble_command(
    *,
    app_version_name: str = DEFAULT_APP_VERSION_NAME,
    app_version_code: int = DEFAULT_APP_VERSION_CODE,
    update_server_port: int = DEFAULT_UPDATE_SERVER_PORT,
    extra_gradle_args: Sequence[str] = (),
) -> List[str]:
    """Build the Gradle command that assembles the minified `:app:releaseE2e` and `:release-e2e` APKs."""
    return [
        "gradle",
        "--console=plain",
        "--stacktrace",
        ":app:assembleReleaseE2e",
        ":release-e2e:assembleReleaseE2e",
        f"-PappVersionName={app_version_name}",
        f"-PappVersionCode={app_version_code}",
        f"-Pagentsterm.releaseE2eAppReleasesBaseUrl=http://127.0.0.1:{update_server_port}/releases",
        *extra_gradle_args,
    ]


class MockAppUpdateServer:
    """Tiny local HTTP server serving ``official-release-tag.txt`` and ``/releases/latest``."""

    def __init__(self, *, port: int = DEFAULT_UPDATE_SERVER_PORT, official_tag: str = DEFAULT_MOCK_OFFICIAL_TAG):
        self.port = port
        self.official_tag = official_tag
        self.requests: List[Tuple[str, str]] = []
        self._lock = threading.Lock()
        self._httpd: Optional[http.server.ThreadingHTTPServer] = None
        self._thread: Optional[threading.Thread] = None

    def start(self) -> int:
        owner = self

        class _Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, format: str, *args: object) -> None:
                del format, args

            def do_GET(self) -> None:
                with owner._lock:
                    owner.requests.append(("GET", self.path))
                if self.path == "/releases/download/official/official-release-tag.txt":
                    body = f"{owner.official_tag}\n".encode()
                    self.send_response(200)
                    self.send_header("Content-Type", "text/plain; charset=utf-8")
                    self.send_header("Content-Length", str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)
                    return
                if self.path == "/releases/latest":
                    self.send_response(302)
                    self.send_header("Location", f"/releases/tag/{owner.official_tag}")
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                self.send_response(404)
                self.send_header("Content-Length", "0")
                self.end_headers()

            def do_HEAD(self) -> None:
                with owner._lock:
                    owner.requests.append(("HEAD", self.path))
                if self.path == "/releases/latest":
                    self.send_response(302)
                    self.send_header("Location", f"/releases/tag/{owner.official_tag}")
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                self.send_response(404)
                self.send_header("Content-Length", "0")
                self.end_headers()

        self._httpd = http.server.ThreadingHTTPServer(("127.0.0.1", self.port), _Handler)
        self.port = int(self._httpd.server_address[1])
        self._thread = threading.Thread(target=self._httpd.serve_forever, daemon=True)
        self._thread.start()
        return self.port

    def stop(self) -> None:
        if self._httpd is not None:
            self._httpd.shutdown()
            self._httpd.server_close()
            self._httpd = None
        if self._thread is not None:
            self._thread.join(timeout=5)
            self._thread = None

    def __enter__(self) -> MockAppUpdateServer:
        self.start()
        return self

    def __exit__(self, *_exc: object) -> None:
        self.stop()


def prepare_emulator(*, ssh_port: int, daemon_port: int, update_server_port: int) -> None:
    """Configure ADB reverse tunnels and suppress system dialogs on the connected emulator."""
    wait_for_device()
    for port in (ssh_port, daemon_port, update_server_port):
        subprocess.run(["adb", "reverse", f"tcp:{port}", f"tcp:{port}"], check=True)
    for cmd in BEST_EFFORT_ADB_COMMANDS:
        subprocess.run(list(cmd), check=False)


def install_release_e2e_apks(*, app_apk: Path, helper_apk: Path) -> None:
    """Clean-install the minified target APK and self-instrumenting UiAutomator helper APK."""
    for pkg in (TARGET_APP_PACKAGE, HELPER_TEST_PACKAGE):
        subprocess.run(["adb", "uninstall", pkg], capture_output=True, text=True, check=False, timeout=30)
    subprocess.run(["adb", "install", "-r", "-g", str(app_apk)], check=True, timeout=120)
    subprocess.run(["adb", "install", "-r", "-g", str(helper_apk)], check=True, timeout=120)


def build_ui_helper_command(
    test_class: str,
    method: str,
    extra_args: Optional[Dict[str, str]] = None,
) -> List[str]:
    """Build the ``adb shell am instrument`` command for one self-instrumenting UiAutomator helper method."""
    cmd: List[str] = [
        "adb",
        "shell",
        "am",
        "instrument",
        "-w",
        "-r",
        "-e",
        "class",
        f"{test_class}#{method}",
        "-e",
        "targetPackage",
        TARGET_APP_PACKAGE,
    ]
    for key, value in (extra_args or {}).items():
        cmd.extend(["-e", key, value])
    cmd.append(HELPER_TEST_RUNNER)
    return cmd


def build_unittest_command(
    *,
    allure_dir: Path,
) -> List[str]:
    """Build the ``python3 -m infra native-retries unittest`` command for ``e2e/release-apk``."""
    # Omit --top-level-dir so unittest treats `e2e/release-apk` as the discovery root
    # (hyphenated directory names without __init__.py are not importable as packages).
    return [
        sys.executable,
        "-W",
        "error::ResourceWarning",
        "-m",
        "infra",
        "native-retries",
        "unittest",
        "--start-dir",
        "e2e/release-apk",
        "--output",
        str(allure_dir),
        "--parent-suite",
        "Release APK E2E (R8-Minified)",
        "--tag",
        "release-apk-e2e",
    ]


def run_android_release_e2e(
    extra_gradle_args: Sequence[str] = (),
    *,
    build_only: bool = False,
    skip_build: bool = False,
    app_apk_path: Optional[Path] = None,
    mapping_file_path: Optional[Path] = None,
    helper_apk_path: Optional[Path] = None,
    record_perfetto: bool = True,
    trace_dir: Optional[Path] = None,
    allure_dir: Optional[Path] = None,
    daemon_binary: Optional[Path] = None,
    container_name: str = DEFAULT_CONTAINER_NAME,
    ssh_port: int = DEFAULT_SSH_PORT,
    daemon_port: int = DEFAULT_DAEMON_PORT,
    update_server_port: int = DEFAULT_UPDATE_SERVER_PORT,
    mock_official_tag: str = DEFAULT_MOCK_OFFICIAL_TAG,
    repo_root: Path = Path("."),
) -> int:
    """Build, install, and execute the host-driven Release APK E2E suite on the emulator."""
    if build_only and skip_build:
        print("ERROR: --build-only and --skip-build are mutually exclusive", file=sys.stderr)
        return 2

    app_apk = app_apk_path if app_apk_path is not None else (repo_root / DEFAULT_APP_APK)
    mapping_file = mapping_file_path if mapping_file_path is not None else (repo_root / DEFAULT_MAPPING_FILE)
    helper_apk = helper_apk_path if helper_apk_path is not None else (repo_root / DEFAULT_HELPER_APK)
    gradle_log = repo_root / "android/app/build/ci-release-e2e/gradle-assemble.log"

    if build_only:
        gradle_cmd = build_gradle_assemble_command(
            update_server_port=update_server_port,
            extra_gradle_args=extra_gradle_args,
        )
        gradle_log.parent.mkdir(parents=True, exist_ok=True)
        build_code, _ = run_gradle_with_429_retry(
            gradle_cmd,
            log_path=gradle_log,
            cwd=repo_root,
            runner=stream_command,
        )
        if build_code != 0:
            print(f"ERROR: Gradle assembleReleaseE2e failed (exit {build_code})", file=sys.stderr)
            return build_code
        for required_path, label in (
            (app_apk, "releaseE2e APK"),
            (mapping_file, "R8 mapping file"),
            (helper_apk, "release-e2e helper APK"),
        ):
            if not required_path.is_file():
                print(f"ERROR: Missing {label}: {required_path}", file=sys.stderr)
                return 1
        mapping_errors = verify_r8_mapping_invariants(mapping_file)
        if mapping_errors:
            for err in mapping_errors:
                print(f"ERROR: R8 mapping invariant failed: {err}", file=sys.stderr)
            return 1
        return 0

    with acquire_file_lock(EMULATOR_LOCK_NAME, vm_wide=True):
        diagnostics_dir = diagnostics_dir_for(repo_root, RELEASE_E2E_DIAGNOSTICS_SUITE)
        clean_diagnostics_dir(diagnostics_dir)

        resolved_allure_dir = allure_dir if allure_dir is not None else (repo_root / DEFAULT_ALLURE_DIR)
        if resolved_allure_dir.is_dir():
            shutil.rmtree(resolved_allure_dir)

        resolved_trace_dir = (
            trace_dir
            if trace_dir is not None
            else resolve_app_trace_dir(APP_TRACE_DIR_ENV, DEFAULT_APP_TRACE_DIR, repo_root)
        )
        resolved_daemon_binary = daemon_binary if daemon_binary is not None else (repo_root / DEFAULT_DAEMON_BINARY)

        if not skip_build:
            gradle_cmd = build_gradle_assemble_command(
                update_server_port=update_server_port,
                extra_gradle_args=extra_gradle_args,
            )
            gradle_log.parent.mkdir(parents=True, exist_ok=True)
            build_code, _ = run_gradle_with_429_retry(
                gradle_cmd,
                log_path=gradle_log,
                cwd=repo_root,
                runner=stream_command,
            )
            if build_code != 0:
                print(f"ERROR: Gradle assembleReleaseE2e failed (exit {build_code})", file=sys.stderr)
                return build_code

        for required_path, label in (
            (app_apk, "releaseE2e APK"),
            (mapping_file, "R8 mapping file"),
            (helper_apk, "release-e2e helper APK"),
            (resolved_daemon_binary, "static Rust daemon binary"),
        ):
            if not required_path.is_file():
                print(f"ERROR: Missing {label}: {required_path}", file=sys.stderr)
                return 1

        try:
            prepare_emulator(
                ssh_port=ssh_port,
                daemon_port=daemon_port,
                update_server_port=update_server_port,
            )
            install_release_e2e_apks(app_apk=app_apk, helper_apk=helper_apk)
        except subprocess.CalledProcessError as exc:
            capture_failure_diagnostics(
                diagnostics_dir=diagnostics_dir,
                suite=RELEASE_E2E_DIAGNOSTICS_SUITE,
                label="prepare-or-install-failed",
                reason=f"prepare/install failed (exit {exc.returncode})",
                baseline=None,
                wait_timeout_seconds=15,
                gradle_log=gradle_log if gradle_log.is_file() else None,
            )
            return exc.returncode or 1

        baseline = safe_capture_baseline()
        with tempfile.TemporaryDirectory(prefix="agentsterm-release-e2e-") as scratch_dir:
            token_file = Path(scratch_dir) / "daemon-token.txt"
            env = dict(os.environ)
            env.update(
                {
                    "RELEASE_E2E_APK_PATH": str(app_apk.resolve()),
                    "RELEASE_E2E_MAPPING_PATH": str(mapping_file.resolve()),
                    "RELEASE_E2E_DAEMON_BINARY": str(resolved_daemon_binary.resolve()),
                    "RELEASE_E2E_CONTAINER_NAME": container_name,
                    "RELEASE_E2E_SSH_PORT": str(ssh_port),
                    "RELEASE_E2E_DAEMON_PORT": str(daemon_port),
                    "RELEASE_E2E_UPDATE_SERVER_PORT": str(update_server_port),
                    "RELEASE_E2E_EXPECTED_UPDATE_TAG": mock_official_tag,
                    "RELEASE_E2E_TOKEN_FILE": str(token_file),
                    "RELEASE_E2E_DIAGNOSTICS_DIR": str(diagnostics_dir.resolve()),
                }
            )
            unittest_cmd = build_unittest_command(allure_dir=resolved_allure_dir)
            with MockAppUpdateServer(
                port=update_server_port,
                official_tag=mock_official_tag,
            ) as update_server, AndroidPerfettoRecorder(
                output_path=resolved_trace_dir / TRACE_FILENAME,
                enabled=record_perfetto,
            ):
                proc = subprocess.run(unittest_cmd, cwd=str(repo_root), env=env, check=False)

        if proc.returncode == 0 and update_server.requests:
            print(
                f"ERROR: Official Play release build unexpectedly contacted GitHub update endpoint: "
                f"{update_server.requests}",
                file=sys.stderr,
            )
            return 1

        if proc.returncode == 0:
            return 0

        capture_failure_diagnostics(
            diagnostics_dir=diagnostics_dir,
            suite=RELEASE_E2E_DIAGNOSTICS_SUITE,
            label="release-e2e-failure",
            reason=f"release-apk-e2e suite failed (exit {proc.returncode})",
            baseline=baseline,
            wait_timeout_seconds=15,
            gradle_log=gradle_log if gradle_log.is_file() else None,
        )
        return proc.returncode or 1


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--build-only",
        action="store_true",
        help="Assemble :app:releaseE2e and :release-e2e APKs without touching the emulator or Docker VM.",
    )
    parser.add_argument(
        "--skip-build",
        action="store_true",
        help="Reuse already-built :app:releaseE2e and :release-e2e APKs instead of running Gradle.",
    )
    parser.add_argument(
        "--app-apk",
        type=Path,
        default=None,
        help="Optional prebuilt :app:releaseE2e APK path (used with --skip-build).",
    )
    parser.add_argument(
        "--mapping-file",
        type=Path,
        default=None,
        help="Optional prebuilt R8 mapping.txt path (used with --skip-build).",
    )
    parser.add_argument(
        "--helper-apk",
        type=Path,
        default=None,
        help="Optional prebuilt :release-e2e helper APK path (used with --skip-build).",
    )
    parser.add_argument(
        "--no-perfetto",
        action="store_true",
        help="Disable Android Perfetto trace recording during the Release APK E2E run.",
    )
    parser.add_argument(
        "--trace-dir",
        type=Path,
        default=None,
        help="Directory for the pulled Android Perfetto trace (defaults to APP_TRACE_DIR).",
    )
    parser.add_argument(
        "--allure-dir",
        type=Path,
        default=None,
        help="Directory where Allure 3 JSON results are written.",
    )
    parser.add_argument(
        "--daemon-binary",
        type=Path,
        default=None,
        help="Path to the static Linux x86_64 agentsterm-daemon binary.",
    )
    parser.add_argument(
        "--container-name",
        default=DEFAULT_CONTAINER_NAME,
        help="Docker VM container name started by `python3 -m infra docker-vm start`.",
    )
    parser.add_argument("--ssh-port", type=int, default=DEFAULT_SSH_PORT)
    parser.add_argument("--daemon-port", type=int, default=DEFAULT_DAEMON_PORT)
    parser.add_argument("--update-server-port", type=int, default=DEFAULT_UPDATE_SERVER_PORT)
    parser.add_argument("--mock-official-tag", default=DEFAULT_MOCK_OFFICIAL_TAG)
    args, extra = parser.parse_known_args(list(argv) if argv is not None else None)
    return run_android_release_e2e(
        extra,
        build_only=args.build_only,
        skip_build=args.skip_build,
        app_apk_path=args.app_apk,
        mapping_file_path=args.mapping_file,
        helper_apk_path=args.helper_apk,
        record_perfetto=not args.no_perfetto,
        trace_dir=args.trace_dir,
        allure_dir=args.allure_dir,
        daemon_binary=args.daemon_binary,
        container_name=args.container_name,
        ssh_port=args.ssh_port,
        daemon_port=args.daemon_port,
        update_server_port=args.update_server_port,
        mock_official_tag=args.mock_official_tag,
    )
