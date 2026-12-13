"""Tests for the checkout and merge hooks at the git boundary.

The hooks clear the repository variables git exports before they run any child
command. These tests exercise ordinary checkout, a linked worktree and merge,
then invoke a hook with variables pointing at a different repository. The fake
`hk` records the tree its child Git command discovers, so a hook that only
cleared the variables after the first Git call cannot pass.
"""

from __future__ import annotations

import os
import pathlib
import shutil
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]
HOOKS = ROOT / '.githooks'

FAKE_HK = """#!/usr/bin/env bash
tree="$(git rev-parse --show-toplevel)"
printf '%s|%s|%s\n' "$PWD" "$*" "$tree" >> "$HK_CALLS"
if [ -n "${HK_ENV_LOG:-}" ]; then
    env | grep -E '^GIT_' | sort > "$HK_ENV_LOG"
fi
exit 0
"""


class LifecycleHookTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = pathlib.Path(tempfile.mkdtemp(prefix='lifecycle-hooks-'))
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.repo = self.tmp / 'repo'
        self.repo.mkdir()
        self.bin = self.tmp / 'bin'
        self.bin.mkdir()
        hk = self.bin / 'hk'
        hk.write_text(FAKE_HK, encoding='utf-8')
        hk.chmod(0o755)
        self.calls = self.tmp / 'calls.txt'

        self._git('init', '-q', '-b', 'main', cwd=self.repo)
        self._git('config', 'user.email', 'hooks@example.com', cwd=self.repo)
        self._git('config', 'user.name', 'Hooks Test', cwd=self.repo)
        self._git('config', 'commit.gpgsign', 'false', cwd=self.repo)
        self._git('config', 'core.hooksPath', '.githooks', cwd=self.repo)
        for name in ('post-checkout', 'post-merge'):
            target = self.repo / '.githooks' / name
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(HOOKS / name, target)
        gitenv = self.repo / 'scripts' / 'src' / 'sgate' / 'gatekit' / 'gitenv.py'
        gitenv.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(ROOT / 'scripts' / 'src' / 'sgate' / 'gatekit' / 'gitenv.py', gitenv)
        (self.repo / 'README.md').write_text('fixture\n', encoding='utf-8')
        self._git('add', '-A', cwd=self.repo)
        self._git('commit', '-q', '-m', 'seed', cwd=self.repo)

    def _env(self, cwd: pathlib.Path, **updates: str) -> dict[str, str]:
        env = dict(os.environ)
        for name in ('GIT_DIR', 'GIT_WORK_TREE', 'GIT_INDEX_FILE', 'GIT_COMMON_DIR'):
            env.pop(name, None)
        env['GIT_CEILING_DIRECTORIES'] = str(self.tmp)
        env['GIT_AUTHOR_NAME'] = env['GIT_COMMITTER_NAME'] = 'Hooks Test'
        env['GIT_AUTHOR_EMAIL'] = env['GIT_COMMITTER_EMAIL'] = 'hooks@example.com'
        env['PATH'] = f'{self.bin}{os.pathsep}{env["PATH"]}'
        env['HK_CALLS'] = str(self.calls)
        env.update(updates)
        return env

    def _git(
        self,
        *args: str,
        cwd: pathlib.Path,
        env: dict[str, str] | None = None,
    ) -> subprocess.CompletedProcess[str]:
        return subprocess.run(
            ['git', *args],
            cwd=cwd,
            capture_output=True,
            text=True,
            check=True,
            env=env or self._env(cwd),
        )

    def _read_calls(self) -> list[tuple[pathlib.Path, str, pathlib.Path]]:
        if not self.calls.is_file():
            return []
        return [
            (pathlib.Path(cwd), arguments, pathlib.Path(tree))
            for cwd, arguments, tree in (
                line.split('|', 2) for line in self.calls.read_text(encoding='utf-8').splitlines()
            )
        ]

    def test_an_ordinary_checkout_runs_the_hook_in_its_repository(self):
        self._git('checkout', '-q', '-b', 'next', cwd=self.repo)

        calls = self._read_calls()
        self.assertEqual(1, len(calls), calls)
        cwd, arguments, tree = calls[0]
        self.assertEqual(self.repo.resolve(), cwd.resolve())
        self.assertEqual(self.repo.resolve(), tree.resolve())
        self.assertTrue(arguments.startswith('run post-checkout '), arguments)

    def test_a_checkout_in_a_linked_worktree_runs_its_own_hook(self):
        worktree = self.tmp / 'worktree'
        self._git('worktree', 'add', '-q', '--detach', str(worktree), 'HEAD', cwd=self.repo)
        self.calls.unlink(missing_ok=True)

        self._git('checkout', '-q', '-b', 'linked', cwd=worktree)

        calls = self._read_calls()
        self.assertEqual(1, len(calls), calls)
        cwd, arguments, tree = calls[0]
        self.assertEqual(worktree.resolve(), cwd.resolve())
        self.assertEqual(worktree.resolve(), tree.resolve())
        self.assertTrue(arguments.startswith('run post-checkout '), arguments)

    def test_merge_runs_the_post_merge_hook(self):
        self._git('checkout', '-q', '-b', 'feature', cwd=self.repo)
        (self.repo / 'feature.txt').write_text('feature\n', encoding='utf-8')
        self._git('add', 'feature.txt', cwd=self.repo)
        self._git('commit', '-q', '-m', 'feature', cwd=self.repo)
        self._git('checkout', '-q', 'main', cwd=self.repo)
        self.calls.unlink(missing_ok=True)

        self._git('merge', '-q', '--no-ff', '-m', 'merge feature', 'feature', cwd=self.repo)

        calls = self._read_calls()
        self.assertEqual(1, len(calls), calls)
        cwd, arguments, tree = calls[0]
        self.assertEqual(self.repo.resolve(), cwd.resolve())
        self.assertEqual(self.repo.resolve(), tree.resolve())
        self.assertEqual('run post-merge 0', arguments)

    def test_a_foreign_git_environment_cannot_redirect_the_hook(self):
        outer = self.tmp / 'outer'
        outer.mkdir()
        self._git('init', '-q', '-b', 'main', cwd=outer)
        env_log = self.tmp / 'env.txt'
        env = self._env(
            self.repo,
            GIT_DIR=str(outer / '.git'),
            GIT_WORK_TREE=str(outer),
            GIT_INDEX_FILE=str(outer / '.git' / 'index'),
            GIT_COMMON_DIR=str(outer / '.git'),
            GIT_OBJECT_DIRECTORY=str(outer / '.git' / 'objects'),
            GIT_ALTERNATE_OBJECT_DIRECTORIES=str(outer / '.git' / 'objects'),
            GIT_QUARANTINE_PATH=str(outer / '.git' / 'quarantine'),
            HK_ENV_LOG=str(env_log),
        )

        result = subprocess.run(
            [str(self.repo / '.githooks' / 'post-checkout'), 'old', 'new', '1'],
            cwd=self.repo,
            capture_output=True,
            text=True,
            check=False,
            env=env,
        )

        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        calls = self._read_calls()
        self.assertEqual(1, len(calls), calls)
        cwd, _arguments, tree = calls[0]
        self.assertEqual(self.repo.resolve(), cwd.resolve())
        self.assertEqual(self.repo.resolve(), tree.resolve())
        self.assertEqual('', self._git('status', '--short', cwd=outer).stdout)
        # Nothing that names a repository reaches the child command: the
        # cleanup happens before the first git call, not after it.
        seen = env_log.read_text(encoding='utf-8').split()
        for name in (
            'GIT_DIR',
            'GIT_WORK_TREE',
            'GIT_INDEX_FILE',
            'GIT_COMMON_DIR',
            'GIT_OBJECT_DIRECTORY',
            'GIT_ALTERNATE_OBJECT_DIRECTORIES',
            'GIT_QUARANTINE_PATH',
        ):
            self.assertFalse(
                any(line.startswith(f'{name}=') for line in seen),
                f'{name} reached the child command: {seen}',
            )


if __name__ == '__main__':
    unittest.main()
