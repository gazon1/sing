"""Tests for setup-worktree.py — the bare flag it MUST write and the SSH keepalive it must NOT.

One script, three contracts, each held on a throwaway repository — the real
worktrees of this machine are never touched:

  - the SSH keepalive. The pre-push hook takes a detekt verdict, and git
    opens its SSH connection to the remote *before* the hook runs. A verdict
    that takes minutes leaves the connection idle, GitHub closes it, and the
    push fails with 141 — after the hook printed its own verdict and said the
    tree was clean. Measured on 2026-10-28, on the first push of the
    pushed-tree verdict. The remedy is a client-side keepalive, and it now
    lives in the SHARED config, written by the `just setup-hooks` recipe: the
    keepalive is harmless in every worktree, and a per-worktree copy had to
    be applied by hand in each one — so a fresh worktree, or the canonical
    checkout, could still lose the connection. So the worktree script sets no
    core.sshCommand of its own, and a core.sshCommand that already exists is
    left alone — the value may carry a different binary, a port or an
    identity, and overwriting it would break the push in a way nobody would
    read as this.

  - the `extensions.worktreeConfig` switch and the `core.bare = false` that
    has to live in every worktree's own config once that switch is on. The
    switch is repo-wide, and turning it on makes git read `core.bare` from
    the PER-WORKTREE config. A worktree created before the switch has no
    `core.bare = false` there, so it is taken for a bare repository and every
    command that needs a work tree dies with "fatal: this operation must be
    run in a work tree". Measured on 2026-10-23: one run of the setup script
    in one worktree made every worktree of this repository unusable, and the
    shared `core.bare` was corrupted on the way. The bare repository's own
    main entry is a separate fixture: it is the repository, not a worktree of
    it, and it must stay bare.

  - the knobs the script documents: the `.env` of the canonical checkout is
    copied here with mode 600, an `.env` that is already here is NOT
    overwritten (the file holds the secrets a local run needs, it is
    gitignored, and it lives in ONE place; replacing a hand-made file with
    the canonical one would swap one set of secrets for another without
    saying so), and the venv goes where `SINGULARITY_TOOLS_VENV` says it goes
    (the header of the script has always said the variable chooses where the
    venv goes, and the script always ignored it — a knob that does nothing is
    worse than no knob).

The fixtures are throwaway layouts, not mocks: a canonical checkout with a
`.env`, a linked worktree of it, and the real script copied in. The script
resolves the git dir and the common dir WITHOUT git — from the `.git` file
that names the git dir — so the layout can be built to match.

Nothing here writes to the shared git config of any real repository: the
fixtures' git commands run in the sandbox environment of `git_sandbox`, and
the only configuration the script writes belongs to the fixture's own
repository.
"""

from __future__ import annotations

import os
import pathlib
import shutil
import stat
import subprocess
import sys
import tempfile
import unittest

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
SCRIPT = REPO_ROOT / 'scripts' / 'setup-worktree.py'
HELPER = REPO_ROOT / 'scripts' / 'git_layout.py'
sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))

from git_sandbox import assert_own_repository, sandbox_env  # noqa: E402
from git_sandbox import git as _git

# The script asks for a Gradle home before it does anything else; a stub keeps
# the test from touching the developer's real one.
STUB_GRADLE_HOME = """#!/usr/bin/env python3
import tempfile

print(tempfile.mkdtemp())
"""

#: The contents of the canonical checkout's `.env`.
CANONICAL_ENV = 'API_TOKEN=canonical-secret\n'


def install_script(root: pathlib.Path) -> pathlib.Path:
    """Copy the script, the layout helper and a Gradle-home stub into a checkout.

    @param root: the checkout the script is installed in.
    @return: the installed script.
    """
    scripts = root / 'scripts'
    scripts.mkdir(parents=True, exist_ok=True)
    stub = scripts / 'setup-gradle-home.py'
    stub.write_text(STUB_GRADLE_HOME, encoding='utf-8')
    target = scripts / 'setup-worktree.py'
    target.write_text(SCRIPT.read_text(encoding='utf-8'), encoding='utf-8')
    target.chmod(0o755)
    # The layout helper travels with the script: it is where the checkout
    # keeps what both scripts read.
    helper = scripts / 'git_layout.py'
    helper.write_text(HELPER.read_text(encoding='utf-8'), encoding='utf-8')
    return target


