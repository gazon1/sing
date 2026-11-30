"""Tests for check-hooks-path.py — worktree-scoped git config hooks.

The old defect (#519): `core.hooksPath` was an absolute path into another
checkout, so every worktree ran another checkout's hooks. The follow-up model
(#3261) installs required hooks as Git config hooks in THIS worktree's own
`config.worktree`, not through shared `core.hooksPath`.

These tests assert the gate reports missing/misconfigured worktree hooks and
accepts a correctly installed worktree config.
"""

import contextlib
import importlib.util
import io
import os
import pathlib
import sys
import tempfile
import unittest
import unittest.mock

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))

from git_sandbox import assert_own_repository, git as _git, sandbox_env  # noqa: E402

SCRIPTS = pathlib.Path(__file__).resolve().parent.parent
sys.path.insert(0, str(SCRIPTS / "src"))

_spec = importlib.util.spec_from_file_location("check_hooks_path", SCRIPTS / "check-hooks-path.py")
hooks = importlib.util.module_from_spec(_spec)
sys.modules["check_hooks_path"] = hooks
_spec.loader.exec_module(hooks)


class HooksRepoTest(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self._tmp.name)
        self.addCleanup(self._tmp.cleanup)
        self.git("init", "-q", "-b", "main", ".")
        assert_own_repository(self, self.root, self._env())
        empty_config = self.root / "empty-gitconfig"
        empty_config.write_text("", encoding="utf-8")
        patcher = unittest.mock.patch.dict(os.environ, {"GIT_CONFIG_GLOBAL": str(empty_config)})
        patcher.start()
        self.addCleanup(patcher.stop)

    def _env(self):
        return sandbox_env(self.root)

    def git(self, *args):
        return _git(*args, cwd=self.root, env=self._env())

    def install_hooks(self):
        self.git("config", "extensions.worktreeConfig", "true")
        wt = self.root / ".git" / "config.worktree"
        for event in ("pre-commit", "post-checkout", "post-merge", "pre-push"):
            self.git("config", "--file", str(wt), f"hook.hk-{event}.command", f"bash .githooks/{event}")
            self.git("config", "--file", str(wt), f"hook.hk-{event}.event", event)

    def run_gate(self, *args):
        buffer = io.StringIO()
        with unittest.mock.patch.object(hooks, "ROOT", self.root):
            with contextlib.redirect_stdout(buffer), contextlib.redirect_stderr(buffer):
                code = hooks.run(hooks.cli.main, list(args))
        return code, buffer.getvalue()


class InstalledHooksTest(HooksRepoTest):
    def test_installed_worktree_hooks_pass(self):
        self.install_hooks()
        code, output = self.run_gate()
        self.assertEqual(0, code, output)
        self.assertIn("OK", output)

    def test_quiet_passes_silently(self):
        self.install_hooks()
        code, output = self.run_gate("--quiet")
        self.assertEqual(0, code, output)
        self.assertEqual("", output.strip())


class MissingHooksTest(HooksRepoTest):
    def test_missing_worktree_config_fails(self):
        self.git("config", "extensions.worktreeConfig", "true")
        code, output = self.run_gate()
        self.assertEqual(1, code, output)
        self.assertIn("worktree config is missing", output)

    def test_missing_extension_fails(self):
        self.install_hooks()
        self.git("config", "--unset", "extensions.worktreeConfig")
        code, output = self.run_gate()
        self.assertEqual(1, code, output)
        self.assertIn("extensions.worktreeConfig", output)

    def test_missing_one_hook_event_fails(self):
        self.install_hooks()
        wt = self.root / ".git" / "config.worktree"
        self.git("config", "--file", str(wt), "--unset-all", "hook.hk-pre-push.event")
        self.git("config", "--file", str(wt), "--unset-all", "hook.hk-pre-push.command")
        code, output = self.run_gate()
        self.assertEqual(1, code, output)
        self.assertIn("pre-push", output)

    def test_wrong_command_fails(self):
        self.install_hooks()
        wt = self.root / ".git" / "config.worktree"
        self.git("config", "--file", str(wt), "hook.hk-pre-push.command", "bash /tmp/pre-push")
        code, output = self.run_gate()
        self.assertEqual(1, code, output)
        self.assertIn("pre-push", output)


class ObsoleteHooksPathTest(HooksRepoTest):
    def test_shared_absolute_hooks_path_fails(self):
        self.install_hooks()
        self.git("config", "core.hooksPath", "/other/.githooks")
        code, output = self.run_gate()
        self.assertEqual(1, code, output)
        self.assertIn("absolute path", output)

    def test_shared_relative_githooks_hooks_path_fails(self):
        self.install_hooks()
        self.git("config", "core.hooksPath", ".githooks")
        code, output = self.run_gate()
        self.assertEqual(1, code, output)
        self.assertIn("obsolete", output)

    def test_worktree_core_hookspath_fails(self):
        self.install_hooks()
        wt = self.root / ".git" / "config.worktree"
        self.git("config", "--file", str(wt), "core.hooksPath", ".githooks")
        code, output = self.run_gate()
        self.assertEqual(1, code, output)
        self.assertIn("core.hooksPath", output)


class RepairAdviceTest(HooksRepoTest):
    def test_advice_names_setup_hooks(self):
        code, output = self.run_gate()
        self.assertEqual(1, code, output)
        self.assertIn("just setup-hooks", output)


class GitVersionTest(HooksRepoTest):
    def test_old_git_is_rejected(self):
        self.install_hooks()
        real_git = hooks.git

        def fake_git(*args, cwd=None):
            if args == ("--version",):
                return "git version 2.53.0"
            return real_git(*args, cwd=cwd)

        with unittest.mock.patch.object(hooks, "git", side_effect=fake_git):
            code, output = self.run_gate()
        self.assertEqual(1, code, output)
        self.assertIn(">= 2.54", output)

    def test_new_enough_git_passes(self):
        self.install_hooks()
        real_git = hooks.git

        def fake_git(*args, cwd=None):
            if args == ("--version",):
                return "git version 2.54.0"
            return real_git(*args, cwd=cwd)

        with unittest.mock.patch.object(hooks, "git", side_effect=fake_git):
            code, output = self.run_gate()
        self.assertEqual(0, code, output)


if __name__ == "__main__":
    unittest.main()
