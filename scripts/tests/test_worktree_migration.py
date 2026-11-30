"""Tests for the worktree migration: the order, the refusal, and the primary.

Three defects were found by review of the migration that moves the hooks from
a shared `core.hooksPath` to worktree-scoped Git config hooks. All three are
about the same thing — the migration touches EVERY worktree of a repository
that has twenty of them, and a worktree that is not prepared breaks silently:

  - the migration SWITCHED `extensions.worktreeConfig` on even when a write
    into a worktree's config failed. The switch is repo-wide, and the moment
    it is on every worktree reads `core.bare` from its OWN config.worktree —
    a worktree whose file does not say `core.bare = false` becomes a bare
    repository, and `git status`, `git add` and `git commit` refuse there.
    The migration therefore has to be FAIL-CLOSED: a worktree that cannot be
    prepared keeps the switch off, and the worktree that failed is named.

  - the migration prepared the linked worktrees but NOT the PRIMARY one — the
    work tree the repository was cloned into. The primary's own per-worktree
    config file is the common dir's `config.worktree`, which the
    `common dir/worktrees/*/` loop does not cover. A migration run from a
    linked worktree therefore left the primary reading the shared `core.bare`,
    and the primary broke the moment the switch went on.

  - the migration removed the obsolete shared `core.hooksPath` only when it
    recognised it. The old installation wrote an ABSOLUTE path — the
    canonical checkout's `.githooks`, resolved — and a migration that only
    knows its own checkout does not recognise that value, so it survived the
    migration, and the gate rejects EVERY absolute shared hooksPath.

The properties held here are therefore behavioural, and each of them runs on a
throwaway repository in a temporary directory — the real checkout of this
machine is never judged, never repaired and never written to:

  - a worktree whose config file refuses the write keeps the switch off, and
    the migration names the file it could not write (doctor, setup-worktree
    and the `just setup-hooks` recipe);
  - a migration run from a LINKED worktree prepares the PRIMARY worktree's own
    config file as well;
  - an absolute shared `core.hooksPath` is removed by the migration, whichever
    checkout it names.

The environment is the sandbox the repository already uses
(`scripts/tests/git_sandbox.py`): the variables git exports to a hook are
removed, the upward walk stops at the fixture's own directory, and HOME and the
global git config point inside the temporary directory — so a test that writes
a config value writes it into the fixture and nowhere else.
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
DOCTOR = REPO_ROOT / 'scripts' / 'doctor.sh'
SETUP_WORKTREE = REPO_ROOT / 'scripts' / 'setup-worktree.sh'
HELPER = REPO_ROOT / 'config' / 'git-layout.sh'
JUSTFILE = REPO_ROOT / 'justfile'
sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))

from git_sandbox import git as _git, sandbox_env  # noqa: E402

#: The stub the doctor asks for the Gradle home. The doctor only checks that
#: the file is there and executable.
STUB_GRADLE_HOME = """#!/usr/bin/env bash
echo "$(mktemp -d)"
"""

#: The body of the `setup-hooks` recipe, read out of the justfile.
#:
#: The recipe is not run through `just`: `just` is not part of the toolchain
#: this repository installs, so a test that needed it would be a test that
#: silently stops running. The recipe's body is what `just` would execute, and
#: it is executed here — through bash, in a throwaway repository.
RECIPE_SETUP_HOOKS = 'setup-hooks'

#: `just`'s own answer to "where is the justfile", stubbed for the same
#: reason: `just` itself is not here to answer it.
#:
#: `just` runs a recipe in the justfile's own directory and hands the recipe
#: that directory through `justfile_directory()`. The stub says the same
#: thing — the directory the recipe runs in IS the justfile's directory — so
#: the body runs exactly as `just` would run it. What the stub does NOT do
#: is hide a recipe that asks git where the checkout is: in a checkout that
#: git considers bare, `git rev-parse --show-toplevel` fails, and the recipe
#: dies before it repairs anything.
JUSTFILE_DIRECTORY_STUB = 'justfile_directory() { pwd; }\n'


def recipe_body(justfile: pathlib.Path, name: str) -> str:
    """The body of the recipe `name`, dedented and without its shebang.

    A recipe's body is the block of indented lines that follows its header.
    The recipe is written to run under `bash`, and its first line is a
    shebang — `just` reads it as one, and bash reads it as a comment, so it
    is dropped here rather than being left to mean two things.
    """
    lines = justfile.read_text(encoding='utf-8').splitlines()
    header = f'{name}:'
    try:
        start = next(i for i, line in enumerate(lines) if line.rstrip() == header)
    except StopIteration:
        raise AssertionError(f'the justfile has no recipe named {name}') from None

    body: list[str] = []
    for line in lines[start + 1:]:
        if not line.strip():
            body.append('')
            continue
        if not line.startswith((' ', '\t')):
            break
        body.append(line)

    while body and not body[0].strip():
        body.pop(0)
    while body and not body[-1].strip():
        body.pop()

    indent = min(
        (len(line) - len(line.lstrip()) for line in body if line.strip()),
        default=0,
    )
    dedented = [line[indent:] if line.strip() else '' for line in body]
    if dedented and dedented[0].startswith('#!'):
        dedented = dedented[1:]
    return '\n'.join(dedented)


class MigrationFixture(unittest.TestCase):
    """A repository with a primary worktree, a linked one, and the tools."""

    def setUp(self) -> None:
        self.tmp = pathlib.Path(tempfile.mkdtemp(prefix='worktree-migration-'))
        self.addCleanup(shutil.rmtree, self.tmp, True)

        self.home = self.tmp / 'home'
        self.home.mkdir()

        self.repo = self.tmp / 'repo'
        self.repo.mkdir()
        _git('init', '-q', '-b', 'main', cwd=self.repo, env=self._env())
        _git('config', 'user.email', 'migration@example.com', cwd=self.repo, env=self._env())
        _git('config', 'user.name', 'migration', cwd=self.repo, env=self._env())

        # The hooks and the tools the scripts look for in a checkout.
        self._install_checkout_files(self.repo)

        # A commit: an ordinary checkout has an INDEX, and the index is what
        # tells it apart from the bare repository's own main entry (a work
        # tree is what has an index).
        (self.repo / 'README.md').write_text('# fixture\n', encoding='utf-8')
        _git('add', 'README.md', cwd=self.repo, env=self._env())
        _git('commit', '-q', '-m', 'init', cwd=self.repo, env=self._env())

        # A LINKED worktree — the checkout a migration is often run from.
        self.linked = self.tmp / 'linked'
        _git('worktree', 'add', '-q', '-b', 'linked', str(self.linked), cwd=self.repo, env=self._env())
        self._install_checkout_files(self.linked)

        self._write_sgate(self.repo, 'repo')
        self._write_sgate(self.linked, 'linked')

    # ── the fixture ─────────────────────────────────────────────────────────

    def _install_checkout_files(self, checkout: pathlib.Path) -> None:
        """The files a checkout carries for the scripts under test."""
        scripts = checkout / 'scripts'
        scripts.mkdir(exist_ok=True)
        stub = scripts / 'setup-gradle-home.sh'
        stub.write_text(STUB_GRADLE_HOME, encoding='utf-8')
        stub.chmod(0o755)

        doctor = scripts / 'doctor.sh'
        doctor.write_text(DOCTOR.read_text(encoding='utf-8'), encoding='utf-8')
        doctor.chmod(0o755)

        setup = scripts / 'setup-worktree.sh'
        setup.write_text(SETUP_WORKTREE.read_text(encoding='utf-8'), encoding='utf-8')
        setup.chmod(0o755)

        config = checkout / 'config'
        config.mkdir(exist_ok=True)
        (config / 'git-layout.sh').write_text(
            HELPER.read_text(encoding='utf-8'), encoding='utf-8',
        )

        hooks = checkout / '.githooks'
        hooks.mkdir(exist_ok=True)
        for name in ('pre-commit', 'post-checkout', 'post-merge', 'pre-push'):
            hook = hooks / name
            hook.write_text('#!/usr/bin/env bash\nexit 0\n', encoding='utf-8')
            hook.chmod(0o755)

        gradle_home = checkout / 'gw'
        gradle_home.write_text('#!/usr/bin/env bash\nexit 0\n', encoding='utf-8')
        gradle_home.chmod(0o755)

    def _write_sgate(self, checkout: pathlib.Path, name: str) -> None:
        """A `sgate` that answers `whereami` with the checkout it serves."""
        venv_bin = self.home / '.venvs' / f'singularity-todo-{name}' / 'bin'
        venv_bin.mkdir(parents=True, exist_ok=True)
        sgate = venv_bin / 'sgate'
        sgate.write_text(
            '#!/usr/bin/env bash\n'
            f'printf "%s\\n" "{checkout}"\n',
            encoding='utf-8',
        )
        sgate.chmod(0o755)

    def _env(self) -> dict[str, str]:
        env = sandbox_env(self.tmp)
        env['HOME'] = str(self.home)
        env['XDG_CONFIG_HOME'] = str(self.home / '.config')
        env['GIT_CONFIG_GLOBAL'] = str(self.home / '.gitconfig')
        env['GIT_CONFIG_NOSYSTEM'] = '1'
        # The doctor keeps quiet about missing hooks when CI is set: a CI clone
        # has no worktree hooks installed, so the finding would be about the
        # runner, not about the checkout. These tests assert what the doctor
        # does when it DOES look — and repairs — so the variable that turns
        # the looking off is removed from their environment.
        env.pop('CI', None)
        return env

    # ── the tools under test ────────────────────────────────────────────────

    def _run_doctor(self, *args: str, cwd: pathlib.Path | None = None) -> subprocess.CompletedProcess:
        return subprocess.run(
            ['bash', str(cwd / 'scripts' / 'doctor.sh') if cwd else str(self.repo / 'scripts' / 'doctor.sh'), *args],
            cwd=cwd or self.repo,
            capture_output=True,
            text=True,
            env=self._env(),
        )

    def _run_setup_worktree(self, cwd: pathlib.Path | None = None) -> subprocess.CompletedProcess:
        checkout = cwd or self.repo
        return subprocess.run(
            ['bash', str(checkout / 'scripts' / 'setup-worktree.sh')],
            cwd=checkout,
            capture_output=True,
            text=True,
            env=self._env(),
        )

    def _run_recipe(self, cwd: pathlib.Path | None = None) -> subprocess.CompletedProcess:
        """The `just setup-hooks` recipe's body, run under bash."""
        checkout = cwd or self.repo
        return subprocess.run(
            ['bash', '-c', JUSTFILE_DIRECTORY_STUB + recipe_body(JUSTFILE, RECIPE_SETUP_HOOKS)],
            cwd=checkout,
            capture_output=True,
            text=True,
            env=self._env(),
        )

    # ── the answers ─────────────────────────────────────────────────────────

    def _shared_config(self) -> pathlib.Path:
        """The config every worktree of this repository reads."""
        return self.repo / '.git' / 'config'

    def _primary_config(self) -> pathlib.Path:
        """The primary worktree's own config file."""
        return self.repo / '.git' / 'config.worktree'

    def _linked_config(self) -> pathlib.Path:
        """The linked worktree's own config file."""
        return self.repo / '.git' / 'worktrees' / 'linked' / 'config.worktree'

    def _config_get(self, config_file: pathlib.Path, key: str) -> str:
        result = subprocess.run(
            ['git', 'config', '--file', str(config_file), '--get', key],
            env=self._env(),
            capture_output=True, text=True,
        )
        return result.stdout.strip()

    def _shared(self, key: str) -> str:
        return self._config_get(self._shared_config(), key)

    def _break_linked_config(self) -> pathlib.Path:
        """Make the linked worktree's config file unwritable.

        The lock file git writes next to the config is what fails — the same
        way it fails when the directory belongs to somebody else, or when the
        filesystem says no. The permission is restored by the cleanup, so the
        fixture can be removed afterwards.
        """
        directory = self.repo / '.git' / 'worktrees' / 'linked'
        directory.chmod(stat.S_IRUSR | stat.S_IXUSR)
        self.addCleanup(directory.chmod, 0o755)
        return self._linked_config()


