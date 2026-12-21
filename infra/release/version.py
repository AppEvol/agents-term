"""Version file parsing, official-release determination, and CI version environment helpers.

Python port of the release version helpers formerly in ``scripts/ci/``:
- ``read_version_file.sh``
- ``read_app_major_minor.sh``
- ``is_official_release_build.sh``
- ``set_build_version_env.sh``
"""

from __future__ import annotations

import argparse
import os
import re
import sys
from pathlib import Path
from typing import List, Mapping, Optional, Sequence, Tuple

from infra import REPO_ROOT

VALID_VERSION_KEYS = frozenset({"version", "official_release"})
_MAJOR_MINOR_RE = re.compile(r"^[0-9]+\.[0-9]+$")


def _resolve_version_file(env: Mapping[str, str], version_file: Optional[Path] = None) -> Path:
    if version_file is not None:
        return Path(version_file)
    override = env.get("VERSION_FILE", "").strip()
    if override:
        return Path(override)
    return REPO_ROOT / "VERSION"


def _parse_major_minor(value: str) -> Tuple[int, int]:
    major_str, minor_str = value.split(".", 1)
    return int(major_str, 10), int(minor_str, 10)


def read_version_setting(key: str, version_file: Optional[Path] = None) -> str:
    """Read and validate one ``<major>.<minor>`` setting from the VERSION file."""
    if key not in VALID_VERSION_KEYS:
        raise ValueError(f"Unknown VERSION key '{key}' (expected version or official_release)")

    path = _resolve_version_file(os.environ, version_file)
    if not path.is_file():
        raise FileNotFoundError(f"{path} was not found")

    line_re = re.compile(rf"^\s*{re.escape(key)}\s*=(.*)$")
    matches: List[str] = []
    for line in path.read_text(encoding="utf-8").splitlines():
        match = line_re.match(line)
        if match is not None:
            cleaned = re.sub(r"[ \t\r]+", "", match.group(1))
            matches.append(cleaned)

    if not matches or (len(matches) == 1 and not matches[0]):
        raise ValueError(f"{path} has no '{key}=<major>.<minor>' line")
    if len(matches) != 1:
        raise ValueError(f"{path} sets '{key}' more than once")

    value = matches[0]
    if not _MAJOR_MINOR_RE.match(value):
        raise ValueError(f"Invalid {key} '{value}' in {path} (expected <major>.<minor>)")
    return value


def read_app_major_minor(
    env: Optional[Mapping[str, str]] = None,
    version_file: Optional[Path] = None,
) -> str:
    """Return the ``<major>.<minor>`` series from ``APP_MAJOR_MINOR`` or VERSION."""
    environ = os.environ if env is None else env
    override = environ.get("APP_MAJOR_MINOR", "")
    if override:
        if not _MAJOR_MINOR_RE.match(override):
            raise ValueError(f"Invalid APP_MAJOR_MINOR '{override}' (expected <major>.<minor>)")
        return override
    resolved = _resolve_version_file(environ, version_file)
    return read_version_setting("version", version_file=resolved)


def is_official_release_build(
    env: Optional[Mapping[str, str]] = None,
    version_file: Optional[Path] = None,
) -> bool:
    """Return True when ``official_release`` equals ``version``; raise if ahead."""
    environ = os.environ if env is None else env
    resolved = _resolve_version_file(environ, version_file)
    app_major_minor = read_app_major_minor(env=environ, version_file=resolved)

    official_override = environ.get("OFFICIAL_RELEASE", "")
    if official_override:
        if not _MAJOR_MINOR_RE.match(official_override):
            raise ValueError(f"Invalid OFFICIAL_RELEASE '{official_override}' (expected <major>.<minor>)")
        official_release = official_override
    else:
        official_release = read_version_setting("official_release", version_file=resolved)

    version_tuple = _parse_major_minor(app_major_minor)
    official_tuple = _parse_major_minor(official_release)

    if official_tuple > version_tuple:
        raise ValueError(f"official_release {official_release} is ahead of version {app_major_minor}")
    return official_tuple == version_tuple


def format_app_version(major_minor: str, version_code: str, sha: str) -> str:
    """Format an app version string ``<major>.<minor>.<version_code>-<sha[:7]>``."""
    return f"{major_minor}.{version_code}-{sha[:7]}"


