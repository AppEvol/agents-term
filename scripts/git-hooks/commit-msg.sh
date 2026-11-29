#!/usr/bin/env bash
# Managed by AgentsTerm's scripts/install-git-hooks.sh
set -eu

msg_file=${1:?commit message file path is required}
repo_root=$(git rev-parse --show-toplevel 2>/dev/null || true)
checker="$repo_root/scripts/check_commit_attribution.py"

if [[ -n $repo_root && -f $checker ]]; then
    exec python3 "$checker" --commit-msg-file "$msg_file"
fi

# Fallback when running in an older worktree that does not have the Python checker yet.
if grep -qiE '^[[:space:]]*co-authored-by[[:space:]]*:' "$msg_file"; then
    echo "Commit blocked: remove Co-Authored-By trailers (see AGENTS.md 'Git Commits and Attribution')." >&2
    exit 1
fi