class FailClosedMigrationTest(MigrationFixture):
    """A worktree that cannot be prepared keeps the switch off.

    `extensions.worktreeConfig` is a repo-wide switch, and the moment it is
    on, every worktree reads `core.bare` from its OWN config.worktree. A
    worktree whose file does not say `core.bare = false` falls back to the
    shared value — and where the shared value says `true`, that worktree
    becomes a bare repository: `git status`, `git add` and `git commit` refuse
    there, and the checkout that switched the extension on still looks fine.

    So a migration that cannot prepare a worktree must NOT switch the
    extension on, and it must say WHICH worktree it could not prepare — a
    refusal that does not name the file leaves the reader to guess.
    """

    def test_the_doctor_keeps_the_switch_off_when_a_worktree_cannot_be_prepared(self):
        broken = self._break_linked_config()

        result = self._run_doctor('--fix')

        self.assertNotEqual(
            'true',
            self._shared('extensions.worktreeConfig'),
            'the switch went on with an unprepared worktree: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertIn(
            str(broken),
            result.stdout + result.stderr,
            'the migration did not name the worktree it could not prepare: '
            f'{result.stdout}{result.stderr}',
        )

    def test_the_doctor_does_not_count_an_unprepared_worktree_as_prepared(self):
        self._break_linked_config()

        result = self._run_doctor('--fix')

        self.assertNotIn(
            'prepared: core.bare=false',
            result.stdout,
            'the migration reported a preparation that did not happen: '
            f'{result.stdout}{result.stderr}',
        )

    def test_the_setup_worktree_script_refuses_to_switch_the_extension_on(self):
        broken = self._break_linked_config()

        result = self._run_setup_worktree()

        self.assertNotEqual(
            0,
            result.returncode,
            'the migration succeeded with an unprepared worktree: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertNotEqual(
            'true',
            self._shared('extensions.worktreeConfig'),
            'the switch went on with an unprepared worktree: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertIn(
            str(broken),
            result.stdout + result.stderr,
            'the refusal did not name the worktree it could not prepare: '
            f'{result.stdout}{result.stderr}',
        )

    def test_the_setup_hooks_recipe_refuses_to_switch_the_extension_on(self):
        broken = self._break_linked_config()

        result = self._run_recipe()

        self.assertNotEqual(
            0,
            result.returncode,
            'the migration succeeded with an unprepared worktree: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertNotEqual(
            'true',
            self._shared('extensions.worktreeConfig'),
            'the switch went on with an unprepared worktree: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertIn(
            str(broken),
            result.stdout + result.stderr,
            'the refusal did not name the worktree it could not prepare: '
            f'{result.stdout}{result.stderr}',
        )