def resolve_version_code(raw_number: str, env: Optional[Mapping[str, str]] = None) -> str:
    """Resolve a monotonic Android ``versionCode`` by adding optional ``APP_VERSION_CODE_OFFSET``."""
    try:
        base = int(str(raw_number).strip(), 10)
    except ValueError as exc:
        raise ValueError(f"Invalid version code / run number {raw_number!r}") from exc
    if base < 1:
        raise ValueError(f"Version code / run number must be >= 1 (got {base})")

    environ = os.environ if env is None else env
    raw_offset = str(environ.get("APP_VERSION_CODE_OFFSET") or "").strip()
    if not raw_offset:
        return str(base)
    try:
        offset = int(raw_offset, 10)
    except ValueError as exc:
        raise ValueError(f"Invalid APP_VERSION_CODE_OFFSET {raw_offset!r}") from exc
    if offset < 0:
        raise ValueError(f"APP_VERSION_CODE_OFFSET must be >= 0 (got {offset})")
    return str(base + offset)


def _append_kv_file(path: Path, lines: Sequence[str]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("a", encoding="utf-8") as fh:
        for line in lines:
            fh.write(f"{line}\n")


def is_official_release_main(argv: Optional[Sequence[str]] = None) -> int:
    """CLI entrypoint printing ``true`` or ``false`` and optionally writing GITHUB_OUTPUT."""
    parser = argparse.ArgumentParser(
        description="Determine whether the current version builds the official non-debug release APK."
    )
    parser.add_argument(
        "--github-output",
        action="store_true",
        help="Also append official=true|false to the file named by GITHUB_OUTPUT.",
    )
    parser.add_argument(
        "--version-file",
        type=Path,
        default=None,
        help="Optional path to VERSION file (defaults to VERSION_FILE env or repo VERSION).",
    )
    args = parser.parse_args(list(argv) if argv is not None else None)

    try:
        is_official = is_official_release_build(version_file=args.version_file)
    except (ValueError, OSError) as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1

    flag = "true" if is_official else "false"
    print(flag)

    if args.github_output:
        github_output = os.environ.get("GITHUB_OUTPUT", "").strip()
        if not github_output:
            print("ERROR: GITHUB_OUTPUT is required when --github-output is set", file=sys.stderr)
            return 1
        _append_kv_file(Path(github_output), [f"official={flag}"])

    return 0


def set_build_version_env_main(argv: Optional[Sequence[str]] = None) -> int:
    """CLI entrypoint exporting APP_VERSION_CODE and APP_VERSION_NAME to GITHUB_ENV."""
    parser = argparse.ArgumentParser(description="Write APP_VERSION_CODE and APP_VERSION_NAME to GITHUB_ENV.")
    parser.add_argument(
        "--version-file",
        type=Path,
        default=None,
        help="Optional path to VERSION file (defaults to VERSION_FILE env or repo VERSION).",
    )
    args = parser.parse_args(list(argv) if argv is not None else None)

    try:
        major_minor = read_app_major_minor(version_file=args.version_file)
    except (ValueError, OSError) as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1

    if os.environ.get("PUBLISH_RELEASE") == "false":
        print(
            "Skipping per-run build version env for non-publishing build; "
            f"using Gradle default {major_minor} (versionCode=1)",
            flush=True,
        )
        return 0

    missing: List[str] = []
    github_sha = os.environ.get("GITHUB_SHA", "")
    run_number = os.environ.get("GITHUB_RUN_NUMBER", "")
    github_env = os.environ.get("GITHUB_ENV", "")
    for name, value in (
        ("GITHUB_SHA", github_sha),
        ("GITHUB_RUN_NUMBER", run_number),
        ("GITHUB_ENV", github_env),
    ):
        if not value:
            missing.append(name)
    if missing:
        print(f"ERROR: {missing[0]} is required", file=sys.stderr)
        return 1

    version_name = format_app_version(major_minor, run_number, github_sha)
    _append_kv_file(
        Path(github_env),
        [
            f"APP_VERSION_CODE={run_number}",
            f"APP_VERSION_NAME={version_name}",
        ],
    )
    return 0
