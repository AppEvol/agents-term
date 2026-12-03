import subprocess
import tempfile
import unittest
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

INSTALLER = Path(__file__).resolve().parents[1] / "install-git-hooks.sh"


class GitHooksTest(unittest.TestCase):
    def git(self, cwd, *args, **kwargs):
        return subprocess.run(["git", *args], cwd=cwd, text=True, capture_output=True, check=True, **kwargs)

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        root = Path(temp.name)
        self.remote = root / "remote"
        self.main = root / "main checkout"
        self.feature = root / "feature"
        self.git(root, "init", "--bare", "-b", "main", self.remote)
        # Import fixture history so these tests also run without a configured Git identity.
        for revision in ("one", "two"):
            parent = "" if revision == "one" else "from refs/heads/main^0\n"
            self.git(
                self.remote,
                "fast-import",
                input=f"commit refs/heads/main\ncommitter Fixture <fixture@localhost> 1 +0000\ndata 3\n{revision}\n"
                f"{parent}M 100644 inline version\ndata 3\n{revision}\n\ndone\n",
            )
        self.git(root, "clone", self.remote, self.main)
        self.git(self.main, "reset", "--hard", "HEAD^")
        self.git(self.main, "worktree", "add", "-b", "feature", self.feature)
        subprocess.run([INSTALLER], cwd=self.feature, check=True, capture_output=True)

    def push(self, name, worktree=None):
        return self.git(worktree or self.feature, "push", "origin", f"HEAD:refs/heads/{name}")

    def version(self):
        return (self.main / "version").read_text()

    def test_parallel_pushes_and_commit_guard(self):
        blocked = subprocess.run(["git", "hook", "run", "pre-commit"], cwd=self.main, capture_output=True, text=True)
        self.assertNotEqual(blocked.returncode, 0)
        self.assertIn("Direct commits", blocked.stderr)
        self.git(self.feature, "hook", "run", "pre-commit")
        second = self.main.parent / "second"
        self.git(self.feature, "worktree", "add", "-b", "second", second)
        with ThreadPoolExecutor(max_workers=2) as pool:
            list(pool.map(self.push, ("first", "second"), (self.feature, second)))
        self.assertEqual(self.version(), "two")
        self.assertEqual((self.feature / "version").read_text(), "one")
        self.assertFalse(self.git(self.main, "status", "--porcelain").stdout)

    def test_skips_dirty_busy_and_diverged_main(self):
        dirty = self.main / "untracked"
        dirty.touch()
        self.assertIn("local changes", self.push("dirty").stderr)
        dirty.unlink()
        lock = self.main / ".git" / "index.lock"
        lock.touch()
        self.assertIn("operation in progress", self.push("busy").stderr)
        lock.unlink()
        self.assertEqual(self.version(), "one")
        self.git(
            self.main,
            "fast-import",
            input="commit refs/heads/diverged\ncommitter Fixture <fixture@localhost> 2 +0000\ndata 3\nnew\n"
            "from refs/heads/main^0\n\ndone\n",
        )
        self.git(self.main, "merge", "--ff-only", "diverged")
        self.assertIn("could not fast-forward", self.push("diverged").stderr)
        self.assertEqual(self.version(), "one")

    def test_sync_when_main_is_not_checked_out(self):
        self.git(self.main, "switch", "--detach")
        self.push("detached")
        self.assertEqual(self.git(self.main, "show", "main:version").stdout, "two")
        self.assertEqual(self.version(), "one")

    def test_commit_msg_hook_blocks_ai_attribution(self):
        self.git(self.feature, "config", "user.name", "Fixture User")
        self.git(self.feature, "config", "user.email", "fixture@example.com")
        (self.feature / "note.txt").write_text("hello\n", encoding="utf-8")
        self.git(self.feature, "add", "note.txt")

        # Fallback path (when scripts/check_commit_attribution.py is not in the worktree).
        blocked_fallback = subprocess.run(
            [
                "git",
                "commit",
                "-m",
                "Add note\n\nCo-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>",
            ],
            cwd=self.feature,
            capture_output=True,
            text=True,
        )
        self.assertNotEqual(blocked_fallback.returncode, 0)
        self.assertIn("Co-Authored-By", blocked_fallback.stderr)

        # Primary path (when scripts/check_commit_attribution.py is present in the worktree).
        checker_src = INSTALLER.parent / "check_commit_attribution.py"
        checker_dst = self.feature / "scripts" / "check_commit_attribution.py"
        checker_dst.parent.mkdir(parents=True, exist_ok=True)
        checker_dst.write_text(checker_src.read_text(encoding="utf-8"), encoding="utf-8")

        blocked_author = subprocess.run(
            [
                "git",
                "commit",
                "--author=Claude <noreply@anthropic.com>",
                "-m",
                "Add note",
            ],
            cwd=self.feature,
            capture_output=True,
            text=True,
        )
        self.assertNotEqual(blocked_author.returncode, 0)
        self.assertIn("author", blocked_author.stderr)

        blocked_notice = subprocess.run(
            [
                "git",
                "commit",
                "-m",
                "Add note\n\nGenerated with Claude Code",
            ],
            cwd=self.feature,
            capture_output=True,
            text=True,
        )
        self.assertNotEqual(blocked_notice.returncode, 0)
        self.assertIn("AI attribution notice", blocked_notice.stderr)

        # Clean commit succeeds.
        self.git(self.feature, "commit", "-m", "Add note mentioning Claude harness")
        self.assertEqual(
            self.git(self.feature, "log", "-1", "--format=%s").stdout.strip(),
            "Add note mentioning Claude harness",
        )

    def local_branches(self):
        out = self.git(self.main, "for-each-ref", "--format=%(refname:short)", "refs/heads/").stdout
        return set(out.splitlines())

    def remote_branches(self):
        out = self.git(self.main, "for-each-ref", "--format=%(refname:short)", "refs/remotes/origin/").stdout
        return set(out.splitlines())

    def test_prunes_stale_remote_and_merged_local_branches(self):
        # 1. Merged branch whose tracked remote branch is deleted ([gone]).
        self.git(self.main, "branch", "merged-gone", "origin/main")
        self.git(self.main, "push", "--no-verify", "-u", "origin", "merged-gone")
        self.git(self.remote, "branch", "-D", "merged-gone")

        # 2. Merged branch tracking origin/main (created via worktree add -b ... origin/main)
        #    and pushed without -u, then remote branch deleted and worktree removed.
        self.git(self.main, "branch", "--track", "merged-from-main", "origin/main")

        # 3. Merged branch with no upstream at all.
        self.git(self.main, "branch", "--no-track", "merged-untracked", "origin/main")

        # 4. Unmerged branch whose tracked remote branch is deleted (closed PR) -> must be kept.
        self.git(
            self.main,
            "fast-import",
            input="commit refs/heads/closed-unmerged\n"
            "committer Fixture <fixture@localhost> 3 +0000\ndata 8\nunmerged\n"
            "from refs/heads/main^0\n\ndone\n",
        )
        self.git(self.main, "push", "--no-verify", "-u", "origin", "closed-unmerged")
        self.git(self.remote, "branch", "-D", "closed-unmerged")

        # 5. Merged branch whose remote branch still exists on origin -> must be kept.
        self.git(self.main, "branch", "--no-track", "still-open", "origin/main")
        self.git(self.remote, "branch", "still-open", "main")

        # 6. Merged branch tracking another remote -> must be kept.
        other_remote = self.main.parent / "upstream-remote"
        self.git(self.main.parent, "init", "--bare", "-b", "main", other_remote)
        self.git(self.main, "remote", "add", "upstream", other_remote)
        self.git(self.main, "branch", "--no-track", "other-remote-branch", "origin/main")
        self.git(self.main, "push", "--no-verify", "-u", "upstream", "other-remote-branch")

        # 7. Unoccupied merged branch being pushed right now -> must be kept and pushed.
        self.git(self.main, "branch", "--no-track", "pushing-now", "origin/main")

        # Sanity-check stale remote tracking ref exists locally before push.
        self.assertIn("origin/merged-gone", self.remote_branches())

        result = self.git(self.feature, "push", "origin", "pushing-now:refs/heads/pushing-now")

        self.assertIn("Removed stale branch: merged-gone", result.stderr)
        self.assertIn("Removed stale branch: merged-from-main", result.stderr)
        self.assertIn("Removed stale branch: merged-untracked", result.stderr)

        branches = self.local_branches()
        self.assertNotIn("merged-gone", branches)
        self.assertNotIn("merged-from-main", branches)
        self.assertNotIn("merged-untracked", branches)

        # Protected branches remain intact.
        self.assertIn("main", branches)
        self.assertIn("feature", branches)
        self.assertIn("closed-unmerged", branches)
        self.assertIn("still-open", branches)
        self.assertIn("other-remote-branch", branches)
        self.assertIn("pushing-now", branches)

        # Deleted remote-tracking branches were pruned.
        remotes = self.remote_branches()
        self.assertNotIn("origin/merged-gone", remotes)
        self.assertNotIn("origin/closed-unmerged", remotes)
        self.assertIn("origin/still-open", remotes)
        self.assertIn("origin/pushing-now", remotes)

    def test_prunes_stale_branches_when_main_is_dirty_or_detached_from_subdir(self):
        self.git(self.main, "branch", "--no-track", "stale-while-dirty", "origin/main")
        dirty = self.main / "untracked"
        dirty.touch()
        res = self.push("dirty-prune")
        dirty.unlink()
        self.assertIn("local changes", res.stderr)
        self.assertNotIn("stale-while-dirty", self.local_branches())

        # Also verify unoccupied main fast-forward + stale cleanup from a subdirectory.
        self.git(self.main, "switch", "--detach")
        self.git(self.main, "branch", "--no-track", "stale-from-subdir", "origin/main")
        subdir = self.feature / "nested"
        subdir.mkdir()
        self.git(subdir, "push", "origin", "HEAD:refs/heads/subdir-push")
        self.assertEqual(self.git(self.main, "show", "main:version").stdout, "two")
        self.assertNotIn("stale-from-subdir", self.local_branches())