class PrimaryWorktreePreparationTest(MigrationFixture):
    """The PRIMARY worktree is prepared too — it is a worktree like any other.

    The primary is the work tree the repository was cloned into, and its own
    per-worktree config file is the common dir's `config.worktree`. The
    `common dir/worktrees/*/` loop does not cover it, so a migration that
    prepares only the linked worktrees leaves the primary reading the shared
    `core.bare` — and the primary breaks the moment the switch goes on.
    """

    def test_the_doctor_prepares_the_primary_worktree_of_a_linked_checkout(self):
        result = self._run_doctor('--fix', cwd=self.linked)

        self.assertEqual(
            'false',
            self._config_get(self._primary_config(), 'core.bare'),
            'the primary worktree was not prepared: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertEqual(
            'true',
            self._shared('extensions.worktreeConfig'),
            'the switch did not go on: ' + result.stdout + result.stderr,
        )

    def test_the_setup_worktree_script_prepares_the_primary_worktree(self):
        result = self._run_setup_worktree(cwd=self.linked)

        self.assertEqual(
            'false',
            self._config_get(self._primary_config(), 'core.bare'),
            'the primary worktree was not prepared: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertEqual(
            'true',
            self._shared('extensions.worktreeConfig'),
            'the switch did not go on: ' + result.stdout + result.stderr,
        )

    def test_the_setup_hooks_recipe_prepares_the_primary_worktree(self):
        result = self._run_recipe(cwd=self.linked)

        self.assertEqual(
            'false',
            self._config_get(self._primary_config(), 'core.bare'),
            'the primary worktree was not prepared: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertEqual(
            'true',
            self._shared('extensions.worktreeConfig'),
            'the switch did not go on: ' + result.stdout + result.stderr,
        )

    def test_the_primary_worktree_keeps_working_after_the_migration(self):
        """A prepared primary is a working primary — that is the point."""
        self._run_setup_worktree(cwd=self.linked)

        status = subprocess.run(
            ['git', 'status', '--porcelain'],
            cwd=self.repo,
            capture_output=True, text=True, env=self._env(),
        )

        self.assertEqual(
            0,
            status.returncode,
            'the primary worktree is broken after the migration: '
            f'{status.stdout}{status.stderr}',
        )


