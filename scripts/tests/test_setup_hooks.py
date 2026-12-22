"""Tests for the hook installation: what Git is told, and in which scope.

The hooks are tracked files, so every worktree has its own copy. The value
Git is given has to be relative for that to mean anything: an absolute path
names one checkout's hooks for every worktree, and a path that leads nowhere
means no hooks at all — silently.

These tests install the hooks into a throwaway repository and in its linked
worktrees, and read the answer back with git's own config commands.
"""

from __future__ import annotations

import pathlib
import shutil
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]
INSTALL = ROOT / "scripts" / "hooks" / "install-hooks.sh"

HOOKS = ("pre-commit", "post-checkout", "pre-rebase")


class SetupHooksTest(unittest.TestCase):
    """The installation writes what it says, into the scope it says."""

    def setUp(self) -> None:
        self.tmp = pathlib.Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.repo = self.tmp / "repo"
        self.repo.mkdir()
        self._git("init", "-q", "-b", "main", cwd=self.repo)
        self._git("config", "user.email", "hooks@example.com", cwd=self.repo)
        self._git("config", "user.name", "Hooks Test", cwd=self.repo)
        self._git("config", "commit.gpgsign", "false", cwd=self.repo)
        self._write_hooks(self.repo)
        self._install_script(self.repo)
        (self.repo / "README.md").write_text("fixture\n", encoding="utf-8")
        self._git("add", "-A", cwd=self.repo)
        self._git("commit", "-q", "-m", "seed", cwd=self.repo)

    def _write_hooks(self, repo: pathlib.Path) -> None:
        for name in HOOKS:
            target = repo / ".githooks" / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text("#!/usr/bin/env bash\nexit 0\n", encoding="utf-8")
            target.chmod(0o755)

    def _install_script(self, repo: pathlib.Path) -> None:
        target = repo / "scripts" / "hooks" / "install-hooks.sh"
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(INSTALL, target)
        target.chmod(0o755)

    def _git(self, *args: str, cwd: pathlib.Path) -> subprocess.CompletedProcess[str]:
        return subprocess.run(
            ["git", *args],
            cwd=cwd,
            capture_output=True,
            text=True,
            check=True,
        )

    def _config(self, key: str, cwd: pathlib.Path, *scope: str) -> str | None:
        proc = subprocess.run(
            ["git", "config", *scope, "--get", key],
            cwd=cwd,
            capture_output=True,
            text=True,
        )
        value = proc.stdout.strip()
        return value or None

    def _install(self, cwd: pathlib.Path) -> subprocess.CompletedProcess[str]:
        return subprocess.run(
            ["bash", "scripts/hooks/install-hooks.sh"],
            cwd=cwd,
            capture_output=True,
            text=True,
        )

    def test_the_hooks_path_is_relative_and_names_this_worktree(self):
        result = self._install(self.repo)

        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual(".githooks", self._config("core.hooksPath", self.repo))
        self.assertEqual(".githooks", self._config("core.hooksPath", self.repo, "--worktree"))

    def test_the_installation_is_worktree_scoped(self):
        self._install(self.repo)

        self.assertEqual("true", self._config("extensions.worktreeConfig", self.repo))
        # The worktree's own file is where the value for this worktree lives.
        worktree_config = self.repo / ".git" / "config.worktree"
        self.assertTrue(worktree_config.is_file(), worktree_config)
        self.assertIn(".githooks", worktree_config.read_text(encoding="utf-8"))

    def test_a_legacy_absolute_hooks_path_is_replaced(self):
        self._git("config", "core.hooksPath", "/somewhere/else/.githooks", cwd=self.repo)

        self._install(self.repo)

        self.assertEqual(".githooks", self._config("core.hooksPath", self.repo, "--local"))
        self.assertEqual(".githooks", self._config("core.hooksPath", self.repo))

    def test_the_ssh_keepalive_is_written_once_and_never_overwritten(self):
        self._install(self.repo)

        keepalive = self._config("core.sshCommand", self.repo, "--local")
        self.assertIsNotNone(keepalive)
        self.assertIn("ServerAliveInterval", keepalive or "")

        self._git("config", "core.sshCommand", "ssh -i /key", cwd=self.repo)
        self._install(self.repo)

        self.assertEqual("ssh -i /key", self._config("core.sshCommand", self.repo, "--local"))

    def test_installing_twice_changes_nothing(self):
        self._install(self.repo)
        before = (
            self._config("core.hooksPath", self.repo),
            self._config("core.hooksPath", self.repo, "--worktree"),
            self._config("core.sshCommand", self.repo, "--local"),
        )

        result = self._install(self.repo)

        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        after = (
            self._config("core.hooksPath", self.repo),
            self._config("core.hooksPath", self.repo, "--worktree"),
            self._config("core.sshCommand", self.repo, "--local"),
        )
        self.assertEqual(before, after)

    def test_a_linked_worktree_resolves_its_own_hooks(self):
        self._install(self.repo)
        worktree = self.tmp / "worktree"
        self._git("worktree", "add", "-q", "--detach", str(worktree), "HEAD", cwd=self.repo)

        result = self._install(worktree)

        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual(".githooks", self._config("core.hooksPath", worktree))
        self.assertEqual(".githooks", self._config("core.hooksPath", worktree, "--worktree"))
        # No value anywhere names another checkout.
        for scope in ((), ("--local",), ("--worktree",)):
            value = self._config("core.hooksPath", worktree, *scope) or ""
            self.assertFalse(value.startswith("/"), f"{scope}: {value}")

    def test_removing_a_worktree_leaves_the_others_alone(self):
        self._install(self.repo)
        worktree = self.tmp / "worktree"
        self._git("worktree", "add", "-q", "--detach", str(worktree), "HEAD", cwd=self.repo)
        self._install(worktree)

        self._git("worktree", "remove", "--force", str(worktree), cwd=self.repo)

        self.assertEqual(".githooks", self._config("core.hooksPath", self.repo))
        self.assertEqual(".githooks", self._config("core.hooksPath", self.repo, "--worktree"))

    def test_a_missing_hook_stops_the_installation(self):
        (self.repo / ".githooks" / "pre-commit").unlink()

        result = self._install(self.repo)

        self.assertNotEqual(0, result.returncode)
        self.assertIn("pre-commit", result.stderr)
        self.assertIsNone(self._config("core.hooksPath", self.repo))


if __name__ == "__main__":
    unittest.main()