def make_venv(directory: pathlib.Path) -> pathlib.Path:
    """A venv that is already there, so nothing reaches the network.

    @param directory: the venv directory to create.
    @return: the venv directory.
    """
    (directory / 'bin').mkdir(parents=True, exist_ok=True)
    python = directory / 'bin' / 'python'
    python.write_text('#!/bin/sh\n', encoding='utf-8')
    python.chmod(0o755)
    return directory


class SandboxCase(unittest.TestCase):
    """The fixture's own environment: git cannot reach past the fixture's tree.

    Git exports `GIT_DIR` (and `GIT_WORK_TREE`, `GIT_INDEX_FILE`,
    `GIT_COMMON_DIR`) for the hooks it runs, and a fixture that runs inside a
    hook inherits them — so the script's writes would land in the developer's
    repository instead of the fixture's. The scrubbing and the ceiling make
    the write fail instead, and the test says so.
    """

    def setUp(self) -> None:
        self.tmp = pathlib.Path(tempfile.mkdtemp(prefix='setup-worktree-'))
        self.addCleanup(shutil.rmtree, self.tmp, True)

    def _env(self) -> dict[str, str]:
        """An environment in which git cannot reach past the fixture's own tree."""
        return sandbox_env(self.tmp)

    def _run(self, script: pathlib.Path, cwd: pathlib.Path,
             **extra_env: str) -> subprocess.CompletedProcess:
        """Run the script under test.

        @param script: the script to run.
        @param cwd: the directory to run it in.
        @param extra_env: environment variables to add.
        @return: the completed process.
        """
        env = self._env()
        env.update(extra_env)
        return subprocess.run(
            [sys.executable, str(script)],
            cwd=cwd,
            capture_output=True,
            text=True,
            env=env,
        )

    def _config_get(self, config_file: pathlib.Path, key: str) -> str:
        """A value read straight out of a config file.

        @param config_file: the config file.
        @param key: the key to read.
        @return: the value, stripped.
        """
        result = subprocess.run(
            ['git', 'config', '--file', str(config_file), '--get', key],
            env=self._env(),
            capture_output=True, text=True,
        )
        return result.stdout.strip()

    def _status(self, worktree: pathlib.Path) -> subprocess.CompletedProcess:
        """`git status` in a worktree.

        @param worktree: the worktree.
        @return: the completed process.
        """
        return subprocess.run(
            ['git', 'status'], cwd=worktree, capture_output=True, text=True,
            env=self._env(),
        )


class SetupWorktreeSshTest(SandboxCase):
    """The SSH keepalive the script must NOT set, and must not overwrite."""

    def setUp(self) -> None:
        super().setUp()
        self.repo = self.tmp / 'repo'
        self.repo.mkdir()
        _git('init', '-q', '-b', 'main', cwd=self.repo, env=self._env())
        self.script = install_script(self.repo)
        assert_own_repository(self, self.repo, self._env())

    def _ssh_command(self) -> str:
        """The effective core.sshCommand (worktree value, else shared value)."""
        result = subprocess.run(
            ['git', 'config', '--get', 'core.sshCommand'],
            cwd=self.repo,
            capture_output=True,
            text=True,
            env=self._env(),
        )
        return result.stdout.strip()

    def test_the_script_sets_no_ssh_command(self):
        result = self._run(self.script, self.repo)

        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual('', self._ssh_command())
        self.assertNotIn('ServerAliveInterval', result.stdout)

    def test_a_configured_ssh_command_is_left_alone(self):
        _git(
            'config', 'core.sshCommand', 'ssh -p 2222 -i /home/me/key',
            cwd=self.repo, env=self._env(),
        )

        result = self._run(self.script, self.repo)

        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual('ssh -p 2222 -i /home/me/key', self._ssh_command())