class ObsoleteSharedHooksPathTest(MigrationFixture):
    """An absolute shared `core.hooksPath` does not survive the migration.

    The old installation wrote an ABSOLUTE path into the shared config: the
    canonical checkout's `.githooks` (or its `.git/hooks`), resolved to a real
    path. A migration that only knows its own checkout does not recognise
    that value, so it survives — and the gate rejects EVERY absolute shared
    hooksPath, so the migration that was supposed to fix the checkout does
    not.
    """

    def _set_shared_hooks_path(self, value: str) -> None:
        _git('config', 'core.hooksPath', value, cwd=self.repo, env=self._env())

    def test_the_doctor_removes_an_absolute_shared_hooks_path(self):
        canonical = self.repo / '.githooks'
        self._set_shared_hooks_path(str(canonical.resolve()))

        result = self._run_doctor('--fix')

        self.assertEqual(
            '',
            self._shared('core.hooksPath'),
            'the absolute shared hooksPath survived the migration: '
            f'{result.stdout}{result.stderr}',
        )

    def test_the_doctor_removes_the_obsolete_git_hooks_path_of_the_canonical_checkout(self):
        canonical = (self.repo / '.git' / 'hooks').resolve()
        self._set_shared_hooks_path(str(canonical))

        result = self._run_doctor('--fix')

        self.assertEqual(
            '',
            self._shared('core.hooksPath'),
            'the obsolete shared hooksPath survived the migration: '
            f'{result.stdout}{result.stderr}',
        )

    def test_the_setup_worktree_script_removes_an_absolute_shared_hooks_path(self):
        self._set_shared_hooks_path(str((self.repo / '.githooks').resolve()))

        result = self._run_setup_worktree()

        self.assertEqual(
            '',
            self._shared('core.hooksPath'),
            'the absolute shared hooksPath survived the migration: '
            f'{result.stdout}{result.stderr}',
        )

    def test_the_setup_hooks_recipe_removes_an_absolute_shared_hooks_path(self):
        self._set_shared_hooks_path(str((self.repo / '.githooks').resolve()))

        result = self._run_recipe()

        self.assertEqual(
            '',
            self._shared('core.hooksPath'),
            'the absolute shared hooksPath survived the migration: '
            f'{result.stdout}{result.stderr}',
        )

    def test_the_relative_obsolete_hooks_path_is_removed_too(self):
        self._set_shared_hooks_path('.githooks')

        result = self._run_doctor('--fix')

        self.assertEqual(
            '',
            self._shared('core.hooksPath'),
            'the obsolete shared hooksPath survived the migration: '
            f'{result.stdout}{result.stderr}',
        )


