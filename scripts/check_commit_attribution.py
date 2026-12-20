#!/usr/bin/env python3
"""Check commit metadata, commit messages, and PR bodies for AI attribution.

Enforces the repository's Git Commits and Attribution policy in AGENTS.md:
- No AI agent names or emails in author/committer metadata.
- No Co-Authored-By trailers or AI attribution trailers.
- No "Generated with/by <AI>" notices or Claude Code attribution links.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
from pathlib import Path
from typing import Dict, List, Optional, Sequence, Tuple

AI_IDENTITY_RE = re.compile(
    r"(?:"
    r"@(?:noreply\.)?anthropic\.com\b"
    r"|@openai\.com\b"
    r"|@cursor\.(?:sh|com)\b"
    r"|@codeium\.com\b"
    r"|@cognition\.ai\b"
    r"|\b(?:claude|anthropic|chatgpt|codex|copilot|gemini|antigravity"
    r"|cursor|windsurf|aider|devin|swe-agent|openhands)\b"
    r")",
    re.IGNORECASE,
)

CO_AUTHORED_BY_RE = re.compile(r"^\s*co-authored-by\s*:", re.IGNORECASE)

ATTRIBUTION_TRAILER_RE = re.compile(
    r"^\s*(?:signed-off-by|authored-by|assisted-by|helped-by|committed-by"
    r"|generated-by|made-with)\s*:(.*)$",
    re.IGNORECASE,
)

AI_ATTRIBUTION_LINE_RE = re.compile(
    r"(?:"
    r"🤖\s*generated\s+(?:with|by)\b"
    r"|https?://claude\.(?:ai|com)/claude-code\b"
    r"|https?://claude\.ai/code\b"
    r"|^\s*(?:[-*>_`~\[\]()]|\s|🤖)*(?:generated|created|authored|co-authored|written|assisted)"
    r"\s+(?:with|by)\b[^\n]*\b(?:claude(?:\s+code)?|anthropic|antigravity|codex"
    r"|chatgpt|openai|(?:github\s+)?copilot|gemini|cursor|windsurf|aider|devin)\b"
    r")",
    re.IGNORECASE,
)

SCISSORS_LINE = "# ------------------------ >8 ------------------------"
ZERO_SHA = "0" * 40


def strip_git_commit_comments(text: str) -> str:
    """Strip git comment lines and anything after the git verbose scissors line."""
    cleaned: List[str] = []
    for line in text.splitlines():
        if line == SCISSORS_LINE:
            break
        if line.startswith("#"):
            continue
        cleaned.append(line)
    return "\n".join(cleaned)


def check_identity(
    author_name: str = "",
    author_email: str = "",
    committer_name: str = "",
    committer_email: str = "",
) -> List[str]:
    """Return violations for disallowed AI author/committer metadata."""
    violations: List[str] = []
    fields: Tuple[Tuple[str, str], ...] = (
        ("author name", author_name),
        ("author email", author_email),
        ("committer name", committer_name),
        ("committer email", committer_email),
    )
    for label, value in fields:
        if value and AI_IDENTITY_RE.search(value):
            violations.append(f"disallowed AI attribution in {label}: {value!r}")
    return violations


def check_message_text(text: str, *, context: str) -> List[str]:
    """Return violations for disallowed trailers or AI attribution lines."""
    violations: List[str] = []
    for line in text.splitlines():
        stripped = line.strip()
        if not stripped:
            continue
        if CO_AUTHORED_BY_RE.match(line):
            violations.append(f"{context}: disallowed Co-Authored-By trailer: {stripped!r}")
            continue
        trailer = ATTRIBUTION_TRAILER_RE.match(line)
        if trailer and AI_IDENTITY_RE.search(trailer.group(1)):
            violations.append(f"{context}: disallowed AI attribution trailer: {stripped!r}")
            continue
        if AI_ATTRIBUTION_LINE_RE.search(line):
            violations.append(f"{context}: disallowed AI attribution notice: {stripped!r}")
    return violations


def check_commit_msg_file(path: Path, env: Optional[Dict[str, str]] = None) -> List[str]:
    """Validate a git commit message file and current hook identity environment."""
    source_env = os.environ if env is None else env
    violations = check_identity(
        author_name=source_env.get("GIT_AUTHOR_NAME", ""),
        author_email=source_env.get("GIT_AUTHOR_EMAIL", ""),
        committer_name=source_env.get("GIT_COMMITTER_NAME", ""),
        committer_email=source_env.get("GIT_COMMITTER_EMAIL", ""),
    )
    raw = path.read_text(encoding="utf-8", errors="replace")
    cleaned = strip_git_commit_comments(raw)
    violations.extend(check_message_text(cleaned, context="commit message"))
    return violations


def _git_commit_exists(rev: str, cwd: Optional[Path] = None) -> bool:
    if not rev or rev == ZERO_SHA:
        return False
    proc = subprocess.run(
        ["git", "cat-file", "-e", f"{rev}^{{commit}}"],
        cwd=cwd,
        capture_output=True,
        text=True,
        check=False,
    )
    return proc.returncode == 0


def check_rev_range(rev_range: str, *, max_count: Optional[int] = None, cwd: Optional[Path] = None) -> List[str]:
    """Check every commit in a git revision range."""
    cmd = ["git", "log", "--format=%H%x1f%an%x1f%ae%x1f%cn%x1f%ce%x1f%B%x1e"]
    if max_count is not None:
        cmd.extend(["-n", str(max_count)])
    cmd.append(rev_range)
    proc = subprocess.run(
        cmd,
        cwd=cwd,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        check=True,
    )
    violations: List[str] = []
    for record in proc.stdout.split("\x1e"):
        record = record.lstrip("\n")
        if not record:
            continue
        parts = record.split("\x1f", 5)
        if len(parts) != 6:
            continue
        sha, author_name, author_email, committer_name, committer_email, body = parts
        short_sha = sha[:8]
        for err in check_identity(author_name, author_email, committer_name, committer_email):
            violations.append(f"commit {short_sha}: {err}")
        violations.extend(check_message_text(body, context=f"commit {short_sha}"))
    return violations


def check_github_event(env: Optional[Dict[str, str]] = None, cwd: Optional[Path] = None) -> List[str]:
    """Check commits (and PR description on pull_request) for a GitHub Actions event."""
    source_env = os.environ if env is None else env
    event_name = source_env.get("EVENT_NAME") or source_env.get("GITHUB_EVENT_NAME") or ""
    event_path = source_env.get("GITHUB_EVENT_PATH", "")
    payload: Dict[str, object] = {}
    if event_path:
        path = Path(event_path)
        if path.is_file():
            loaded = json.loads(path.read_text(encoding="utf-8"))
            if isinstance(loaded, dict):
                payload = loaded

    base_sha = ""
    if event_name == "pull_request":
        base_sha = source_env.get("PR_BASE_SHA", "")
        if not base_sha:
            pr = payload.get("pull_request")
            if isinstance(pr, dict):
                base = pr.get("base")
                if isinstance(base, dict) and isinstance(base.get("sha"), str):
                    base_sha = base["sha"]
    elif event_name == "merge_group":
        base_sha = source_env.get("MERGE_GROUP_BASE_SHA", "")
        if not base_sha:
            mg = payload.get("merge_group")
            if isinstance(mg, dict) and isinstance(mg.get("base_sha"), str):
                base_sha = mg["base_sha"]
    elif event_name == "push":
        base_sha = source_env.get("PUSH_BEFORE_SHA", "")
        if not base_sha and isinstance(payload.get("before"), str):
            base_sha = str(payload["before"])

    violations: List[str] = []
    if _git_commit_exists(base_sha, cwd=cwd):
        violations.extend(check_rev_range(f"{base_sha}..HEAD", cwd=cwd))
    else:
        violations.extend(check_rev_range("HEAD", max_count=1, cwd=cwd))

    if event_name == "pull_request":
        pr = payload.get("pull_request")
        if isinstance(pr, dict):
            pr_body = pr.get("body")
            if isinstance(pr_body, str) and pr_body.strip():
                violations.extend(check_message_text(pr_body, context="pull request description"))

    return violations


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="Verify commits and PRs do not contain AI agent attribution.")
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--commit-msg-file", type=Path, help="Commit message file passed to git's commit-msg hook.")
    mode.add_argument("--rev-range", help="Git revision range to check (for example origin/main..HEAD).")
    mode.add_argument("--github-event", action="store_true", help="Inspect commits and PR body from GitHub Actions.")
    parser.add_argument("--pr-body-file", type=Path, help="Optional file containing a PR body to check.")
    args = parser.parse_args(argv)

    violations: List[str] = []
    if args.commit_msg_file is not None:
        violations.extend(check_commit_msg_file(args.commit_msg_file))
    elif args.rev_range is not None:
        violations.extend(check_rev_range(args.rev_range))
    elif args.github_event:
        violations.extend(check_github_event())

    if args.pr_body_file is not None:
        pr_body = args.pr_body_file.read_text(encoding="utf-8", errors="replace")
        violations.extend(check_message_text(pr_body, context="pull request description"))

    if violations:
        print("AI attribution check failed (see AGENTS.md 'Git Commits and Attribution'):", file=sys.stderr)
        for item in violations:
            print(f"  - {item}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