class SetupWorktreeBareFlagTest(SandboxCase):
    """The bare flag — a repo-wide switch that breaks every worktree at once.

    Four properties are held here, each on a throwaway repository:

      - a worktree without the flag is repaired, and works afterwards;
      - the OTHER worktrees of the same repository keep working;
      - the shared config keeps its own `core.bare`, and gains no hooks path;
      - a second run changes nothing.
    """

    def setUp(self) -> None:
        super().setUp()
        self.bare = self.tmp / 'bare.git'
        subprocess.run(
            ['git', 'init', '-q', '--bare', str(self.bare)],
            check=True, capture_output=True, text=True, env=self._env(),
        )
        self.wt1 = self.tmp / 'wt1'
        self.wt2 = self.tmp / 'wt2'
        for name, path in (('b1', self.wt1), ('b2', self.wt2)):
            subprocess.run(
                ['git', '-C', str(self.bare), 'worktree', 'add', str(path), '-b', name],
                check=True, capture_output=True, text=True, env=self._env(),
            )
        self.script = install_script(self.wt1)

    def _shared_config(self) -> pathlib.Path:
        """The shared config of the fixture's repository."""
        return self.bare / 'config'

    def _worktree_config(self, name: str) -> pathlib.Path:
        """The per-worktree config of one worktree.

        @param name: the worktree's directory name under worktrees/.
        @return: the config file.
        """
        return self.bare / 'worktrees' / name / 'config.worktree'

    def test_a_worktree_without_the_bare_flag_is_repaired(self):
        """The defect itself: the extension is on, the worktree predates it."""
        subprocess.run(
            ['git', '-C', str(self.bare), 'config', 'extensions.worktreeConfig', 'true'],
            env=self._env(),
            check=True,
        )

        broken = self._status(self.wt1)
        self.assertNotEqual(0, broken.returncode, broken.stdout + broken.stderr)
        self.assertIn('must be run in a work tree', broken.stderr)

        result = self._run(self.script, self.wt1)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)

        repaired = self._status(self.wt1)
        self.assertEqual(0, repaired.returncode, repaired.stdout + repaired.stderr)
        config = self._worktree_config('wt1')
        self.assertEqual('false', self._config_get(config, 'core.bare'))
        self.assertEqual('.githooks', self._config_get(config, 'core.hooksPath'))

    def test_the_other_worktrees_keep_working(self):
        """Turning the extension on must not break the worktrees it did not touch."""
        result = self._run(self.script, self.wt1)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)

        self.assertEqual(0, self._status(self.wt1).returncode)
        other = self._status(self.wt2)
        self.assertEqual(0, other.returncode, other.stdout + other.stderr)
        self.assertEqual('false', self._config_get(self._worktree_config('wt2'), 'core.bare'))

    def test_the_shared_config_keeps_its_bare_flag(self):
        """A `core.bare = false` in the shared config would un-bare the repository."""
        self.assertEqual('true', self._config_get(self._shared_config(), 'core.bare'))

        result = self._run(self.script, self.wt1)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)

        self.assertEqual('true', self._config_get(self._shared_config(), 'core.bare'))
        self.assertEqual('', self._config_get(self._shared_config(), 'core.hooksPath'))

    def test_the_bare_repository_itself_stays_bare(self):
        """The main entry of a bare repository is not a worktree, and must not become one."""
        result = self._run(self.script, self.wt1)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)

        self.assertFalse((self.bare / 'config.worktree').exists())
        is_bare = subprocess.run(
            ['git', '-C', str(self.bare), 'rev-parse', '--is-bare-repository'],
            env=self._env(),
            capture_output=True, text=True,
        )
        self.assertEqual('true', is_bare.stdout.strip())

    def test_an_unreadable_git_file_is_reported_by_the_script(self):
        """The script says which file is wrong; it does not pass git's complaint on."""
        if os.geteuid() == 0:
            self.skipTest('root reads every file — the permission is not in the way')
        git_file = self.wt1 / '.git'
        git_file.chmod(0o000)
        try:
            result = self._run(self.script, self.wt1)
        finally:
            git_file.chmod(0o644)

        self.assertEqual(1, result.returncode, result.stdout + result.stderr)
        self.assertIn('is not readable', result.stderr)

    def test_running_the_script_twice_changes_nothing(self):
        """Idempotent: the second run leaves both configs byte for byte as they were."""
        first = self._run(self.script, self.wt1)
        self.assertEqual(0, first.returncode, first.stdout + first.stderr)
        worktree_config = self._worktree_config('wt1').read_text(encoding='utf-8')
        shared_config = self._shared_config().read_text(encoding='utf-8')

        second = self._run(self.script, self.wt1)
        self.assertEqual(0, second.returncode, second.stdout + second.stderr)

        self.assertEqual(worktree_config, self._worktree_config('wt1').read_text(encoding='utf-8'))
        self.assertEqual(shared_config, self._shared_config().read_text(encoding='utf-8'))
        self.assertEqual(0, self._status(self.wt1).returncode)


