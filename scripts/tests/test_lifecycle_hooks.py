"""Tests for the checkout hook at the git boundary.

The hook clears the repository variables git exports before it runs any child
command, and it forwards git's post-checkout arguments: the third one says
whether a branch or a single file was checked out, and only a branch checkout
needs the worktree's Gradle home.

These tests exercise an ordinary checkout, a linked worktree and a file
checkout, then invoke the hook with variables pointing at a different
repository. The fake setup script records the tree its child Git command
discovers and the git variables it inherited, so a hook that only cleared the
variables after the first Git call cannot pass.
"""

from __future__ import annotations

import os
import pathlib
import shutil
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]
HOOKS = ROOT / ".githooks"

#: Stands in for `scripts/setup-gradle-home.py`. It records the tree it ran in
#: and the git variables it inherited, and prints the home it would have set up.
RECORDER = """#!/usr/bin/env python3
import os
import pathlib

log = pathlib.Path(os.environ['SETUP_LOG'])
log.parent.mkdir(parents=True, exist_ok=True)
with log.open('a', encoding='utf-8') as handle:
    handle.write(os.getcwd() + '\\n')
env_log = os.environ.get('ENV_LOG')
if env_log:
    seen = sorted(
        f'{name}={os.environ[name]}'
        for name in os.environ
        if name.startswith('GIT_')
    )
    pathlib.Path(env_log).write_text('\\n'.join(seen), encoding='utf-8')
print('/tmp/gradle-home')
"""


class LifecycleHookTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = pathlib.Path(tempfile.mkdtemp(prefix="lifecycle-hooks-"))
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.repo = self.tmp / "repo"
        self.repo.mkdir()
        self.calls = self.tmp / "calls.txt"
        self.env_log = self.tmp / "env.txt"

        self._git("init", "-q", "-b", "main", cwd=self.repo)
        self._git("config", "user.email", "hooks@example.com", cwd=self.repo)
        self._git("config", "user.name", "Hooks Test", cwd=self.repo)
        self._git("config", "commit.gpgsign", "false", cwd=self.repo)
        self._git("config", "core.hooksPath", ".githooks", cwd=self.repo)

        self._copy(HOOKS / "post-checkout", self.repo / ".githooks" / "post-checkout")
        self._copy(
            ROOT / "scripts" / "hooks" / "post-checkout-tasks.sh",
            self.repo / "scripts" / "hooks" / "post-checkout-tasks.sh",
        )
        self._copy(
            ROOT / "scripts" / "src" / "sgate" / "gatekit" / "gitenv.py",
            self.repo / "scripts" / "src" / "sgate" / "gatekit" / "gitenv.py",
        )
        recorder = self.repo / "scripts" / "setup-gradle-home.py"
        recorder.parent.mkdir(parents=True, exist_ok=True)
        recorder.write_text(RECORDER, encoding="utf-8")
        recorder.chmod(0o755)

        (self.repo / "README.md").write_text("fixture\n", encoding="utf-8")
        self._git("add", "-A", cwd=self.repo)
        self._git("commit", "-q", "-m", "seed", cwd=self.repo)

    def _copy(self, source: pathlib.Path, target: pathlib.Path) -> None:
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(source, target)
        target.chmod(0o755)

    def _env(self, cwd: pathlib.Path, **updates: str) -> dict[str, str]:
        env = dict(os.environ)
        for name in ("GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE", "GIT_COMMON_DIR"):
            env.pop(name, None)
        env["GIT_CEILING_DIRECTORIES"] = str(self.tmp)
        env["GIT_AUTHOR_NAME"] = env["GIT_COMMITTER_NAME"] = "Hooks Test"
        env["GIT_AUTHOR_EMAIL"] = env["GIT_COMMITTER_EMAIL"] = "hooks@example.com"
        env["SETUP_LOG"] = str(self.calls)
        env["ENV_LOG"] = str(self.env_log)
        env.update(updates)
        return env

    def _git(
        self,
        *args: str,
        cwd: pathlib.Path,
        env: dict[str, str] | None = None,
        check: bool = True,
    ) -> subprocess.CompletedProcess[str]:
        return subprocess.run(
            ["git", *args],
            cwd=cwd,
            capture_output=True,
            text=True,
            check=check,
            env=env or self._env(cwd),
        )

    def _recorded_trees(self) -> list[pathlib.Path]:
        if not self.calls.is_file():
            return []
        return [
            pathlib.Path(line)
            for line in self.calls.read_text(encoding="utf-8").splitlines()
            if line
        ]

    def test_a_branch_checkout_provisions_the_gradle_home(self):
        self._git("checkout", "-q", "-b", "next", cwd=self.repo)

        trees = self._recorded_trees()
        self.assertEqual(1, len(trees), trees)
        self.assertEqual(self.repo.resolve(), trees[0].resolve())

    def test_a_checkout_in_a_linked_worktree_provisions_its_own_home(self):
        worktree = self.tmp / "worktree"
        self._git("worktree", "add", "-q", "--detach", str(worktree), "HEAD", cwd=self.repo)
        self.calls.unlink(missing_ok=True)

        self._git("checkout", "-q", "-b", "linked", cwd=worktree)

        trees = self._recorded_trees()
        self.assertEqual(1, len(trees), trees)
        self.assertEqual(worktree.resolve(), trees[0].resolve())

    def test_a_file_checkout_does_not_run_the_branch_setup(self):
        """Git's third argument is 0 for a file checkout: that is not branch work."""
        self.calls.unlink(missing_ok=True)

        self._git("checkout", "-q", "--", "README.md", cwd=self.repo)

        self.assertEqual([], self._recorded_trees())

    def test_a_new_worktree_says_where_its_gradle_home_is(self):
        worktree = self.tmp / "worktree"

        result = self._git(
            "worktree", "add", "-q", "--detach", str(worktree), "HEAD", cwd=self.repo
        )

        self.assertIn("new worktree", result.stdout + result.stderr)

    def test_a_foreign_git_environment_cannot_redirect_the_hook(self):
        outer = self.tmp / "outer"
        outer.mkdir()
        self._git("init", "-q", "-b", "main", cwd=outer)
        env = self._env(
            self.repo,
            GIT_DIR=str(outer / ".git"),
            GIT_WORK_TREE=str(outer),
            GIT_INDEX_FILE=str(outer / ".git" / "index"),
            GIT_COMMON_DIR=str(outer / ".git"),
            GIT_OBJECT_DIRECTORY=str(outer / ".git" / "objects"),
            GIT_ALTERNATE_OBJECT_DIRECTORIES=str(outer / ".git" / "objects"),
            GIT_QUARANTINE_PATH=str(outer / ".git" / "quarantine"),
        )

        result = subprocess.run(
            [str(self.repo / ".githooks" / "post-checkout"), "old", "new", "1"],
            cwd=self.repo,
            capture_output=True,
            text=True,
            check=False,
            env=env,
        )

        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        trees = self._recorded_trees()
        self.assertEqual(1, len(trees), trees)
        self.assertEqual(self.repo.resolve(), trees[0].resolve())
        self.assertEqual("", self._git("status", "--short", cwd=outer).stdout)
        # Nothing that names a repository reaches the child command: the
        # cleanup happens before the first git call, not after it.
        seen = self.env_log.read_text(encoding="utf-8").split()
        for name in (
            "GIT_DIR",
            "GIT_WORK_TREE",
            "GIT_INDEX_FILE",
            "GIT_COMMON_DIR",
            "GIT_OBJECT_DIRECTORY",
            "GIT_ALTERNATE_OBJECT_DIRECTORIES",
            "GIT_QUARANTINE_PATH",
        ):
            self.assertFalse(
                any(line.startswith(f"{name}=") for line in seen),
                f"{name} reached the child command: {seen}",
            )

    def test_the_hook_does_not_regenerate_the_decisions_digest(self):
        """The digest is generated documentation, not a prerequisite for a checkout."""
        tasks = (ROOT / "scripts" / "hooks" / "post-checkout-tasks.sh").read_text(encoding="utf-8")
        self.assertNotIn("refresh-decisions-digest", tasks)

    def test_running_the_hook_again_is_safe(self):
        """A checkout that runs twice is two checkouts, not a broken one.

        The provisioning is idempotent (`scripts/tests/test_setup_gradle_home.py`
        proves that of the script); this is the hook around it: run again, and
        the checkout still succeeds.
        """
        hook = str(self.repo / ".githooks" / "post-checkout")
        for _ in range(2):
            result = subprocess.run(
                [hook, "old", "new", "1"],
                cwd=self.repo,
                capture_output=True,
                text=True,
                check=False,
                env=self._env(self.repo),
            )
            self.assertEqual(0, result.returncode, result.stdout + result.stderr)

        self.assertEqual(2, len(self._recorded_trees()))
        self.assertEqual("", self._git("status", "--short", cwd=self.repo).stdout)

    def test_a_failed_gradle_home_setup_leaves_the_checkout_alive(self):
        """A failed optimisation must not fail the checkout.

        The private Gradle home is an optimisation: without it, builds fall
        back to the shared home. A checkout that says so and succeeds is the
        contract; a checkout that fails because a home could not be built is
        a broken repository.
        """
        failing = self.repo / "scripts" / "setup-gradle-home.py"
        failing.write_text(
            "#!/usr/bin/env python3\n"
            "import sys\n"
            'print("the private home could not be created", file=sys.stderr)\n'
            "sys.exit(1)\n",
            encoding="utf-8",
        )
        failing.chmod(0o755)

        result = subprocess.run(
            [str(self.repo / ".githooks" / "post-checkout"), "old", "new", "1"],
            cwd=self.repo,
            capture_output=True,
            text=True,
            check=False,
            env=self._env(self.repo),
        )

        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("share", result.stdout + result.stderr)

    def test_there_is_no_post_merge_hook(self):
        """A merge has nothing to provision: the worktree it happens in is already set up."""
        self.assertFalse((HOOKS / "post-merge").exists())


if __name__ == "__main__":
    unittest.main()
