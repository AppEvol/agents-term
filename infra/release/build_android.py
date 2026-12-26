"""Android debug/unit build and signed official release APK build orchestrators.

Python port of:
- ``scripts/ci/build_and_unit_test.sh``
- ``scripts/ci/build_official_release_apk.sh``
"""

from __future__ import annotations

import argparse
import base64
import binascii
import os
import re
import subprocess
import sys
from pathlib import Path
from typing import Dict, Mapping, Optional, Sequence

from infra import REPO_ROOT
from infra.gradle_retry import run_gradle_with_429_retry
from infra.release import verify_apk
from infra.release.version import format_app_version, read_app_major_minor, resolve_version_code

SECRETS_HINT = "add it to the release-signing GitHub Environment; see 'Official Release Builds' in docs/development.md"

# Keep composeCompilerReports enabled across every debug compile/assemble/test invocation so
# Compose library modules share one `compileDebugKotlin` Gradle build cache key (`full-v1`).
# Report/metric flags only emit text files under `build/compose_compiler/debug/` and do not
# alter packaged APK contents.
COMPOSE_COMPILER_REPORTS_ARG = "-Pagentsterm.composeCompilerReports=true"

# Exclude :microbenchmark here because its only source set is release androidTest, which requires
# analyzing the release variant. CI runs :microbenchmark:projectHealth separately without ignoring
# release so :app and the library modules avoid compiling release/benchmark/releaseE2e redundantly.
GRADLE_LINT_AND_HEALTH_TASKS = (
    "lintAllDebug",
    "buildHealthDebug",
    "-Pdependency.analysis.android.ignored.variants=release,releaseE2e,benchmark,benchmarkProfile",
    "--stacktrace",
)

GRADLE_BUILD_AND_UNIT_TASKS = (
    "lintAllDebug",
    ":app:assembleDebug",
    "buildHealthDebug",
    "-Pdependency.analysis.android.ignored.variants=release,releaseE2e,benchmark,benchmarkProfile",
    COMPOSE_COMPILER_REPORTS_ARG,
    "--stacktrace",
)

GRADLE_COMPOSE_REPORT_TASKS = (
    ":app:compileDebugKotlin",
    ":ui-markdown:compileDebugKotlin",
    ":feature-terminal:compileDebugKotlin",
    COMPOSE_COMPILER_REPORTS_ARG,
    "--stacktrace",
)

GRADLE_DEBUG_APK_TASKS = (
    ":app:assembleDebug",
    COMPOSE_COMPILER_REPORTS_ARG,
    "--stacktrace",
)

GRADLE_MICROBENCHMARK_HEALTH_TASKS = (
    ":microbenchmark:projectHealth",
    "--stacktrace",
)

GRADLE_UNIT_TEST_ARGS = (COMPOSE_COMPILER_REPORTS_ARG,)


def _require_env(env: Mapping[str, str], name: str, hint: Optional[str] = None) -> str:
    value = env.get(name, "")
    if not value:
        suffix = f" ({hint})" if hint else ""
        raise ValueError(f"{name} is required{suffix}")
    return value


def _with_repo_pythonpath(env: Dict[str, str]) -> Dict[str, str]:
    updated = dict(env)
    existing = updated.get("PYTHONPATH", "")
    repo_str = str(REPO_ROOT)
    updated["PYTHONPATH"] = f"{repo_str}:{existing}" if existing else repo_str
    return updated


def _stable_dev_env(env: Mapping[str, str]) -> Dict[str, str]:
    """Return a copy of ``env`` with per-run version/daemon pin overrides stripped for cache stability."""
    stable = dict(env)
    for key in (
        "APP_VERSION_CODE",
        "APP_VERSION_NAME",
        "AGENTSTERM_DAEMON_RELEASE_BASE_URL",
        "AGENTSTERM_EXPECTED_DAEMON_RELEASE_TAG",
    ):
        stable.pop(key, None)
    return stable


def build_android_lint_main(argv: Optional[Sequence[str]] = None) -> int:
    """Run Android Lint and Gradle dependency hygiene checks with stable dev BuildConfig defaults."""
    parser = argparse.ArgumentParser(description="Run Android Lint (lintAllDebug) and Gradle dependency health checks.")
    parser.parse_args(list(argv) if argv is not None else None)

    env = _stable_dev_env(os.environ)
    lint_code, _ = run_gradle_with_429_retry(["gradle", *GRADLE_LINT_AND_HEALTH_TASKS], env=env)
    if lint_code != 0:
        return lint_code

    micro_health_code, _ = run_gradle_with_429_retry(["gradle", *GRADLE_MICROBENCHMARK_HEALTH_TASKS], env=env)
    return micro_health_code