class SetupWorktreeMainEntryTest(SandboxCase):
    """The bare repository's own main entry: the repository, not a worktree of it.

    On this machine the canonical checkout IS that main entry: its `.git` is a
    DIRECTORY that is the bare repository itself (`core.bare = true`), and
    every other checkout is a linked worktree of it. The two look alike from
    the outside — in both, `.git` is a directory and the git dir is the common
    dir — and they differ in the shared config.

    Run in the main entry, the script must not write `core.bare = false` into
    that entry's own `config.worktree`. The value would make git answer
    `false` to `--is-bare-repository` there: the bare repository would claim a
    working tree, and the repository's own files would become one. The damage
    is silent — the script succeeds.
    """

    def setUp(self) -> None:
        super().setUp()
        self.main = self.tmp / 'main'
        self.main.mkdir()
        # The bare repository IS the `.git` directory of the main entry.
        self.bare = self.main / '.git'
        subprocess.run(
            ['git', 'init', '-q', '--bare', str(self.bare)],
            check=True, capture_output=True, text=True, env=self._env(),
        )
        self.wt1 = self.tmp / 'wt1'
        subprocess.run(
            ['git', '-C', str(self.bare), 'worktree', 'add', str(self.wt1), '-b', 'b1'],
            check=True, capture_output=True, text=True, env=self._env(),
        )
        self.script = install_script(self.main)

    def _is_bare(self) -> str:
        """What git says about the main entry: `true` or `false`."""
        result = subprocess.run(
            ['git', '-C', str(self.main), 'rev-parse', '--is-bare-repository'],
            env=self._env(),
            capture_output=True, text=True,
        )
        return result.stdout.strip()

    def test_the_bare_repository_itself_is_not_un_bared(self):
        """The main entry keeps its bare flag, and no `core.bare = false` is written."""
        result = self._run(self.script, self.main)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)

        self.assertEqual('true', self._is_bare())
        self.assertNotEqual('false', self._config_get(self.bare / 'config.worktree', 'core.bare'))
        self.assertEqual('true', self._config_get(self.bare / 'config', 'core.bare'))

    def test_the_linked_worktree_is_repaired_all_the_same(self):
        """The main entry is not repaired, but the worktrees of it still are."""
        result = self._run(self.script, self.main)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)

        status = self._status(self.wt1)
        self.assertEqual(0, status.returncode, status.stdout + status.stderr)
        self.assertEqual(
            'false',
            self._config_get(self.bare / 'worktrees' / 'wt1' / 'config.worktree', 'core.bare'),
        )


