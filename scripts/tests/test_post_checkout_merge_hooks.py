"""Regression coverage for post-checkout and post-merge config-hook wrappers.

The wrappers live in `.githooks/` and are installed as Git config hooks
(`hook.<name>.command/event` in `config.worktree`). They must forward git hook
arguments and preserve exit status. The pre-push hook has its own dedicated
tests; this file covers the other worktree-scoped hooks.
"""

from __future__ import annotations

import os
import pathlib
import shutil
import subprocess
import sys
import tempfile
import unittest

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
sys.path.insert(0, str(REPO_ROOT / "scripts" / "src"))

from sgate.gatekit.gitenv import sandbox_env  # noqa: E402


def _git(*args: str, cwd: pathlib.Path, check: bool = True) -> subprocess.CompletedProcess:
    return subprocess.run(
        ["git", *args],
        cwd=cwd,
        capture_output=True,
        text=True,
        check=check,
        env=sandbox_env(cwd),
    )


class ConfigHookWrapperTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = pathlib.Path(tempfile.mkdtemp(prefix="post-hook-"))
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.repo = self.tmp / "repo"
        self.repo.mkdir()
        _git("init", "-q", "-b", "main", cwd=self.repo)
        _git("config", "user.email", "hook@example.com", cwd=self.repo)
        _git("config", "user.name", "Hook Test", cwd=self.repo)
        _git("config", "commit.gpgsign", "false", cwd=self.repo)

        # Install wrappers from this checkout.
        hooks_dir = self.repo / ".githooks"
        hooks_dir.mkdir()
        for name in ("post-checkout", "post-merge"):
            src = REPO_ROOT / ".githooks" / name
            dst = hooks_dir / name
            dst.write_text(src.read_text(encoding="utf-8"), encoding="utf-8")
            dst.chmod(0o755)

        # Recorder scripts: wrappers delegate to scripts/hooks/*-tasks.sh.
        tasks_dir = self.repo / "scripts" / "hooks"
        tasks_dir.mkdir(parents=True)
        self.args_log = self.tmp / "args.log"
        self.exit_code_file = self.tmp / "exit-code.txt"
        recorder = f"""#!/usr/bin/env bash
set -euo pipefail
printf '%s\\n' "$@" > "{self.args_log}"
exit "$(cat "{self.exit_code_file}" 2>/dev/null || echo 0)"
"""
        for name in ("post-checkout-tasks.sh", "post-merge-tasks.sh"):
            path = tasks_dir / name
            path.write_text(recorder, encoding="utf-8")
            path.chmod(0o755)

        (self.repo / "README.md").write_text("seed\n", encoding="utf-8")
        _git("add", "-A", cwd=self.repo)
        _git("commit", "-q", "-m", "seed", cwd=self.repo)

        # Config-hook installation (the model under test).
        _git("config", "extensions.worktreeConfig", "true", cwd=self.repo)
        wt = self.repo / ".git" / "config.worktree"
        wt.write_text("[core]\n\tbare = false\n", encoding="utf-8")
        for event in ("post-checkout", "post-merge"):
            _git(
                "config", "--file", str(wt),
                f"hook.hk-{event}.command", f"bash .githooks/{event}",
                cwd=self.repo,
            )
            _git(
                "config", "--file", str(wt),
                f"hook.hk-{event}.event", event,
                cwd=self.repo,
            )

    def test_post_checkout_forwards_args_and_exit_status(self):
        # Create a branch; post-checkout non-zero exit is reported by git.
        self.exit_code_file.write_text("0", encoding="utf-8")
        r = _git("checkout", "-q", "-b", "feature", cwd=self.repo, check=False)
        self.assertEqual(0, r.returncode, r.stdout + r.stderr)
        head = _git("rev-parse", "HEAD", cwd=self.repo).stdout.strip()
        self.args_log.unlink(missing_ok=True)
        self.exit_code_file.write_text("9", encoding="utf-8")

        result = _git("checkout", "-q", "main", cwd=self.repo, check=False)

        self.assertNotEqual(0, result.returncode, result.stdout + result.stderr)
        args = self.args_log.read_text(encoding="utf-8").splitlines()
        self.assertEqual(3, len(args), args)
        self.assertEqual(head, args[0])
        self.assertEqual(head, args[1])  # main and feature point to same commit here
        self.assertEqual("1", args[2])

    def test_post_checkout_receives_branch_flag(self):
        self.exit_code_file.write_text("0", encoding="utf-8")
        r = _git("checkout", "-q", "-b", "feature", cwd=self.repo, check=False)
        self.assertEqual(0, r.returncode, r.stdout + r.stderr)
        old = _git("rev-parse", "main", cwd=self.repo).stdout.strip()
        new = _git("rev-parse", "feature", cwd=self.repo).stdout.strip()
        self.args_log.unlink(missing_ok=True)
        self.exit_code_file.write_text("0", encoding="utf-8")

        result = _git("checkout", "-q", "main", cwd=self.repo, check=False)

        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        args = self.args_log.read_text(encoding="utf-8").splitlines()
        self.assertEqual([new, old, "1"], args)

    def test_post_merge_forwards_args_and_exit_status(self):
        # Create a branch with a commit to merge.
        self.exit_code_file.write_text("0", encoding="utf-8")
        r = _git("checkout", "-q", "-b", "feature", cwd=self.repo, check=False)
        self.assertEqual(0, r.returncode, r.stdout + r.stderr)
        (self.repo / "feature.txt").write_text("feature\n", encoding="utf-8")
        _git("add", "-A", cwd=self.repo)
        _git("commit", "-q", "-m", "feature", cwd=self.repo)
        r = _git("checkout", "-q", "main", cwd=self.repo, check=False)
        self.assertEqual(0, r.returncode, r.stdout + r.stderr)
        self.args_log.unlink(missing_ok=True)
        self.exit_code_file.write_text("11", encoding="utf-8")

        result = _git("merge", "-q", "--no-ff", "feature", "-m", "merge", cwd=self.repo, check=False)

        # git ignores post-merge hook exit status; the wrapper must still forward
        # args and propagate the task script exit within the hook process. We assert
        # arg forwarding here; exit propagation is covered by invoking the wrapper
        # directly below.
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        args = self.args_log.read_text(encoding="utf-8").splitlines()
        # post-merge receives a single arg: squash flag (0 or 1).
        self.assertEqual(["0"], args)

    def test_post_merge_wrapper_propagates_exit_code(self):
        self.exit_code_file.write_text("11", encoding="utf-8")
        r = subprocess.run(
            ["bash", ".githooks/post-merge", "0"],
            cwd=self.repo,
            capture_output=True,
            text=True,
            env=sandbox_env(self.repo),
        )
        self.assertEqual(11, r.returncode, r.stdout + r.stderr)
        self.assertEqual(["0"], self.args_log.read_text(encoding="utf-8").splitlines())

    def test_post_checkout_wrapper_propagates_exit_code(self):
        self.exit_code_file.write_text("9", encoding="utf-8")
        r = subprocess.run(
            ["bash", ".githooks/post-checkout", "a", "b", "1"],
            cwd=self.repo,
            capture_output=True,
            text=True,
            env=sandbox_env(self.repo),
        )
        self.assertEqual(9, r.returncode, r.stdout + r.stderr)
        self.assertEqual(["a", "b", "1"], self.args_log.read_text(encoding="utf-8").splitlines())


if __name__ == "__main__":
    unittest.main()