def build_android_unit_main(argv: Optional[Sequence[str]] = None) -> int:
    """Build the Android debug APK, run Compose stability + JVM unit tests (and optionally lint)."""
    parser = argparse.ArgumentParser(
        description="Compute APK version/daemon pin env, run Android unit tests, Compose stability, and debug assembly."
    )
    parser.add_argument(
        "--skip-lint",
        action="store_true",
        help="Skip lintAllDebug and buildHealth checks (when run in a parallel CI job).",
    )
    parser.add_argument(
        "--apk-only",
        action="store_true",
        help=(
            "Assemble only the debug APK without running lint, Compose stability, or JVM unit tests "
            "(used on main when reusing verified merge_group CI results)."
        ),
    )
    args = parser.parse_args(list(argv) if argv is not None else None)

    raw_env = dict(os.environ)
    try:
        major_minor = read_app_major_minor(env=raw_env)
        publish_release = raw_env.get("PUBLISH_RELEASE") or "false"

        stable_env = _stable_dev_env(raw_env)
        apk_env = dict(stable_env)
        if publish_release == "true":
            version_code = resolve_version_code(_require_env(raw_env, "APP_VERSION_CODE"), env=raw_env)
            sha_full = _require_env(raw_env, "GITHUB_SHA_FULL")
            github_repo = _require_env(raw_env, "GITHUB_REPOSITORY", "when PUBLISH_RELEASE=true")
            app_version_name = format_app_version(major_minor, version_code, sha_full)
            release_tag = f"v{app_version_name}"
            base_url = f"https://github.com/{github_repo}/releases/download/{release_tag}"
            apk_env["APP_VERSION_CODE"] = version_code
            apk_env["APP_VERSION_NAME"] = app_version_name
            apk_env["AGENTSTERM_DAEMON_RELEASE_BASE_URL"] = base_url
            apk_env["AGENTSTERM_EXPECTED_DAEMON_RELEASE_TAG"] = release_tag
            print(f"Building release APK pinned to daemon release {base_url}", flush=True)
        else:
            version_code = "1"
            app_version_name = major_minor
    except (ValueError, OSError) as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1

    print(f"Building AgentsTerm {app_version_name} (versionCode={version_code})", flush=True)

    if args.apk_only:
        apk_code, _ = run_gradle_with_429_retry(["gradle", *GRADLE_DEBUG_APK_TASKS], env=apk_env)
        return apk_code

    # Always run unit tests, lint (when enabled), and Compose stability under stable dev BuildConfig
    # defaults so main publish runs hit Gradle caches and populate PR-reusable cache entries.
    if args.skip_lint:
        first_tasks = GRADLE_COMPOSE_REPORT_TASKS if publish_release == "true" else GRADLE_DEBUG_APK_TASKS
    elif publish_release == "true":
        first_tasks = (*GRADLE_LINT_AND_HEALTH_TASKS[:-1], *GRADLE_COMPOSE_REPORT_TASKS)
    else:
        first_tasks = GRADLE_BUILD_AND_UNIT_TASKS
    gradle_code, _ = run_gradle_with_429_retry(["gradle", *first_tasks], env=stable_env)
    if gradle_code != 0:
        return gradle_code

    compose_proc = subprocess.run(
        [sys.executable, str(REPO_ROOT / "scripts" / "check_compose_stability.py"), "--root", str(Path.cwd())],
        env=_with_repo_pythonpath(stable_env),
        check=False,
    )
    if compose_proc.returncode != 0:
        return compose_proc.returncode

    if not args.skip_lint:
        micro_health_code, _ = run_gradle_with_429_retry(
            ["gradle", *GRADLE_MICROBENCHMARK_HEALTH_TASKS],
            env=stable_env,
        )
        if micro_health_code != 0:
            return micro_health_code

    # Reuse the composeCompilerReports mode and stable dev defaults so Compose modules stay
    # UP-TO-DATE instead of recompiling compileDebugKotlin a second time for unit tests.
    unit_proc = subprocess.run(
        [sys.executable, "-m", "infra", "android-retries", "android-unit", *GRADLE_UNIT_TEST_ARGS],
        env=_with_repo_pythonpath(stable_env),
        check=False,
    )
    if unit_proc.returncode != 0:
        return unit_proc.returncode

    if publish_release == "true":
        # Stamp per-run version/daemon release pin only on the final publishable debug APK so
        # all library modules stay UP-TO-DATE and unit/lint caches remain reusable across PRs.
        apk_code, _ = run_gradle_with_429_retry(["gradle", *GRADLE_DEBUG_APK_TASKS], env=apk_env)
        return apk_code

    return 0