class SetupWorktreeBareRepositoryTest(SandboxCase):
    """The bare repository ITSELF: the repository, not a worktree of it.

    A `core.bare = false` written into the main entry of a bare repository
    turns that repository into a non-bare one — and nothing else in the tree
    would notice. The script must leave the bare flag alone there, and repair
    the worktrees of it all the same.

    The layout is the one that makes the resolution WITHOUT git necessary:
    the bare repository has no `.git` of its own, so the checkout the script
    stands in IS the git dir — and the helper sits next to the script, named
    by `GIT_LAYOUT_HELPER`.
    """

    def setUp(self) -> None:
        super().setUp()
        self.home = self.tmp / 'home'
        self.home.mkdir()

        self.bare = self.tmp / 'bare.git'
        self.bare.mkdir()
        _git('init', '-q', '--bare', cwd=self.bare, env=self._env())

        self.linked = self.tmp / 'linked'
        _git(
            'worktree', 'add', '-q', '-b', 'b1', str(self.linked),
            cwd=self.bare, env=self._env(),
        )
        self.script = install_script(self.bare)

    def _env(self) -> dict[str, str]:
        env = super()._env()
        env['HOME'] = str(self.home)
        # A bare repository's `config` is a FILE, not a directory: there is no
        # config/ to carry the layout helper in. It sits next to the script
        # instead, and GIT_LAYOUT_HELPER says so.
        env['GIT_LAYOUT_HELPER'] = str(self.bare / 'scripts' / 'git_layout.py')
        return env

    def test_the_bare_repository_itself_is_not_un_bared(self):
        """The bare flag of the repository itself is left alone."""
        result = self._run(self.script, self.bare)

        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual(
            'true',
            self._config_get(self.bare / 'config', 'core.bare'),
            'the bare repository was un-bared',
        )
        self.assertNotEqual(
            'false',
            self._config_get(self.bare / 'config.worktree', 'core.bare'),
            "the bare repository's main entry was given a core.bare = false",
        )
        self.assertIn('bare repository itself', result.stdout)

    def test_the_linked_worktree_is_repaired_all_the_same(self):
        """The worktrees of the repository still get their bare flag."""
        result = self._run(self.script, self.bare)

        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual(
            'false',
            self._config_get(
                self.bare / 'worktrees' / 'linked' / 'config.worktree', 'core.bare',
            ),
        )

    def test_the_script_refuses_to_run_without_the_layout_helper(self):
        """The helper is where the layout lives; without it there is no answer."""
        (self.bare / 'scripts' / 'git_layout.py').unlink()

        result = self._run(self.script, self.bare)

        self.assertNotEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn('layout helper is missing', result.stderr)


