"""Publish versioned GitHub Releases and rolling ``latest`` / ``official`` aliases.

Python port of ``scripts/ci/publish_versioned_releases.sh``.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import time
from pathlib import Path
from typing import Any, Callable, Dict, List, Mapping, Optional, Sequence, Tuple

from infra import REPO_ROOT
from infra.gradle_retry import compute_backoff_seconds
from infra.release.version import (
    format_app_version,
    is_official_release_build,
    read_app_major_minor,
    resolve_version_code,
)

VERSIONED_TAG_RE = re.compile(r"^v(\d+)\.(\d+)\.(\d+)-[0-9a-f]+$")
BUILD_HASH_RE = re.compile(r"^[0-9a-f]{40}$")
DAEMON_BINARY_NAMES: Tuple[str, ...] = (
    "agentsterm-daemon-linux-x86_64",
    "agentsterm-daemon-linux-aarch64",
)
OFFICIAL_APK_ASSET_NAME = "AgentsTerm-release.apk"

_GH_MAX_ATTEMPTS = 5
_GH_BASE_DELAY_SECONDS = 2.0
_GH_MAX_DELAY_SECONDS = 30.0
_GH_JITTER_RATIO = 0.25

_PERMANENT_HTTP_4XX_RE = re.compile(r"\bHTTP(?:/\d(?:\.\d)?)?\s+4\d{2}\b", re.IGNORECASE)
_TRANSIENT_GH_ERROR_RE = re.compile(
    r"(?:"
    r"\bHTTP(?:/\d(?:\.\d)?)?\s+5\d{2}\b"
    r"|\b50[0234]\s+(?:internal server error|bad gateway|service unavailable|gateway timeout)\b"
    r"|\bstatus(?:\s+code)?[: ]+5\d{2}\b"
    r"|connection reset by peer"
    r"|connection refused"
    r"|broken pipe"
    r"|i/o timeout"
    r"|tls handshake timeout"
    r"|context deadline exceeded"
    r"|client\.timeout exceeded"
    r"|error connecting to\b"
    r"|temporary failure in name resolution"
    r"|unexpected eof"
    r"|server closed idle connection"
    r"|stream error:.*(?:internal_error|refused_stream|cancel)"
    r"|(?-i:(?:^|[\s:])EOF(?:\s|$))"
    r")",
    re.IGNORECASE,
)

CommandRunner = Callable[[Sequence[str], Optional[Mapping[str, str]]], subprocess.CompletedProcess]


def _sha256_file(path: Path) -> str:
    hasher = hashlib.sha256()
    with path.open("rb") as fh:
        while True:
            chunk = fh.read(65536)
            if not chunk:
                break
            hasher.update(chunk)
    return hasher.hexdigest()


def _write_sha256_file(asset_path: str) -> str:
    """Write `<hex>  <filename>\\n` to `<asset_path>.sha256` and return its path string."""
    path = Path(asset_path)
    checksum_path = f"{asset_path}.sha256"
    Path(checksum_path).write_text(f"{_sha256_file(path)}  {path.name}\n", encoding="utf-8")
    return checksum_path


def _verify_daemon_binaries(
    dist_dir: Path,
    *,
    daemon_build_hash_script: str,
    env: Mapping[str, str],
    run_cmd: CommandRunner,
) -> None:
    """Verify daemon binary checksum files and embedded build hash markers before signing."""
    verified_bytes: Dict[str, bytes] = {}
    for binary_name in DAEMON_BINARY_NAMES:
        bin_path = dist_dir / binary_name
        checksum_path = dist_dir / f"{binary_name}.sha256"
        if not bin_path.is_file():
            raise RuntimeError(f"Missing daemon binary: {bin_path}")
        if not checksum_path.is_file():
            raise RuntimeError(f"Missing daemon checksum file: {checksum_path}")

        try:
            raw_checksum = checksum_path.read_bytes().decode("utf-8")
        except (UnicodeDecodeError, OSError) as exc:
            raise RuntimeError(f"Failed to read daemon checksum file {checksum_path}: {exc}") from exc

        line = raw_checksum[:-1] if raw_checksum.endswith("\n") else raw_checksum
        match = re.fullmatch(rf"([0-9a-f]{{64}})  {re.escape(binary_name)}", line)
        if match is None:
            raise RuntimeError(f"Malformed daemon checksum file {checksum_path}: expected '<64-hex>  {binary_name}'")
        expected_sha256 = match.group(1)

        try:
            binary_bytes = bin_path.read_bytes()
        except OSError as exc:
            raise RuntimeError(f"Failed to read daemon binary {bin_path}: {exc}") from exc

        actual_sha256 = hashlib.sha256(binary_bytes).hexdigest()
        if actual_sha256 != expected_sha256:
            raise RuntimeError(
                f"Daemon checksum mismatch for {bin_path}: expected {expected_sha256}, got {actual_sha256}"
            )
        verified_bytes[binary_name] = binary_bytes

    hash_proc = _run_checked(
        [sys.executable, daemon_build_hash_script],
        env=env,
        run_cmd=run_cmd,
    )
    expected_hash = hash_proc.stdout.strip()
    if not BUILD_HASH_RE.fullmatch(expected_hash):
        raise RuntimeError(
            f"daemon_build_hash.py returned invalid build hash {expected_hash!r} (expected 40 lowercase hex chars)"
        )
    expected_marker = f"AGENTSTERM_BUILD_HASH_V1:{expected_hash}:END".encode("ascii")

    for binary_name in DAEMON_BINARY_NAMES:
        if expected_marker not in verified_bytes[binary_name]:
            bin_path = dist_dir / binary_name
            raise RuntimeError(f"Embedded build hash marker {expected_marker.decode('ascii')} missing from {bin_path}")


def _default_run_cmd(
    cmd: Sequence[str],
    env: Optional[Mapping[str, str]] = None,
) -> subprocess.CompletedProcess:
    return subprocess.run(
        list(cmd),
        env=dict(env) if env is not None else None,
        capture_output=True,
        text=True,
        check=False,
    )


def _require_env(env: Mapping[str, str], name: str, hint: Optional[str] = None) -> str:
    value = env.get(name, "")
    if not value:
        suffix = f" ({hint})" if hint else ""
        raise ValueError(f"{name} is required{suffix}")
    return value


def _format_cmd_error(cmd: Sequence[str], proc: subprocess.CompletedProcess) -> str:
    detail = (proc.stderr or proc.stdout or "").strip()
    cmd_str = " ".join(cmd[:4])
    return f"Command failed ({cmd_str}): {detail or f'exit code {proc.returncode}'}"


def _is_transient_gh_error(detail: str) -> bool:
    """Return True for retryable GitHub HTTP 5xx / network errors, never permanent 4xx errors."""
    if _PERMANENT_HTTP_4XX_RE.search(detail):
        return False
    return bool(_TRANSIENT_GH_ERROR_RE.search(detail))


def _run_checked(
    cmd: Sequence[str],
    *,
    env: Optional[Mapping[str, str]] = None,
    run_cmd: CommandRunner = _default_run_cmd,
) -> subprocess.CompletedProcess:
    proc = run_cmd(cmd, env)
    if proc.returncode != 0:
        raise RuntimeError(_format_cmd_error(cmd, proc))
    return proc


def _run_gh_with_retry(
    cmd: Sequence[str],
    *,
    env: Optional[Mapping[str, str]] = None,
    run_cmd: CommandRunner = _default_run_cmd,
    sleep_fn: Callable[[float], None] = time.sleep,
    max_attempts: int = _GH_MAX_ATTEMPTS,
    base_delay: float = _GH_BASE_DELAY_SECONDS,
    max_delay: float = _GH_MAX_DELAY_SECONDS,
    jitter_ratio: float = _GH_JITTER_RATIO,
    rng: Optional[Callable[[], float]] = None,
) -> subprocess.CompletedProcess:
    """Run a ``gh`` command and retry transient HTTP 5xx / connection errors with backoff."""
    if max_attempts < 1:
        raise ValueError(f"max_attempts must be >= 1, got {max_attempts}")
    cmd_str = " ".join(cmd[:4])
    for attempt in range(1, max_attempts + 1):
        proc = run_cmd(cmd, env)
        if proc.returncode == 0:
            return proc
        detail = (proc.stderr or proc.stdout or "").strip()
        if not _is_transient_gh_error(detail) or attempt == max_attempts:
            return proc
        delay = compute_backoff_seconds(
            attempt,
            base_delay=base_delay,
            max_delay=max_delay,
            jitter_ratio=jitter_ratio,
            rng=rng,
        )
        print(
            f"Transient GitHub error running ({cmd_str}) "
            f"(attempt {attempt}/{max_attempts}): {detail}; retrying in {delay:.1f}s...",
            file=sys.stderr,
            flush=True,
        )
        sleep_fn(delay)
    raise AssertionError("unreachable")


def _run_gh_checked(
    cmd: Sequence[str],
    *,
    env: Optional[Mapping[str, str]] = None,
    run_cmd: CommandRunner = _default_run_cmd,
    sleep_fn: Callable[[float], None] = time.sleep,
) -> subprocess.CompletedProcess:
    proc = _run_gh_with_retry(cmd, env=env, run_cmd=run_cmd, sleep_fn=sleep_fn)
    if proc.returncode != 0:
        raise RuntimeError(_format_cmd_error(cmd, proc))
    return proc


def _run_gh_probe(
    cmd: Sequence[str],
    *,
    env: Optional[Mapping[str, str]] = None,
    run_cmd: CommandRunner = _default_run_cmd,
    sleep_fn: Callable[[float], None] = time.sleep,
) -> bool:
    """Return True if a ``gh`` resource exists, False if absent, raising on exhausted transient errors."""
    proc = _run_gh_with_retry(cmd, env=env, run_cmd=run_cmd, sleep_fn=sleep_fn)
    if proc.returncode == 0:
        return True
    detail = (proc.stderr or proc.stdout or "").strip()
    if _is_transient_gh_error(detail):
        raise RuntimeError(_format_cmd_error(cmd, proc))
    return False


def _extract_existing_releases(
    raw_output: str,
) -> List[Tuple[str, bool]]:
    """Parse ``gh api`` releases JSON (flat or ``--paginate --slurp`` pages) into ``(tag, has_official_apk)`` pairs."""
    text = raw_output.strip()
    if not text:
        return []
    parsed: Any = json.loads(text)
    if not isinstance(parsed, list):
        return []

    items: List[Dict[str, Any]] = []
    for entry in parsed:
        if isinstance(entry, list):
            items.extend(item for item in entry if isinstance(item, dict))
        elif isinstance(entry, dict):
            items.append(entry)

    results: List[Tuple[str, bool]] = []
    for item in items:
        if item.get("draft"):
            continue
        tag = str(item.get("tag_name") or "").strip()
        if not tag:
            continue
        assets = item.get("assets")
        has_official = isinstance(assets, list) and any(
            isinstance(asset, dict) and asset.get("name") == OFFICIAL_APK_ASSET_NAME for asset in assets
        )
        results.append((tag, has_official))
    return results


def compute_release_position(
    existing_releases: Sequence[Tuple[str, bool]],
    current_run_number: int,
) -> Tuple[bool, bool, Optional[str]]:
    """Compute ``(is_newest, is_newest_official, prev_tag)`` from existing non-draft releases."""
    existing_versioned: List[Tuple[int, str]] = []
    existing_official: List[Tuple[int, str]] = []

    for tag, has_official in existing_releases:
        match = VERSIONED_TAG_RE.match(tag)
        if match is None:
            continue
        run_num = int(match.group(3))
        existing_versioned.append((run_num, tag))
        if has_official:
            existing_official.append((run_num, tag))

    is_newest = not any(run_num > current_run_number for run_num, _ in existing_versioned)
    is_newest_official = not any(run_num > current_run_number for run_num, _ in existing_official)

    earlier = [(run_num, tag) for run_num, tag in existing_versioned if run_num < current_run_number]
    prev_tag = max(earlier, key=lambda item: item[0])[1] if earlier else None
    return is_newest, is_newest_official, prev_tag


def _build_versioned_notes(
    *,
    is_official: bool,
    short_sha: str,
    version: str,
    run_number: str,
    repo: str,
    run_id: str,
) -> str:
    if is_official:
        return (
            "Verified Android official release APK/AAB, debug APK, and static Linux Rust VM daemon binaries "
            f"automatically built and tested on green `main` commit `{short_sha}`.\n\n"
            f"- **Version:** `{version}` (`versionCode={run_number}`)\n"
            "- **Official Google Play release build:** `AgentsTerm-release.aab` & `AgentsTerm-release.apk` "
            "(+ `.sha256`, non-debug, profileable, signed with the release key)\n"
            "- **Static Rust VM daemon:** `agentsterm-daemon-linux-x86_64` & "
            "`agentsterm-daemon-linux-aarch64` (+ `.sha256` & `.sha256.sig`)\n"
            "- **Build & unit tests:** passed\n"
            "- **Android Emulator, Release APK & Docker VM E2E tests:** passed\n"
            f"- **CI run:** https://github.com/{repo}/actions/runs/{run_id}\n\n"
            "### Install on Android\n"
            "1. Upload `AgentsTerm-release.aab` to Google Play Console (or download `AgentsTerm-release.apk` directly: "
            f"https://github.com/{repo}/releases/download/official/AgentsTerm-release.apk).\n"
            "2. Open the downloaded APK and allow installing from your browser/files app if prompted.\n\n"
            "`AgentsTerm-debug.apk` is the debug build of the same commit. "
            "It installs as a separate app next to the official one.\n"
        )
    return (
        "Verified Android debug APK and static Linux Rust VM daemon binaries "
        f"automatically built and tested on green `main` commit `{short_sha}`.\n\n"
        f"- **Version:** `{version}` (`versionCode={run_number}`)\n"
        "- **Static Rust VM daemon:** `agentsterm-daemon-linux-x86_64` & "
        "`agentsterm-daemon-linux-aarch64` (+ `.sha256` & `.sha256.sig`)\n"
        "- **Build & unit tests:** passed\n"
        "- **Android Emulator, Release APK & Docker VM E2E tests:** passed\n"
        f"- **CI run:** https://github.com/{repo}/actions/runs/{run_id}\n\n"
        "### Install on Android\n"
        "1. Download `AgentsTerm-debug.apk` directly on your Android phone "
        f"(always-latest link: https://github.com/{repo}/releases/latest/download/AgentsTerm-debug.apk).\n"
        "2. Open the downloaded APK and allow installing from your browser/files app if prompted.\n"
    )


def _build_official_alias_notes(
    *,
    tag: str,
    short_sha: str,
    version: str,
    run_number: str,
    repo: str,
    run_id: str,
) -> str:
    return (
        f"Rolling alias pointing to the newest official release build [`{tag}`](https://github.com/{repo}/releases/tag/{tag}).\n\n"
        "Verified signed non-debug Android release APK and Play Store AAB automatically built and tested on green "
        f"`main` commit `{short_sha}`.\n\n"
        f"- **Version:** `{version}` (`versionCode={run_number}`)\n"
        "- **Assets:** `AgentsTerm-release.aab`, `AgentsTerm-release.apk` (+ `.sha256`, non-debug, profileable, "
        "signed with the release key) & `official-release-tag.txt` (pinned release tag metadata)\n"
        "- **Pinned VM daemon:** bootstraps and verifies signed `agentsterm-daemon-linux-x86_64` / "
        f"`agentsterm-daemon-linux-aarch64` (+ `.sha256` & `.sha256.sig`) from [`{tag}`](https://github.com/{repo}/releases/tag/{tag})\n"
        "- **Verification:** build & unit tests, Android Emulator E2E, Release APK E2E, and Docker VM E2E passed\n"
        f"- **CI run:** https://github.com/{repo}/actions/runs/{run_id}\n\n"
        "### Install on Android\n"
        "1. Upload `AgentsTerm-release.aab` to Google Play Console (always the newest official bundle: "
        f"https://github.com/{repo}/releases/download/official/AgentsTerm-release.aab), "
        "or download `AgentsTerm-release.apk` "
        f"(https://github.com/{repo}/releases/download/official/AgentsTerm-release.apk).\n"
        "2. Open the downloaded APK and allow installing from your browser/files app if prompted.\n"
    )


def publish_releases(
    *,
    env: Optional[Mapping[str, str]] = None,
    run_cmd: CommandRunner = _default_run_cmd,
    sleep_fn: Callable[[float], None] = time.sleep,
) -> int:
    """Sign checksums, stage APK/daemon assets, and publish versioned + rolling GitHub Releases."""
    environ: Dict[str, str] = dict(os.environ if env is None else env)
    try:
        app_major_minor = read_app_major_minor(env=environ)
        is_official = is_official_release_build(env=environ)
        github_sha = _require_env(environ, "GITHUB_SHA")
        github_run_id = _require_env(environ, "GITHUB_RUN_ID")
        run_number_str = resolve_version_code(_require_env(environ, "GITHUB_RUN_NUMBER"), env=environ)
        github_repo = _require_env(environ, "GITHUB_REPOSITORY")
        _require_env(
            environ,
            "DAEMON_RELEASE_SIGNING_KEY",
            "configure in main-only release-signing GitHub Environment",
        )
        run_number = int(run_number_str)
    except (ValueError, OSError) as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1

    daemon_build_hash_script = environ.get("DAEMON_BUILD_HASH_SCRIPT") or str(
        REPO_ROOT / "scripts" / "daemon_build_hash.py"
    )
    signing_script = environ.get("RELEASE_SIGNING_SCRIPT") or str(REPO_ROOT / "scripts" / "release_signing.py")
    signing_pubkey = environ.get("RELEASE_SIGNING_PUBKEY_FILE") or str(
        REPO_ROOT / "daemon" / "src" / "release_signing.pub"
    )

    try:
        _verify_daemon_binaries(
            Path("dist"),
            daemon_build_hash_script=daemon_build_hash_script,
            env=environ,
            run_cmd=run_cmd,
        )
        _run_checked(
            [
                sys.executable,
                signing_script,
                "sign",
                "--key-env",
                "DAEMON_RELEASE_SIGNING_KEY",
                "--expect-pubkey-file",
                signing_pubkey,
                "dist/agentsterm-daemon-linux-x86_64.sha256",
                "dist/agentsterm-daemon-linux-aarch64.sha256",
            ],
            env=environ,
            run_cmd=run_cmd,
        )
    except RuntimeError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1

    short_sha = github_sha[:7]
    version = format_app_version(app_major_minor, run_number_str, github_sha)
    tag = f"v{version}"
    stable_apk = "dist/AgentsTerm-debug.apk"
    versioned_apk = f"dist/AgentsTerm-{tag}-debug.apk"
    shutil.copy2("dist/app-debug.apk", stable_apk)
    shutil.copy2("dist/app-debug.apk", versioned_apk)
    stable_apk_sha = _write_sha256_file(stable_apk)
    versioned_apk_sha = _write_sha256_file(versioned_apk)

    official_apk = "dist/AgentsTerm-release.apk"
    official_apk_sha = f"{official_apk}.sha256"
    official_versioned_apk = f"dist/AgentsTerm-{tag}-release.apk"
    official_aab = "dist/AgentsTerm-release.aab"
    official_aab_sha = f"{official_aab}.sha256"
    official_versioned_aab = f"dist/AgentsTerm-{tag}-release.aab"
    official_mapping = f"dist/AgentsTerm-{tag}-mapping.txt"
    official_tag_file = "dist/official-release-tag.txt"
    official_assets: List[str] = []

    if is_official:
        if not Path("dist/app-release.apk").is_file():
            print(
                f"ERROR: {app_major_minor} is the official release series but dist/app-release.apk is missing",
                file=sys.stderr,
            )
            return 1
        if not Path("dist/app-release.aab").is_file():
            print(
                f"ERROR: {app_major_minor} is the official release series but dist/app-release.aab is missing",
                file=sys.stderr,
            )
            return 1
        mapping_src = Path("dist/mapping.txt")
        if not mapping_src.is_file() or mapping_src.stat().st_size <= 0:
            print(
                f"ERROR: {app_major_minor} is the official release series but dist/mapping.txt is missing or empty",
                file=sys.stderr,
            )
            return 1
        shutil.copy2("dist/app-release.apk", official_apk)
        shutil.copy2("dist/app-release.apk", official_versioned_apk)
        shutil.copy2("dist/app-release.aab", official_aab)
        shutil.copy2("dist/app-release.aab", official_versioned_aab)
        shutil.copy2(mapping_src, official_mapping)
        official_apk_sha = _write_sha256_file(official_apk)
        official_versioned_apk_sha = _write_sha256_file(official_versioned_apk)
        official_aab_sha = _write_sha256_file(official_aab)
        official_versioned_aab_sha = _write_sha256_file(official_versioned_aab)
        official_assets = [
            official_apk,
            official_apk_sha,
            official_versioned_apk,
            official_versioned_apk_sha,
            official_aab,
            official_aab_sha,
            official_versioned_aab,
            official_versioned_aab_sha,
            official_mapping,
        ]

    assets: List[str] = [
        stable_apk,
        stable_apk_sha,
        versioned_apk,
        versioned_apk_sha,
        *official_assets,
        "dist/agentsterm-daemon-linux-x86_64",
        "dist/agentsterm-daemon-linux-x86_64.sha256",
        "dist/agentsterm-daemon-linux-x86_64.sha256.sig",
        "dist/agentsterm-daemon-linux-aarch64",
        "dist/agentsterm-daemon-linux-aarch64.sha256",
        "dist/agentsterm-daemon-linux-aarch64.sha256.sig",
    ]

    try:
        releases_proc = _run_gh_checked(
            ["gh", "api", "--paginate", "--slurp", f"repos/{github_repo}/releases?per_page=100"],
            env=environ,
            run_cmd=run_cmd,
            sleep_fn=sleep_fn,
        )
        existing_releases = _extract_existing_releases(releases_proc.stdout)
    except (RuntimeError, json.JSONDecodeError) as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1

    is_newest, is_newest_official, prev_tag = compute_release_position(existing_releases, run_number)
    latest_flag = "--latest" if is_newest else "--latest=false"
    notes = _build_versioned_notes(
        is_official=is_official,
        short_sha=short_sha,
        version=version,
        run_number=run_number_str,
        repo=github_repo,
        run_id=github_run_id,
    )

    try:
        if _run_gh_probe(
            ["gh", "release", "view", tag, "--repo", github_repo],
            env=environ,
            run_cmd=run_cmd,
            sleep_fn=sleep_fn,
        ):
            _run_gh_checked(
                ["gh", "release", "upload", tag, *assets, "--clobber", "--repo", github_repo],
                env=environ,
                run_cmd=run_cmd,
                sleep_fn=sleep_fn,
            )
            _run_gh_checked(
                [
                    "gh",
                    "release",
                    "edit",
                    tag,
                    "--title",
                    f"AgentsTerm {tag}",
                    "--notes",
                    notes,
                    latest_flag,
                    "--repo",
                    github_repo,
                ],
                env=environ,
                run_cmd=run_cmd,
                sleep_fn=sleep_fn,
            )
        else:
            notes_args = ["--generate-notes", "--notes", notes]
            if prev_tag:
                notes_args.extend(["--notes-start-tag", prev_tag])
            _run_gh_checked(
                [
                    "gh",
                    "release",
                    "create",
                    tag,
                    *assets,
                    "--target",
                    github_sha,
                    "--title",
                    f"AgentsTerm {tag}",
                    *notes_args,
                    latest_flag,
                    "--repo",
                    github_repo,
                ],
                env=environ,
                run_cmd=run_cmd,
                sleep_fn=sleep_fn,
            )

        if is_newest:
            if _run_gh_probe(
                ["gh", "api", f"repos/{github_repo}/git/ref/tags/latest"],
                env=environ,
                run_cmd=run_cmd,
                sleep_fn=sleep_fn,
            ):
                _run_gh_checked(
                    [
                        "gh",
                        "api",
                        f"repos/{github_repo}/git/refs/tags/latest",
                        "-X",
                        "PATCH",
                        "-f",
                        f"sha={github_sha}",
                        "-F",
                        "force=true",
                    ],
                    env=environ,
                    run_cmd=run_cmd,
                    sleep_fn=sleep_fn,
                )

            if _run_gh_probe(
                ["gh", "release", "view", "latest", "--repo", github_repo],
                env=environ,
                run_cmd=run_cmd,
                sleep_fn=sleep_fn,
            ):
                rolling_notes = (
                    f"Rolling alias pointing to verified release [`{tag}`](https://github.com/{github_repo}/releases/tag/{tag}).\n\n"
                    f"{notes}\n"
                )
                _run_gh_checked(
                    [
                        "gh",
                        "release",
                        "upload",
                        "latest",
                        stable_apk,
                        stable_apk_sha,
                        "dist/agentsterm-daemon-linux-x86_64",
                        "dist/agentsterm-daemon-linux-x86_64.sha256",
                        "dist/agentsterm-daemon-linux-x86_64.sha256.sig",
                        "dist/agentsterm-daemon-linux-aarch64",
                        "dist/agentsterm-daemon-linux-aarch64.sha256",
                        "dist/agentsterm-daemon-linux-aarch64.sha256.sig",
                        "--clobber",
                        "--repo",
                        github_repo,
                    ],
                    env=environ,
                    run_cmd=run_cmd,
                    sleep_fn=sleep_fn,
                )
                _run_gh_checked(
                    [
                        "gh",
                        "release",
                        "edit",
                        "latest",
                        "--title",
                        f"AgentsTerm Rolling Latest ({tag})",
                        "--notes",
                        rolling_notes,
                        "--latest=false",
                        "--repo",
                        github_repo,
                    ],
                    env=environ,
                    run_cmd=run_cmd,
                    sleep_fn=sleep_fn,
                )

        if is_official and is_newest_official:
            Path(official_tag_file).write_text(f"{tag}\n", encoding="utf-8")
            official_notes = _build_official_alias_notes(
                tag=tag,
                short_sha=short_sha,
                version=version,
                run_number=run_number_str,
                repo=github_repo,
                run_id=github_run_id,
            )
            official_exists = _run_gh_probe(
                ["gh", "release", "view", "official", "--repo", github_repo],
                env=environ,
                run_cmd=run_cmd,
                sleep_fn=sleep_fn,
            )
            official_ref_exists = _run_gh_probe(
                ["gh", "api", f"repos/{github_repo}/git/ref/tags/official"],
                env=environ,
                run_cmd=run_cmd,
                sleep_fn=sleep_fn,
            )

            if official_exists:
                if official_ref_exists:
                    _run_gh_checked(
                        [
                            "gh",
                            "api",
                            f"repos/{github_repo}/git/refs/tags/official",
                            "-X",
                            "PATCH",
                            "-f",
                            f"sha={github_sha}",
                            "-F",
                            "force=true",
                        ],
                        env=environ,
                        run_cmd=run_cmd,
                        sleep_fn=sleep_fn,
                    )
                else:
                    _run_gh_checked(
                        [
                            "gh",
                            "api",
                            f"repos/{github_repo}/git/refs",
                            "-X",
                            "POST",
                            "-f",
                            "ref=refs/tags/official",
                            "-f",
                            f"sha={github_sha}",
                        ],
                        env=environ,
                        run_cmd=run_cmd,
                        sleep_fn=sleep_fn,
                    )
                _run_gh_checked(
                    [
                        "gh",
                        "release",
                        "upload",
                        "official",
                        official_apk,
                        official_apk_sha,
                        official_aab,
                        official_aab_sha,
                        official_tag_file,
                        "--clobber",
                        "--repo",
                        github_repo,
                    ],
                    env=environ,
                    run_cmd=run_cmd,
                    sleep_fn=sleep_fn,
                )
                _run_gh_checked(
                    [
                        "gh",
                        "release",
                        "edit",
                        "official",
                        "--title",
                        f"AgentsTerm Official Release ({tag})",
                        "--notes",
                        official_notes,
                        "--latest=false",
                        "--repo",
                        github_repo,
                    ],
                    env=environ,
                    run_cmd=run_cmd,
                    sleep_fn=sleep_fn,
                )
            else:
                if official_ref_exists:
                    _run_gh_checked(
                        [
                            "gh",
                            "api",
                            f"repos/{github_repo}/git/refs/tags/official",
                            "-X",
                            "PATCH",
                            "-f",
                            f"sha={github_sha}",
                            "-F",
                            "force=true",
                        ],
                        env=environ,
                        run_cmd=run_cmd,
                        sleep_fn=sleep_fn,
                    )
                _run_gh_checked(
                    [
                        "gh",
                        "release",
                        "create",
                        "official",
                        official_apk,
                        official_apk_sha,
                        official_aab,
                        official_aab_sha,
                        official_tag_file,
                        "--target",
                        github_sha,
                        "--title",
                        f"AgentsTerm Official Release ({tag})",
                        "--notes",
                        official_notes,
                        "--latest=false",
                        "--repo",
                        github_repo,
                    ],
                    env=environ,
                    run_cmd=run_cmd,
                    sleep_fn=sleep_fn,
                )
    except RuntimeError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1

    github_output = environ.get("GITHUB_OUTPUT", "").strip()
    if github_output:
        with Path(github_output).open("a", encoding="utf-8") as fh:
            fh.write(f"is_newest_official={'true' if (is_official and is_newest_official) else 'false'}\n")
            fh.write(f"release_tag={tag}\n")

    return 0


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(
        description="Sign daemon checksums and publish versioned + rolling GitHub Releases."
    )
    parser.parse_args(list(argv) if argv is not None else None)
    return publish_releases()