def _write_private_keystore(keystore_path: Path, encoded_base64: str) -> None:
    compact = re.sub(r"[ \t\r\n]+", "", encoded_base64)
    try:
        raw_bytes = base64.b64decode(compact, validate=True)
    except binascii.Error as exc:
        raise ValueError(f"Failed to base64-decode RELEASE_KEYSTORE_BASE64: {exc}") from exc

    keystore_path.parent.mkdir(parents=True, exist_ok=True)
    fd = os.open(str(keystore_path), os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    try:
        with os.fdopen(fd, "wb") as fh:
            fh.write(raw_bytes)
    except BaseException:
        if keystore_path.exists():
            keystore_path.unlink()
        raise
    os.chmod(keystore_path, 0o600)


def build_release_apk_main(argv: Optional[Sequence[str]] = None) -> int:
    """Build and verify the official signed non-debug release APK."""
    parser = argparse.ArgumentParser(
        description="Build the official signed non-debug Android release APK and verify its security invariants."
    )
    parser.parse_args(list(argv) if argv is not None else None)

    env = dict(os.environ)
    try:
        major_minor = read_app_major_minor(env=env)
        version_code = resolve_version_code(_require_env(env, "APP_VERSION_CODE"), env=env)
        sha_full = _require_env(env, "GITHUB_SHA_FULL")
        github_repo = _require_env(env, "GITHUB_REPOSITORY")
        runner_temp = _require_env(env, "RUNNER_TEMP")
        keystore_b64 = _require_env(env, "RELEASE_KEYSTORE_BASE64", SECRETS_HINT)
        _require_env(env, "STORE_PASSWORD", SECRETS_HINT)
        _require_env(env, "KEY_PASSWORD", SECRETS_HINT)
        baseline_profile_dir = _require_env(
            env,
            "AGENTSTERM_BASELINE_PROFILE_DIR",
            "CI-generated baseline-profile artifact",
        )
    except (ValueError, OSError) as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1

    baseline_prof_path = Path(baseline_profile_dir) / "baseline-prof.txt"
    if not baseline_prof_path.is_file() or baseline_prof_path.stat().st_size <= 0:
        print(f"ERROR: Missing or empty {baseline_prof_path}", file=sys.stderr)
        return 1

    keystore_path = Path(runner_temp) / "release-keystore.jks"
    try:
        try:
            _write_private_keystore(keystore_path, keystore_b64)
        except (ValueError, OSError) as exc:
            print(f"ERROR: {exc}", file=sys.stderr)
            return 1

        app_version_name = format_app_version(major_minor, version_code, sha_full)
        release_tag = f"v{app_version_name}"
        env["KEYSTORE_PATH"] = str(keystore_path)
        env["APP_VERSION_CODE"] = version_code
        env["APP_VERSION_NAME"] = app_version_name
        env["AGENTSTERM_DAEMON_RELEASE_BASE_URL"] = f"https://github.com/{github_repo}/releases/download/{release_tag}"
        env["AGENTSTERM_EXPECTED_DAEMON_RELEASE_TAG"] = release_tag

        print(
            f"Building official release APK & AAB AgentsTerm {app_version_name} (versionCode={version_code})",
            flush=True,
        )
        gradle_code, _ = run_gradle_with_429_retry(
            [
                "gradle",
                ":app:assembleRelease",
                ":app:bundleRelease",
                f"-Pagentsterm.baselineProfileDir={baseline_profile_dir}",
                "--stacktrace",
            ],
            env=env,
        )
        if gradle_code != 0:
            return gradle_code

        apk_path = "android/app/build/outputs/apk/release/app-release.apk"
        aab_path = "android/app/build/outputs/bundle/release/app-release.aab"
        mapping_path = "android/app/build/outputs/mapping/release/mapping.txt"
        return verify_apk.main(
            [
                apk_path,
                "--aab",
                aab_path,
                "--require-baseline-profile",
                "--mapping-file",
                mapping_path,
            ]
        )
    finally:
        if keystore_path.exists():
            keystore_path.unlink()