class SetupWorktreeEnvironmentTest(SandboxCase):
    """The knobs the script documents: the venv's place and the `.env` copy."""

    def setUp(self) -> None:
        super().setUp()
        self.canonical = self.tmp / 'canonical'
        self.canonical.mkdir()
        _git('init', '-q', '-b', 'main', cwd=self.canonical, env=self._env())
        (self.canonical / 'README.md').write_text('the canonical checkout\n', encoding='utf-8')
        _git('add', '-A', cwd=self.canonical, env=self._env())
        _git('commit', '-q', '-m', 'initial', cwd=self.canonical, env=self._env())
        self.worktree = self.tmp / 'worktree'
        _git(
            'worktree', 'add', '-b', 'feature', str(self.worktree),
            cwd=self.canonical, env=self._env(),
        )
        self.script = install_script(self.worktree)

    # ── the venv knob ──────────────────────────────────────────────────────

    def test_the_documented_knob_chooses_where_the_venv_goes(self):
        """The header says the variable chooses the venv's path, so it must."""
        chosen = make_venv(self.tmp / 'chosen-venv')

        result = self._run(self.script, self.worktree, SINGULARITY_TOOLS_VENV=str(chosen))

        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn(
            f'Python venv  -> {chosen}',
            result.stdout,
            'the knob did not decide where the venv goes:\n' + result.stdout,
        )
        self.assertIn('(already there)', result.stdout)

    def test_without_the_knob_the_venv_is_named_after_the_worktree(self):
        """The default is unchanged — the knob adds a choice, it does not remove one."""
        home = self.tmp / 'home'
        home.mkdir()
        expected = home / '.venvs' / f'singularity-todo-{self.worktree.name}'

        result = self._run(self.script, self.worktree, HOME=str(home))

        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn(f'Python venv  -> {expected}', result.stdout)

    # ── the `.env` copy ────────────────────────────────────────────────────

    def test_the_env_of_the_canonical_checkout_is_copied_here(self):
        """The canonical checkout is the one place the file lives."""
        (self.canonical / '.env').write_text(CANONICAL_ENV, encoding='utf-8')

        result = self._run(self.script, self.worktree)

        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        copied = self.worktree / '.env'
        self.assertTrue(copied.exists(), 'the .env was not copied:\n' + result.stdout)
        self.assertEqual(
            CANONICAL_ENV,
            copied.read_text(encoding='utf-8'),
            'the copied file is not the canonical one',
        )
        self.assertIn(f'copied from {self.canonical}', result.stdout)

    def test_the_copied_env_is_private_to_its_owner(self):
        """The file holds secrets: it is readable by its owner and by nobody else."""
        (self.canonical / '.env').write_text(CANONICAL_ENV, encoding='utf-8')

        result = self._run(self.script, self.worktree)

        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        mode = stat.S_IMODE((self.worktree / '.env').stat().st_mode)
        self.assertEqual(
            0o600, mode,
            f'the copied .env has mode {mode:o}, expected 600',
        )

    def test_an_env_that_is_already_here_is_not_overwritten(self):
        """A file that is already here was put there by hand."""
        (self.canonical / '.env').write_text(CANONICAL_ENV, encoding='utf-8')
        mine = self.worktree / '.env'
        mine.write_text('API_TOKEN=mine\n', encoding='utf-8')

        result = self._run(self.script, self.worktree)

        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn('already here', result.stdout)
        self.assertEqual(
            'API_TOKEN=mine\n',
            mine.read_text(encoding='utf-8'),
            'the .env that was already here was replaced by the canonical one',
        )


class SetupWorktreeSeparateGitDirTest(SandboxCase):
    """The layout in which the shared git dir sits BESIDE the checkout.

    The common dir is then `…/checkout.git`, and its parent is not the
    canonical checkout — the checkout is the directory beside it. A lookup
    that only knows the parent finds nothing, and the worktree is left without
    the secrets a local run needs.
    """

    def setUp(self) -> None:
        super().setUp()
        self.canonical = self.tmp / 'canonical'
        self.canonical.mkdir()
        _git(
            'init', '-q', '-b', 'main',
            '--separate-git-dir', str(self.tmp / 'canonical.git'),
            str(self.canonical),
            cwd=self.tmp,
            env=self._env(),
        )
        (self.canonical / 'README.md').write_text('the canonical checkout\n', encoding='utf-8')
        _git('add', '-A', cwd=self.canonical, env=self._env())
        _git('commit', '-q', '-m', 'initial', cwd=self.canonical, env=self._env())
        self.worktree = self.tmp / 'worktree'
        _git(
            'worktree', 'add', '-b', 'feature', str(self.worktree),
            cwd=self.canonical, env=self._env(),
        )
        self.script = install_script(self.worktree)

    def test_the_env_is_found_in_the_checkout_beside_the_git_dir(self):
        (self.canonical / '.env').write_text(CANONICAL_ENV, encoding='utf-8')

        result = self._run(self.script, self.worktree)

        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        copied = self.worktree / '.env'
        self.assertTrue(
            copied.exists(),
            'the .env was not found in the layout with a separate git dir:\n'
            + result.stdout + result.stderr,
        )
        self.assertEqual(CANONICAL_ENV, copied.read_text(encoding='utf-8'))


if __name__ == '__main__':
    unittest.main()