class BareMainEntryTest(MigrationFixture):
    """The bare repository's own main entry is not a worktree, and stays bare.

    The primary worktree's config file and the bare repository's own main
    entry config file are THE SAME FILE — the common dir's `config.worktree`.
    A `core.bare = false` written there un-bares the repository for every
    worktree at once, and nothing else in the tree would notice.

    The two are told apart by the INDEX of the main entry: a work tree has
    one, the bare repository's own main entry has none. So a migration run
    from a LINKED worktree of a bare repository prepares the linked worktree
    and leaves the repository's own main entry alone.
    """

    def setUp(self) -> None:
        super().setUp()
        self.bare = self.tmp / 'bare.git'
        self.bare.mkdir()
        _git('init', '-q', '--bare', cwd=self.bare, env=self._env())
        self.bare_linked = self.tmp / 'b-linked'
        _git(
            'worktree', 'add', '-q', '-b', 'b1', str(self.bare_linked),
            cwd=self.bare, env=self._env(),
        )
        self._install_checkout_files(self.bare_linked)

    def test_the_bare_repository_is_not_un_bared_by_the_migration(self):
        result = subprocess.run(
            ['bash', str(self.bare_linked / 'scripts' / 'setup-worktree.sh')],
            cwd=self.bare_linked,
            capture_output=True, text=True, env=self._env(),
        )

        self.assertEqual(
            'true',
            self._config_get(self.bare / 'config', 'core.bare'),
            'the bare repository was un-bared: ' + result.stdout + result.stderr,
        )
        self.assertNotEqual(
            'false',
            self._config_get(self.bare / 'config.worktree', 'core.bare'),
            'the bare repository\'s main entry was given a core.bare = false: '
            + result.stdout + result.stderr,
        )


if __name__ == '__main__':
    unittest.main()
