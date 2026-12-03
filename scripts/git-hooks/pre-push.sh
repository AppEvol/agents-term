#!/usr/bin/env bash
# Managed by AgentsTerm's scripts/install-git-hooks.sh
# A failed sync or cleanup must still allow the caller's push.
[[ $1 == origin ]] || exit 0

pushed_refs=$'\n'
while read -r local_ref _local_oid _remote_ref _remote_oid; do
    [[ $local_ref == refs/heads/* ]] && pushed_refs+="$local_ref"$'\n'
done
exec </dev/null

skip() { echo "Local main sync skipped: $*" >&2; exit 0; }
skip_sync() { echo "Local main sync skipped: $*" >&2; return 0; }

common=$(git rev-parse --path-format=absolute --git-common-dir) || skip "cannot locate repository"
exec 9<"$common" || skip "cannot open repository directory"
flock -n 9 || skip "another sync is running or the lock is unavailable"

# Git can export worktree-specific paths when invoking hooks.
mapfile -t local_vars < <(git rev-parse --local-env-vars)
unset "${local_vars[@]}"

git fetch --prune --no-tags --no-write-fetch-head --no-recurse-submodules origin \
    '+refs/heads/*:refs/remotes/origin/*' || skip "could not fetch origin"

sync_main() {
    local main_tree git_dir marker changes
    main_tree=$(git for-each-ref --format='%(worktreepath)' refs/heads/main) || {
        skip_sync "cannot locate main"
        return
    }
    git show-ref --verify --quiet refs/heads/main || {
        skip_sync "local main does not exist"
        return
    }
    git show-ref --verify --quiet refs/remotes/origin/main || {
        skip_sync "origin/main does not exist"
        return
    }
    if [[ -z $main_tree ]]; then
        # Fetch enforces fast-forward and refuses to write a checked-out branch.
        git fetch --no-tags --no-write-fetch-head --no-recurse-submodules "$common" \
            refs/remotes/origin/main:refs/heads/main ||
            skip_sync "could not fast-forward the unoccupied main branch"
        return
    fi
    (
        cd -- "$main_tree" || {
            skip_sync "main worktree is unavailable"
            exit 0
        }
        [[ $(git symbolic-ref -q HEAD) == refs/heads/main ]] || {
            skip_sync "main worktree changed"
            exit 0
        }
        git_dir=$(git rev-parse --absolute-git-dir) || {
            skip_sync "cannot locate main's index"
            exit 0
        }
        for marker in index.lock MERGE_HEAD CHERRY_PICK_HEAD REVERT_HEAD REBASE_HEAD rebase-merge rebase-apply sequencer BISECT_START; do
            [[ ! -e $git_dir/$marker ]] || {
                skip_sync "main has an operation in progress ($marker)"
                exit 0
            }
        done
        changes=$(git status --porcelain --untracked-files=all --ignore-submodules=none) || {
            skip_sync "cannot inspect main"
            exit 0
        }
        [[ -z $changes ]] || {
            skip_sync "main has local changes"
            exit 0
        }
        [[ $(git symbolic-ref -q HEAD) == refs/heads/main ]] || {
            skip_sync "main worktree changed"
            exit 0
        }
        git merge --no-stat --ff-only --no-autostash --no-overwrite-ignore refs/remotes/origin/main >&2 ||
            skip_sync "could not fast-forward main"
    )
}

prune_stale_branches() {
    git show-ref --verify --quiet refs/remotes/origin/main || return 0
    local ref branch upstream worktree
    while IFS=$'\x1f' read -r ref branch upstream worktree; do
        [[ $branch == main ]] && continue
        [[ -n $worktree ]] && continue
        [[ $pushed_refs == *$'\n'"$ref"$'\n'* ]] && continue
        if [[ -n $upstream && $upstream != refs/remotes/origin/main ]]; then
            [[ $upstream == refs/remotes/origin/* ]] || continue
            git show-ref --verify --quiet "$upstream" && continue
        fi
        git show-ref --verify --quiet "refs/remotes/origin/$branch" && continue
        git merge-base --is-ancestor "$ref" refs/remotes/origin/main || continue
        if git branch -D -- "$branch" >/dev/null 2>&1; then
            echo "Removed stale branch: $branch" >&2
        fi
    done < <(git for-each-ref --format='%(refname)%1f%(refname:short)%1f%(upstream)%1f%(worktreepath)' refs/heads/)
}

sync_main
prune_stale_branches
exit 0
