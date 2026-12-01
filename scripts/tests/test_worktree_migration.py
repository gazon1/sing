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

#: A `git` that refuses to write the switch, and records what it saw.
#:
#: The switch is the LAST write of the migration, so the state of the hooks
#: paths AT THAT MOMENT is the order the three implementations agree on —
#: and the shim is what makes that moment observable. It records the hooks
#: path of the shared config and of the worktree's own config as they are
#: when the write is attempted, and then refuses it the way a config file
#: that cannot be locked refuses it.
#:
#: Everything else is delegated to the real git: the migration reads and
#: writes many other things, and a shim that answered for all of them would
#: test the shim rather than the migration.
GIT_SHIM = """#!/usr/bin/env bash
if [[ "${1:-}" == "config" && "${2:-}" == "extensions.worktreeConfig" && "${3:-}" == "true" ]]; then
    {
        printf 'shared=%s\\n' "$(git config --file "$MIGRATION_PROBE_SHARED_CONFIG" --get core.hooksPath 2>/dev/null || true)"
        printf 'worktree=%s\\n' "$(git config --file "$MIGRATION_PROBE_WORKTREE_CONFIG" --get core.hooksPath 2>/dev/null || true)"
    } > "$MIGRATION_PROBE_RECORD"
    echo "fatal: could not lock config file" >&2
    exit 128
fi
exec "$MIGRATION_PROBE_REAL_GIT" "$@"
"""

#: A `git` that records the hooks paths AT THE MOMENT the hook entries are
#: written.
#:
#: The entries are written into the worktree's own config, and they are LIVE
#: whenever `extensions.worktreeConfig` is already on. An entry that is live
#: next to the old hooks path runs the hook twice — so the paths have to be
#: gone before the entries are written. The shim makes that moment observable:
#: it writes down what the two config files say about `core.hooksPath` when
#: the first entry is written.
GIT_SHIM_HOOK_ENTRY = """#!/usr/bin/env bash
if [[ "${1:-}" == "config" && "${4:-}" == "hook.hk-pre-commit.command" ]]; then
    {
        printf 'shared=%s\\n' "$(git config --file "$MIGRATION_PROBE_SHARED_CONFIG" --get core.hooksPath 2>/dev/null || true)"
        printf 'worktree=%s\\n' "$(git config --file "$MIGRATION_PROBE_WORKTREE_CONFIG" --get core.hooksPath 2>/dev/null || true)"
    } > "$MIGRATION_PROBE_RECORD"
fi
exec "$MIGRATION_PROBE_REAL_GIT" "$@"
"""

#: A `git` that refuses the switch AND refuses to put a hooks path back.
#:
#: The rollback of a failed migration writes the removed `core.hooksPath` back
#: into the config it came from. The shim refuses exactly that write — the
#: removal (`--unset-all core.hooksPath`) still works, so the migration gets
#: as far as the point where it has to give the path back, and the refusal is
#: what the "runs no hooks" warning is about.
GIT_SHIM_ROLLBACK = """#!/usr/bin/env bash
if [[ "${1:-}" == "config" && "${2:-}" == "extensions.worktreeConfig" && "${3:-}" == "true" ]]; then
    echo "fatal: could not lock config file" >&2
    exit 128
fi
if [[ "${1:-}" == "config" && "${4:-}" == "core.hooksPath" ]]; then
    echo "fatal: could not lock config file" >&2
    exit 128
fi
exec "$MIGRATION_PROBE_REAL_GIT" "$@"
"""

#: A `git` that refuses to write ONE managed hook entry.
#:
#: The hook entries are written last of the migration, so a refusal here
#: happens after the old hooks paths were taken away — the rollback has to put
#: them back. The shim refuses the plain write of `hook.hk-post-merge.event`
#: and nothing else: the removal of the hooks paths still works, and the
#: restore of the entries still works.
#:
#: Two things the shim has to tell apart, and both are told by the ARGUMENTS
#: rather than by a fixed position:
#:
#:   - READ from WRITE. A read (`--get`, `--get-all`) has to answer, or the
#:     migration refuses to even take its snapshot and the test would pass for
#:     the wrong reason — the paths would never be taken away at all.
#:   - the plain WRITE from the RESTORE (`--replace-all`, `--add`,
#:     `--unset-all`), which has to work for the rollback to be able to put
#:     the entries back.
GIT_SHIM_HOOK_WRITE = """#!/usr/bin/env bash
if [[ "${1:-}" == "config" ]]; then
    op=write
    for arg in "$@"; do
        case "$arg" in
            --get|--get-all|--get-regexp|--get-urlmatch|--list|--name-only|--show-origin|--show-scope|--type=*|--bool|--int|--bool-or-int|--path) op=read ;;
            --replace-all|--add|--unset-all) op=restore ;;
        esac
    done
    if [[ "$op" == "write" ]]; then
        for arg in "$@"; do
            if [[ "$arg" == "hook.hk-post-merge.event" ]]; then
                echo "fatal: could not lock config file" >&2
                exit 128
            fi
        done
    fi
fi
exec "$MIGRATION_PROBE_REAL_GIT" "$@"
"""

#: A `git` that refuses to write AND to restore ONE managed hook entry.
#:
#: This is the case the rollback has to be careful about: the entries cannot
#: be put back, so the old hooks paths must STAY away — a checkout that has
#: both the old hooks path and the entries the migration wrote runs its hook
#: twice. The shim refuses every WRITE of `hook.hk-post-merge.event` — the
#: plain write, the `--replace-all` of the restore and the `--unset-all` that
#: takes a key that was not there away again — and leaves the hooks paths
#: alone, so the two can be told apart. Reads still answer: a shim that
#: refused them would stop the migration before it took anything away, and the
#: test would prove nothing about the rollback.
GIT_SHIM_ENTRY_RESTORE = """#!/usr/bin/env bash
if [[ "${1:-}" == "config" ]]; then
    op=write
    for arg in "$@"; do
        case "$arg" in
            --get|--get-all|--get-regexp|--get-urlmatch|--list|--name-only|--show-origin|--show-scope|--type=*|--bool|--int|--bool-or-int|--path) op=read ;;
        esac
    done
    if [[ "$op" != "read" ]]; then
        for arg in "$@"; do
            if [[ "$arg" == "hook.hk-post-merge.event" ]]; then
                echo "fatal: could not lock config file" >&2
                exit 128
            fi
        done
    fi
fi
exec "$MIGRATION_PROBE_REAL_GIT" "$@"
"""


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

    #: Whether the primary worktree gets a commit.
    #:
    #: A commit is what gives an ordinary checkout its INDEX — and `git init`
    #: creates no index at all, so a repository that was initialized and never
    #: committed to has none. Both states are ordinary checkouts, and the
    #: migration has to tell them from the bare repository's own main entry —
    #: by the shape of the tree, not by the index.
    with_commit = True

    #: The name of the primary worktree's directory.
    #:
    #: A fixture that puts a SPACE in it gives the migration paths that a
    #: shell splits into words — the shape a path breaks on.
    repo_name = 'repo'

    #: The directory prepended to PATH — the seam the `git` shim uses.
    _probe_path: str | None = None

    #: What the shim needs to know: the real git, the two config files it
    #: reads, and the file it records what it saw in.
    _probe_env: dict[str, str] = {}

    def setUp(self) -> None:
        self.tmp = pathlib.Path(tempfile.mkdtemp(prefix='worktree-migration-'))
        self.addCleanup(shutil.rmtree, self.tmp, True)

        self.home = self.tmp / 'home'
        self.home.mkdir()

        self.repo = self.tmp / self.repo_name
        self.repo.mkdir()
        _git('init', '-q', '-b', 'main', cwd=self.repo, env=self._env())
        _git('config', 'user.email', 'migration@example.com', cwd=self.repo, env=self._env())
        _git('config', 'user.name', 'migration', cwd=self.repo, env=self._env())

        # The hooks and the tools the scripts look for in a checkout.
        self._install_checkout_files(self.repo)

        if self.with_commit:
            (self.repo / 'README.md').write_text('# fixture\n', encoding='utf-8')
            _git('add', 'README.md', cwd=self.repo, env=self._env())
            _git('commit', '-q', '-m', 'init', cwd=self.repo, env=self._env())

        # A LINKED worktree — the checkout a migration is often run from.
        self.linked = self.tmp / 'linked'
        if self.with_commit:
            _git('worktree', 'add', '-q', '-b', 'linked', str(self.linked), cwd=self.repo, env=self._env())
        else:
            # A repository with no commits has no branch to check out, so the
            # linked worktree is an ORPHAN — the way git itself makes a
            # worktree of a repository that has no commit yet.
            _git(
                'worktree', 'add', '-q', '--orphan', '-b', 'linked', str(self.linked),
                cwd=self.repo, env=self._env(),
            )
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
        if self._probe_path is not None:
            env['PATH'] = f'{self._probe_path}{os.pathsep}{env.get("PATH", "")}'
        env.update(self._probe_env)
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

    def _config_get_all(self, config_file: pathlib.Path, key: str) -> list[str]:
        """The values of a key, in order — all of them.

        A hook key can hold SEVERAL values (`hook.<name>.event` is a
        multi-valued key), and `git config --get` returns only the LAST one.
        A rollback that keeps only that one drops the other registrations, so
        the tests have to look at the whole list.
        """
        result = subprocess.run(
            ['git', 'config', '--file', str(config_file), '--get-all', key],
            env=self._env(),
            capture_output=True, text=True,
        )
        return result.stdout.splitlines()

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

    def _lock_the_shared_config(self) -> pathlib.Path:
        """Make the shared config unwritable, and leave it readable.

        The config is a symlink to a file in a directory that cannot be
        written. Git resolves the symlink before it locks the file, so the
        write fails — while every read still works, which is what leaves the
        migration free to get as far as the switch.
        """
        shared = self.repo / '.git' / 'config'
        locked_dir = self.tmp / 'locked'
        locked_dir.mkdir()
        locked_config = locked_dir / 'config'
        locked_config.write_text(shared.read_text(encoding='utf-8'), encoding='utf-8')
        locked_dir.chmod(0o555)
        self.addCleanup(locked_dir.chmod, 0o755)
        shared.unlink()
        shared.symlink_to(locked_config)
        return shared

    def _install_the_git_shim(self, shim: str) -> pathlib.Path:
        """Put a `git` in front of the real one, and return the record file.

        The shim answers for the ONE write it cares about and delegates
        everything else to the real git: the migration reads and writes many
        other things, and a shim that answered for all of them would test the
        shim rather than the migration.

        The record file is where the shim writes down what it saw — the state
        of the hooks paths at the moment the write was attempted.
        """
        real_git = shutil.which('git')
        if real_git is None:
            self.skipTest('git is not on PATH')
        probe_dir = self.tmp / 'probe-bin'
        probe_dir.mkdir(exist_ok=True)
        shim_path = probe_dir / 'git'
        shim_path.write_text(shim, encoding='utf-8')
        shim_path.chmod(0o755)
        record = self.tmp / 'probe.record'
        self._probe_path = str(probe_dir)
        self._probe_env = {
            'MIGRATION_PROBE_REAL_GIT': real_git,
            'MIGRATION_PROBE_SHARED_CONFIG': str(self._shared_config()),
            'MIGRATION_PROBE_WORKTREE_CONFIG': str(self._primary_config()),
            'MIGRATION_PROBE_RECORD': str(record),
        }
        return record

    def _refuse_the_switch_write(self) -> pathlib.Path:
        """A `git` that refuses to write the switch — and records what it saw.

        The switch is the LAST write of the migration, so the state of the
        hooks paths AT THAT MOMENT is the order the three implementations
        agree on. The shim records it, and refuses the write the way a config
        file that cannot be locked refuses it.
        """
        return self._install_the_git_shim(GIT_SHIM)

    def _install_the_old_hooks_paths(self) -> None:
        """The old installation: a hooks path in the shared config and in the worktree's own.

        The shared value is the ABSOLUTE one the old installation wrote — the
        canonical checkout's `.githooks`, resolved — and the worktree's own
        value is the relative one. Both are obsolete, and the migration
        removes both.
        """
        _git(
            'config', '--file', str(self._shared_config()),
            'core.hooksPath', str(self.repo / '.githooks'),
            cwd=self.repo, env=self._env(),
        )
        _git(
            'config', '--file', str(self._primary_config()),
            'core.hooksPath', '.githooks',
            cwd=self.repo, env=self._env(),
        )

    def _install_the_directory_hook(self) -> pathlib.Path:
        """The hook in the hooks DIRECTORY — it counts how often it ran.

        The counter is a log of lines, not a number: a line says WHICH hook
        ran, so a test can tell the hook in the directory from the hook in the
        config.
        """
        log = self.repo / 'hook-runs'
        hook = self.repo / '.githooks' / 'pre-commit'
        hook.write_text(
            '#!/usr/bin/env bash\nprintf "hook\\n" >> hook-runs\nexit 0\n',
            encoding='utf-8',
        )
        hook.chmod(0o755)
        return log

    def _install_a_config_hook(self) -> pathlib.Path:
        """A hook in the CONFIG — one the migration does not manage.

        The migration writes the `hk-*` entries; this one is named differently,
        so it survives the migration untouched. It is the probe for "the
        config hooks are not live": while the extension is off, git does not
        read it, and the log stays empty.
        """
        log = self.repo / 'hook-runs'
        script = self.repo / '.githooks' / 'config-pre-commit'
        script.write_text(
            '#!/usr/bin/env bash\nprintf "config\\n" >> hook-runs\nexit 0\n',
            encoding='utf-8',
        )
        script.chmod(0o755)
        _git(
            'config', '--file', str(self._primary_config()),
            'hook.custom-pre-commit.command', 'bash .githooks/config-pre-commit',
            cwd=self.repo, env=self._env(),
        )
        _git(
            'config', '--file', str(self._primary_config()),
            'hook.custom-pre-commit.event', 'pre-commit',
            cwd=self.repo, env=self._env(),
        )
        return log

    def _make_a_commit(self) -> None:
        """A commit — the operation that RUNS the hooks."""
        (self.repo / 'a-new-file.txt').write_text('content\n', encoding='utf-8')
        _git('add', 'a-new-file.txt', cwd=self.repo, env=self._env())
        _git('commit', '-q', '-m', 'a commit', cwd=self.repo, env=self._env())

    def _hook_runs(self, log: pathlib.Path) -> list[str]:
        """The lines the hooks wrote, in order."""
        if not log.exists():
            return []
        return log.read_text(encoding='utf-8').splitlines()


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


class FailedPathWithSpacesTest(MigrationFixture):
    """A path that contains a space is a path, not a list of words.

    The doctor collects the config files it could not write and NAMES them,
    so the operator can go and fix them by hand. A collection that is joined
    into a single string is split on whitespace when it is printed — and a
    config file whose path contains a space is then printed in pieces, none
    of which is a path the operator can open.
    """

    repo_name = 'repo with space'

    def test_the_doctor_names_the_whole_path_of_a_config_it_could_not_write(self):
        broken = self._break_linked_config()

        result = self._run_doctor('--fix')

        self.assertIn(
            str(broken),
            result.stdout + result.stderr,
            'the doctor printed the path in pieces, so none of the pieces is '
            'a path the operator can open: '
            f'{result.stdout}{result.stderr}',
        )

    def test_the_switch_stays_off_when_the_path_cannot_be_written(self):
        """The refusal is the same one — a path with a space changes nothing."""
        self._break_linked_config()

        result = self._run_doctor('--fix')

        self.assertNotEqual(
            'true',
            self._shared('extensions.worktreeConfig'),
            'the switch went on with an unprepared worktree: '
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

    The two are told apart by the SHAPE of the tree — a bare repository that
    stands on its own has no directory whose `.git` entry names the common
    dir — and by what the shared config records: a repository that claims to
    be bare AND records reflogs AND shows a work tree in the shape of the tree
    was created WITH a work tree, and its bare flag is the corruption this
    migration repairs. A repository that claims to be bare and records NO
    reflogs says nothing about how it was created, so nothing is prepared for
    it and it is left alone.

    And a repository that claims to be bare, records reflogs, and shows NO
    work tree is a third case: its main entry cannot be identified from here
    — a bare repository that stands on its own and a checkout created with a
    separate git dir look the same from a linked worktree of it, and git
    records that checkout's path nowhere. So the migration REFUSES there:
    nothing is written, and the bare flag is untouched.

    The VALUE of `core.logallrefupdates` is what is read, not the presence of
    the key: a bare repository whose operator switched reflogs off says
    nothing about how it was created, and must not be read as a checkout.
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

    def _migrate_from_the_linked_worktree(self) -> subprocess.CompletedProcess:
        return subprocess.run(
            ['bash', str(self.bare_linked / 'scripts' / 'setup-worktree.sh')],
            cwd=self.bare_linked,
            capture_output=True, text=True, env=self._env(),
        )

    def _bare_main_entry(self, name: str) -> pathlib.Path:
        """A bare repository that IS the `.git` of a directory — the main entry.

        The holder is where the tools live, and the repository behind its
        `.git` is the bare repository whose own main entry this is. A
        migration run from here stands in the directory that holds the
        bare repository, so the write that would un-bare it lands in the
        bare repository's own per-worktree config.
        """
        holder = self.tmp / name
        holder.mkdir()
        _git('init', '-q', '--bare', str(holder / '.git'), cwd=holder, env=self._env())
        self._install_checkout_files(holder)
        return holder

    def test_the_bare_repository_is_not_un_bared_by_the_migration(self):
        result = self._migrate_from_the_linked_worktree()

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

    def test_a_bare_repository_with_reflogs_switched_off_is_not_un_bared(self):
        """The key alone is not the evidence — its VALUE is.

        An operator who switched reflogs off in a bare repository has said
        nothing about how the repository was created, and the migration must
        not read that as a checkout with a broken flag: the write would land
        in the bare repository's own main entry.
        """
        _git(
            'config', 'core.logallrefupdates', 'false',
            cwd=self.bare, env=self._env(),
        )

        result = self._migrate_from_the_linked_worktree()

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

    def test_a_bare_repository_with_reflogs_switched_on_is_not_un_bared(self):
        """The reflog record alone does not make a checkout out of a bare repository.

        Reflogs are a setting an operator can change: switching them on in a
        bare repository makes it record them just like a checkout does. The
        repository still has no work tree — no directory's `.git` entry names
        its common dir — so the migration must not read it as a checkout with
        a broken flag.

        The write that would follow is the destructive one: `core.bare =
        false` in the common dir's own `config.worktree`, which is the bare
        repository's main entry. The repository would be un-bared for every
        worktree of it at once, and nothing in the tree would notice.

        So the migration REFUSES here: from a linked worktree, "no primary
        work tree is visible" is not the same as "this is the bare
        repository's own main entry" — a checkout created with a separate git
        dir looks the same from here, and git records that checkout's path
        nowhere. The main entry's status is UNKNOWN, and an unknown status is
        a refusal, not a guess.
        """
        _git(
            'config', 'core.logallrefupdates', 'true',
            cwd=self.bare, env=self._env(),
        )

        result = self._migrate_from_the_linked_worktree()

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

    def test_a_migration_from_the_bare_main_entry_leaves_it_bare(self):
        """The migration run FROM the bare main entry does not un-bare it.

        Standing in the directory that holds the bare repository is the
        closest the migration comes to the file that decides whether the
        repository is bare at all. A `core.bare = false` written there would
        un-bare the repository for every worktree at once — and nothing in
        the tree would notice.
        """
        holder = self._bare_main_entry('holder-bare-main-entry')

        result = subprocess.run(
            ['bash', str(holder / 'scripts' / 'setup-worktree.sh')],
            cwd=holder,
            capture_output=True, text=True, env=self._env(),
        )

        self.assertEqual(
            'true',
            self._config_get(holder / '.git' / 'config', 'core.bare'),
            'the bare repository was un-bared: ' + result.stdout + result.stderr,
        )
        self.assertNotEqual(
            'false',
            self._config_get(holder / '.git' / 'config.worktree', 'core.bare'),
            'the bare repository\'s main entry was given a core.bare = false: '
            + result.stdout + result.stderr,
        )

    def test_a_migration_from_a_bare_main_entry_with_reflogs_off_leaves_it_bare(self):
        """The key's VALUE decides — and the write goes where it hurts.

        A bare repository whose operator switched reflogs off says nothing
        about how it was created. The migration must not read it as a
        checkout with a broken flag: the write it would make lands in the
        bare repository's own main entry and un-bares the repository.
        """
        holder = self._bare_main_entry('holder-bare-main-entry-no-reflogs')
        _git(
            'config', 'core.logallrefupdates', 'false',
            cwd=holder / '.git', env=self._env(),
        )

        result = subprocess.run(
            ['bash', str(holder / 'scripts' / 'setup-worktree.sh')],
            cwd=holder,
            capture_output=True, text=True, env=self._env(),
        )

        self.assertEqual(
            'true',
            self._config_get(holder / '.git' / 'config', 'core.bare'),
            'the bare repository was un-bared: ' + result.stdout + result.stderr,
        )
        self.assertNotEqual(
            'false',
            self._config_get(holder / '.git' / 'config.worktree', 'core.bare'),
            'the bare repository\'s main entry was given a core.bare = false: '
            + result.stdout + result.stderr,
        )


class EmptyCheckoutMigrationTest(MigrationFixture):
    """A checkout with no commits is still a checkout, and is prepared.

    `git init` creates no INDEX — the index appears when something is staged.
    So a repository that was initialized and never committed to has none, and
    a discriminator that reads "no index" as "bare repository" leaves the
    primary unprepared: the migration switches `extensions.worktreeConfig`
    on, the primary falls back to the shared `core.bare = true`, and the
    primary becomes a repository that refuses every command.

    The index says nothing about it either way — a bare repository can have
    one too. What tells the empty checkout from the bare repository's own
    main entry is the SHAPE of the tree: the checkout's own `.git` entry
    names the common dir, and the bare repository's own main entry has no
    such directory — together with the repository's own record of how it was
    created (`core.logallrefupdates`, which `git init` writes and
    `git init --bare` does not).
    """

    with_commit = False

    def setUp(self) -> None:
        super().setUp()
        # The corruption this migration exists to repair: the shared config
        # claims the repository is bare, so git refuses to work in the
        # primary — and in the linked worktree too, until it is prepared.
        _git('config', 'core.bare', 'true', cwd=self.repo, env=self._env())

    def test_the_primary_of_an_empty_checkout_is_prepared(self):
        result = self._run_setup_worktree(cwd=self.linked)

        self.assertEqual(
            'false',
            self._config_get(self._primary_config(), 'core.bare'),
            'the primary of an empty checkout was not prepared — it was read '
            'as the bare repository\'s own main entry: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertEqual(
            'true',
            self._shared('extensions.worktreeConfig'),
            'the switch did not go on: ' + result.stdout + result.stderr,
        )

    def test_the_doctor_prepares_the_primary_of_an_empty_checkout(self):
        result = self._run_doctor('--fix', cwd=self.linked)

        self.assertEqual(
            'false',
            self._config_get(self._primary_config(), 'core.bare'),
            'the doctor did not prepare the primary of an empty checkout: '
            f'{result.stdout}{result.stderr}',
        )

    def test_the_setup_hooks_recipe_prepares_the_primary_of_an_empty_checkout(self):
        result = self._run_recipe(cwd=self.linked)

        self.assertEqual(
            'false',
            self._config_get(self._primary_config(), 'core.bare'),
            'the recipe did not prepare the primary of an empty checkout: '
            f'{result.stdout}{result.stderr}',
        )

    def test_the_primary_of_an_empty_checkout_stays_usable(self):
        self._run_setup_worktree(cwd=self.linked)

        status = subprocess.run(
            ['git', 'status', '--porcelain'],
            cwd=self.repo,
            capture_output=True, text=True, env=self._env(),
        )

        self.assertEqual(
            0,
            status.returncode,
            'the primary of an empty checkout is broken after the migration: '
            f'{status.stdout}{status.stderr}',
        )


class CorruptedCheckoutRepairTest(MigrationFixture):
    """A checkout that git considers bare can still be repaired.

    `just setup-hooks` and `scripts/setup-worktree.sh` are the ways a
    checkout whose shared `core.bare` was corrupted is repaired — and a
    recipe that asks git where the checkout is (`git rev-parse
    --show-toplevel`) cannot repair it: git refuses to resolve a working
    tree in a checkout it considers bare. So the repair must find the
    checkout WITHOUT git.
    """

    def setUp(self) -> None:
        super().setUp()
        _git('config', 'core.bare', 'true', cwd=self.repo, env=self._env())

    def test_the_recipe_repairs_a_checkout_git_considers_bare(self):
        result = self._run_recipe(cwd=self.repo)

        self.assertEqual(
            0,
            result.returncode,
            'the recipe could not repair a checkout that git considers bare: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertEqual(
            'false',
            self._config_get(self._primary_config(), 'core.bare'),
            'the checkout was not prepared: ' + result.stdout + result.stderr,
        )
        self.assertEqual(
            'true',
            self._shared('extensions.worktreeConfig'),
            'the switch did not go on: ' + result.stdout + result.stderr,
        )

    def test_the_setup_worktree_script_repairs_a_checkout_git_considers_bare(self):
        result = self._run_setup_worktree(cwd=self.repo)

        self.assertEqual(
            0,
            result.returncode,
            'the script could not repair a checkout that git considers bare: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertEqual(
            'false',
            self._config_get(self._primary_config(), 'core.bare'),
            'the checkout was not prepared: ' + result.stdout + result.stderr,
        )


class GitConfigReadingTest(unittest.TestCase):
    """The shared config is read the way git reads it.

    A hand-written parser that disagrees with git is a migration that acts on
    a different repository than the one git sees: the LAST value of a
    repeated key wins, a key written without a value is the boolean true,
    and `yes`, `on` and `1` are true as well.

    So the reading is compared with git's own, value by value.
    """

    def _read_with_the_helper(self, config_file: pathlib.Path) -> tuple[int, str]:
        result = subprocess.run(
            ['bash', '-c',
             'GIT_LAYOUT_DEFER=1 . "$1" && git_layout_config_bool "$2" core.bare',
             'bash', str(HELPER), str(config_file)],
            capture_output=True, text=True,
            env={'PATH': os.environ.get('PATH', ''), 'HOME': os.environ.get('HOME', '')},
        )
        return result.returncode, result.stdout.strip()

    def _read_with_git(self, config_file: pathlib.Path) -> tuple[int, str]:
        result = subprocess.run(
            ['git', 'config', '--file', str(config_file), '--type=bool', '--get', 'core.bare'],
            capture_output=True, text=True,
        )
        return result.returncode, result.stdout.strip()

    def _assert_the_helper_agrees_with_git(self, content: str) -> None:
        with tempfile.TemporaryDirectory(prefix='git-config-reading-') as directory:
            config_file = pathlib.Path(directory) / 'config'
            config_file.write_text(content, encoding='utf-8')

            helper_code, helper_value = self._read_with_the_helper(config_file)
            git_code, git_value = self._read_with_git(config_file)

            self.assertEqual(
                (git_code, git_value),
                (helper_code, helper_value),
                'the helper reads the config differently from git: '
                f'the file was {content!r}',
            )

    def test_the_last_value_of_a_repeated_key_wins(self):
        self._assert_the_helper_agrees_with_git(
            '[core]\n\tbare = false\n\tbare = true\n',
        )

    def test_the_last_value_of_a_repeated_key_wins_the_other_way_too(self):
        self._assert_the_helper_agrees_with_git(
            '[core]\n\tbare = true\n\tbare = false\n',
        )

    def test_a_key_without_a_value_is_the_boolean_true(self):
        self._assert_the_helper_agrees_with_git('[core]\n\tbare\n')

    def test_yes_is_the_boolean_true(self):
        self._assert_the_helper_agrees_with_git('[core]\n\tbare = yes\n')

    def test_a_key_that_is_not_set_is_not_a_boolean(self):
        """The key is NOT in the file at all.

        The name of this test promises an absent key, so the fixture has to be
        an absent key: a file that holds `bare = false` answers a DIFFERENT
        question — that one is about the value, and it is covered by the tests
        above.
        """
        self._assert_the_helper_agrees_with_git('[core]\n')


class MainEntryDiscriminatorTest(unittest.TestCase):
    """The main entry is told from the bare repository's own main entry.

    The primary worktree's config file and the bare repository's own main
    entry config file are THE SAME FILE — the common dir's `config.worktree`.
    A `core.bare = false` written there un-bares the repository for every
    worktree at once.

    The two are told apart by the SHAPE of the tree and by the record the
    repository keeps of how it was created — and by nothing else:

      - the SHAPE: the main entry is a work tree if some directory's own
        `.git` entry names the common dir. A bare repository that stands on
        its own has no such directory, so it is told from a checkout without
        asking a config value — and a setting an operator can change cannot
        turn a bare repository into a checkout.

      - `core.logallrefupdates`: git writes the key when it creates a
        repository WITH a work tree (`git init`, `git clone`) and leaves it
        out when it creates one without (`git init --bare`, `git clone
        --bare`, `git clone --mirror`). The key survives the corruption that
        this migration repairs: a checkout whose `core.bare` was set to true by
        hand still records it.

    So the rule is: a repository that claims to be bare, records reflogs AND
    has a work tree in the shape of the tree is a checkout with a broken flag,
    and it is repaired. A repository that claims to be bare and has no work
    tree in the shape of the tree — the bare repository's own main entry — is
    left alone, whatever its reflog record says.

    What is read is the VALUE of the key, not its presence: a repository
    that records NO reflogs — the key absent, or set to false by hand — says
    nothing about how it was created, and a bare repository whose operator
    switched reflogs off must not be read as a checkout because of it. The
    value "always" is the one spelling Git itself compares outside the
    boolean set, and it says the same thing as "true".

    The INDEX is not evidence at all: a bare repository can have one, and a
    checkout that was initialized and never staged anything has none. A
    migration that repairs on the index un-bares a bare repository — and the
    write lands in the bare repository's own main entry, where it affects
    every worktree of the repository at once.

    A value Git cannot read at all is not an answer either: git itself
    refuses to start in such a repository ("fatal: bad boolean config
    value"), so the helper refuses too and writes nothing.

    The two cases look ALIKE on disk: `git init` and `git init --bare` write
    the same files into the same places (measured on git 2.56), so the
    difference comes from the config — and from the SHAPE of the tree, which
    the helper reads as well: a bare repository that stands on its own holds
    the common dir in a directory that no `.git` entry names.
    """

    def setUp(self) -> None:
        self.tmp = pathlib.Path(tempfile.mkdtemp(prefix='main-entry-discriminator-'))
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.home = self.tmp / 'home'
        self.home.mkdir()

    def _env(self) -> dict[str, str]:
        env = sandbox_env(self.tmp)
        env['HOME'] = str(self.home)
        env['GIT_CONFIG_GLOBAL'] = str(self.home / '.gitconfig')
        env['GIT_CONFIG_NOSYSTEM'] = '1'
        return env

    def _resolve_result(self, start: pathlib.Path) -> subprocess.CompletedProcess:
        """What the helper says about the main entry of the checkout at `start`."""
        script = (
            'GIT_LAYOUT_DEFER=1 . "$1" && git_layout_resolve "$2" && '
            'printf "%s\\n" "$GIT_LAYOUT_MAIN_ENTRY_IS_WORK_TREE"'
        )
        return subprocess.run(
            ['bash', '-c', script, 'bash', str(HELPER), str(start)],
            capture_output=True, text=True,
            env=self._env(),
        )

    def _resolve(self, start: pathlib.Path) -> str:
        """What the helper says about the main entry of the checkout at `start`."""
        result = self._resolve_result(start)
        self.assertEqual(
            0, result.returncode,
            'the helper refused the layout: ' + result.stdout + result.stderr,
        )
        return result.stdout.strip()

    def _ordinary_checkout(self, name: str, commit: bool) -> pathlib.Path:
        """A checkout created by `git init` — the way a work tree is created."""
        checkout = self.tmp / name
        checkout.mkdir()
        _git('init', '-q', '-b', 'main', cwd=checkout, env=self._env())
        if commit:
            _git('commit', '-q', '--allow-empty', '-m', 'init', cwd=checkout, env=self._env())
        return checkout

    def _bare_repository(self, name: str) -> pathlib.Path:
        """A repository created by `git init --bare` — without a work tree."""
        repository = self.tmp / name
        repository.mkdir()
        _git('init', '-q', '--bare', cwd=repository, env=self._env())
        return repository

    def test_an_ordinary_checkout_is_a_work_tree(self):
        checkout = self._ordinary_checkout('checkout', commit=True)
        self.assertEqual('true', self._resolve(checkout))

    def test_an_unborn_ordinary_checkout_is_a_work_tree(self):
        """No index, no commit — and still a checkout."""
        checkout = self._ordinary_checkout('unborn', commit=False)
        self.assertEqual('true', self._resolve(checkout))

    def test_an_unborn_checkout_with_a_broken_bare_flag_is_a_work_tree(self):
        """The corruption this migration repairs does not hide the checkout.

        The index is gone — nothing was ever staged — and the shared config
        claims the repository is bare. The repository's own record of how it
        was created is what is left, and it says: a work tree.
        """
        checkout = self._ordinary_checkout('broken', commit=False)
        _git('config', 'core.bare', 'true', cwd=checkout, env=self._env())
        self.assertEqual('true', self._resolve(checkout))

    def test_a_bare_repository_is_not_a_work_tree(self):
        repository = self._bare_repository('bare.git')
        self.assertEqual('false', self._resolve(repository))

    def test_a_bare_repository_that_records_reflogs_is_refused_from_a_linked_worktree(self):
        """The record alone does not make a checkout out of a bare repository.

        Reflogs are a SETTING: an operator can switch them on in a bare
        repository, and then the repository records them just like a checkout
        does. The record says how the repository was configured, not what it
        IS.

        The question is asked from a LINKED worktree of the bare repository,
        because that is where the answer is not obvious: there the common dir
        is the bare repository itself, and the caller stands in a directory
        that IS a work tree of it.

        And there the answer is not "a checkout with a broken flag" — it is
        UNKNOWN. Two layouts look the same from a linked worktree: the bare
        repository's own main entry, and a checkout that was created with a
        separate git dir (git records that checkout's path nowhere — measured
        on git 2.56). So the helper refuses instead of guessing: nothing is
        written, and the bare repository keeps its bare flag.
        """
        repository = self._bare_repository('bare-reflogs.git')
        _git(
            'config', 'core.logallrefupdates', 'true',
            cwd=repository, env=self._env(),
        )
        linked = self.tmp / 'bare-reflogs-linked'
        _git(
            'worktree', 'add', '-q', '-b', 'linked',
            str(linked), cwd=repository, env=self._env(),
        )

        result = self._resolve_result(linked)

        self.assertNotEqual(
            0, result.returncode,
            'the helper decided the main entry instead of refusing: '
            + result.stdout + result.stderr,
        )
        self.assertIn(
            'cannot be identified', result.stderr,
            'the refusal did not say what it could not decide: '
            + result.stdout + result.stderr,
        )

    def test_a_bare_repository_behind_a_dot_git_that_records_reflogs_is_read_as_a_work_tree(self):
        """The one case the tree cannot tell — and it is named.

        A bare repository that IS the `.git` directory of a directory looks
        exactly like a checkout: the directory holds the `.git` entry that
        names the common dir. Nothing in the files tells the two apart, so the
        record decides — and a bare repository whose operator switched reflogs
        on is read as a checkout. The reading is wrong, and it is the only
        reading the files allow.
        """
        holder = self._bare_behind_a_dot_git('holder-reflogs')
        _git(
            'config', 'core.logallrefupdates', 'true',
            cwd=holder / '.git', env=self._env(),
        )
        self.assertEqual('true', self._resolve(holder))

    def _bare_behind_a_dot_git(self, name: str) -> pathlib.Path:
        """A bare repository that IS the `.git` directory of a directory.

        The bare repository's main entry, reached the way a checkout is
        reached — which is what makes it indistinguishable from a checkout
        whose flag was broken.
        """
        holder = self.tmp / name
        holder.mkdir()
        _git('init', '-q', '--bare', str(holder / '.git'), cwd=holder, env=self._env())
        return holder

    def test_a_bare_repository_behind_a_dot_git_is_not_a_work_tree(self):
        """The bare repository's main entry, reached the way a checkout is.

        From the outside it is a checkout whose flag was broken — but the
        repository's own record says it was created without a work tree, and
        it is left alone.
        """
        holder = self._bare_behind_a_dot_git('holder')
        self.assertEqual('false', self._resolve(holder))

    def test_a_bare_repository_with_reflogs_switched_off_is_not_a_work_tree(self):
        """The VALUE of the key is the evidence — not its presence.

        An operator who switched reflogs off in a bare repository said
        nothing about how the repository was created. The key is there, so a
        discriminator that asks "is the key set?" would read this bare
        repository as a checkout with a broken flag — and the migration
        would then write `core.bare = false` into the bare repository's own
        main entry, un-baring it for every worktree at once.
        """
        holder = self._bare_behind_a_dot_git('holder-reflogs-off')
        _git(
            'config', 'core.logallrefupdates', 'false',
            cwd=holder / '.git', env=self._env(),
        )
        self.assertEqual('false', self._resolve(holder))

    def test_a_bare_repository_that_records_reflogs_with_always_is_read_as_a_work_tree(self):
        """The value "always" says the same thing as "true".

        Git compares "always" itself, outside the boolean set: a repository
        configured with it works. A reader that asks git to convert the value
        to a boolean gets a refusal ("bad boolean config value"), and turns a
        repository that records reflogs into one that records none — which is
        the difference between repairing a checkout and leaving a bare
        repository alone.
        """
        checkout = self._ordinary_checkout('always', commit=True)
        _git('config', 'core.bare', 'true', cwd=checkout, env=self._env())
        _git(
            'config', 'core.logallrefupdates', 'always',
            cwd=checkout, env=self._env(),
        )
        self.assertEqual('true', self._resolve(checkout))

    def test_a_bare_repository_with_an_index_is_not_a_work_tree(self):
        """The INDEX is not evidence — a bare repository can have one.

        A `git add` run against a bare repository with a work tree points at
        writes the index into it. A discriminator that reads "there is an
        index" as "this is a work tree" then writes `core.bare = false` into
        the bare repository's own main entry — and the repository is
        un-bared for every worktree of it at once, without a word to anyone.
        """
        holder = self._bare_behind_a_dot_git('holder-with-index')
        work_tree = self.tmp / 'holder-with-index-worktree'
        work_tree.mkdir()
        (work_tree / 'file.txt').write_text('staged\n', encoding='utf-8')
        _git(
            '--git-dir', str(holder / '.git'),
            '--work-tree', str(work_tree),
            'add', 'file.txt',
            cwd=work_tree, env=self._env(),
        )
        self.assertTrue(
            (holder / '.git' / 'index').exists(),
            'the fixture did not give the bare repository an index',
        )
        self.assertEqual('false', self._resolve(holder))

    def test_a_bare_repository_with_an_unreadable_reflog_value_refuses_the_layout(self):
        """A value git cannot read is not a record of anything.

        The conversion refuses the value, and the refusal is not evidence that
        the repository records no reflogs — it is evidence that the record
        cannot be read at all. So the helper refuses: it does not turn an
        unreadable value into a negative witness, and it does not guess about
        a repository it cannot read. Nothing is written, and the operator is
        told which value to fix.
        """
        holder = self._bare_behind_a_dot_git('holder-bogus-reflogs')
        _git(
            'config', 'core.logallrefupdates', 'bogus',
            cwd=holder / '.git', env=self._env(),
        )

        result = self._resolve_result(holder)

        self.assertNotEqual(
            0, result.returncode,
            'the helper decided about a repository it cannot read: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertIn(
            'core.logallrefupdates',
            result.stderr,
            'the refusal does not say which value is broken: '
            f'{result.stdout}{result.stderr}',
        )

    def test_a_bare_flag_git_cannot_read_refuses_the_layout(self):
        """A broken repository is not a repository this migration decides about.

        Git itself refuses to start in a repository whose `core.bare` is not a
        boolean it can read ("fatal: bad boolean config value"), so a
        migration that guesses there decides about a repository that does not
        exist as far as Git is concerned — and the write it would make lands
        in the main entry. So the helper refuses, and writes nothing.
        """
        checkout = self._ordinary_checkout('broken-bare', commit=True)
        _git('config', 'core.bare', 'bogus', cwd=checkout, env=self._env())

        result = self._resolve_result(checkout)

        self.assertNotEqual(
            0, result.returncode,
            'the helper decided about a repository git itself refuses: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertIn(
            'core.bare',
            result.stderr,
            'the refusal does not say which value is broken: '
            f'{result.stdout}{result.stderr}',
        )

    def test_a_bare_flag_git_cannot_read_refuses_the_layout_of_the_bare_main_entry(self):
        """The refusal does not depend on WHICH layout the caller stands in.

        The bare repository's own main entry holds the shared config, so a
        `core.bare` that git cannot read is read from the very file the
        migration is about to write into. The check is therefore made before
        the layout is decided at all: a repository git refuses to start in is
        refused here too, and nothing is written into it.
        """
        repository = self._bare_repository('broken-bare.git')
        _git('config', 'core.bare', 'bogus', cwd=repository, env=self._env())

        result = self._resolve_result(repository)

        self.assertNotEqual(
            0, result.returncode,
            'the helper decided about a repository git itself refuses: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertIn(
            'core.bare',
            result.stderr,
            'the refusal does not say which value is broken: '
            f'{result.stdout}{result.stderr}',
        )


class SharedConfigWriteFailureTest(MigrationFixture):
    """A switch that cannot be written is a repair that did not happen.

    `extensions.worktreeConfig` is what makes the hook entries visible at
    all: without it, every worktree keeps reading the shared config and the
    entries written into `config.worktree` stay inert. So a migration whose
    switch cannot be written has repaired nothing — and it says so, naming
    the file that refused the write, instead of reporting a success that
    leaves the checkout without hooks.
    """

    def test_the_doctor_reports_a_switch_it_could_not_write(self):
        shared = self._lock_the_shared_config()

        result = self._run_doctor('--fix')

        self.assertNotIn(
            'repaired: worktree config hooks installed',
            result.stdout,
            'the doctor reported a repair that did not happen: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertIn(
            'NOT repaired',
            result.stdout,
            'the doctor did not say that the repair failed: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertIn(
            str(shared),
            result.stdout,
            'the doctor did not name the file that refused the write: '
            f'{result.stdout}{result.stderr}',
        )


class ConfigKeyRemovalTest(unittest.TestCase):
    """Removing a key is checked, not assumed.

    `git config --unset-all` answers 5 when the key is not in the file — that
    is the state a migration wants — and 255 when the file refuses the write.
    The second answer used to be swallowed, and the migration reported success
    while the old value was still in place.

    So the helper answers 0 only when the key is GONE afterwards: the file is
    read back, because a removal that reports success and leaves the value
    behind is the failure this replaces.
    """

    def _remove(self, config_file: pathlib.Path) -> subprocess.CompletedProcess:
        script = (
            'GIT_LAYOUT_DEFER=1 . "$1" && '
            'git_layout_unset_config_key "$2" core.hooksPath'
        )
        return subprocess.run(
            ['bash', '-c', script, 'bash', str(HELPER), str(config_file)],
            capture_output=True, text=True,
            env={'PATH': os.environ.get('PATH', ''), 'HOME': os.environ.get('HOME', '')},
        )

    def _read(self, config_file: pathlib.Path, key: str) -> str:
        result = subprocess.run(
            ['git', 'config', '--file', str(config_file), '--get', key],
            capture_output=True, text=True,
        )
        return result.stdout.strip()

    def test_a_key_that_is_there_is_removed(self):
        with tempfile.TemporaryDirectory(prefix='config-removal-') as directory:
            config_file = pathlib.Path(directory) / 'config'
            config_file.write_text('[core]\n\thooksPath = /old/hooks\n', encoding='utf-8')

            result = self._remove(config_file)

            self.assertEqual(0, result.returncode, result.stdout + result.stderr)
            self.assertEqual('', self._read(config_file, 'core.hooksPath'))

    def test_a_key_that_is_not_there_is_a_success(self):
        """Git answers 5 for "nothing to remove" — and that is the wanted state."""
        with tempfile.TemporaryDirectory(prefix='config-removal-') as directory:
            config_file = pathlib.Path(directory) / 'config'
            config_file.write_text('[core]\n\tbare = false\n', encoding='utf-8')

            result = self._remove(config_file)

            self.assertEqual(0, result.returncode, result.stdout + result.stderr)

    def test_a_file_that_refuses_the_write_is_a_failure(self):
        directory = pathlib.Path(tempfile.mkdtemp(prefix='config-removal-'))
        self.addCleanup(shutil.rmtree, directory, True)
        locked = directory / 'locked'
        locked.mkdir()
        config_file = locked / 'config'
        config_file.write_text('[core]\n\thooksPath = /old/hooks\n', encoding='utf-8')
        locked.chmod(0o555)
        self.addCleanup(locked.chmod, 0o755)

        result = self._remove(config_file)

        self.assertNotEqual(
            0, result.returncode,
            'the removal of a key that could not be removed reported success: '
            + result.stdout + result.stderr,
        )
        self.assertEqual(
            '/old/hooks', self._read(config_file, 'core.hooksPath'),
            'the key was removed even though the file refused the write',
        )


class SharedHooksPathRemovalTest(MigrationFixture):
    """The old shared hooks path is removed — or the migration says it stayed.

    The removal used to be swallowed: `git config --unset-all core.hooksPath
    2>/dev/null || true` answers 255 when the shared config refuses the
    write, and all three implementations reported success while the old
    absolute path was still there. Every worktree of the repository kept
    running another checkout's hooks, and the gate rejects every absolute
    shared hooksPath.

    So the removal is checked in all three implementations, and the file that
    refused the write is named.
    """

    def _prepare(self) -> pathlib.Path:
        """An absolute shared hooks path, and a shared config that refuses writes.

        The switch is already on, so the migration does not try to write it:
        the write that has to fail here is the removal, and nothing else.
        """
        hooks_path = str(self.tmp / 'other-checkout' / '.githooks')
        _git('config', 'core.hooksPath', hooks_path, cwd=self.repo, env=self._env())
        _git(
            'config', 'extensions.worktreeConfig', 'true',
            cwd=self.repo, env=self._env(),
        )
        return self._lock_the_shared_config()

    def _the_hooks_path_is_still_there(self, shared: pathlib.Path) -> bool:
        return bool(self._config_get(shared, 'core.hooksPath'))

    def test_the_doctor_says_the_shared_hooks_path_stayed(self):
        shared = self._prepare()

        result = self._run_doctor('--fix')

        self.assertIn(
            'NOT repaired',
            result.stdout,
            'the doctor did not say that the removal failed: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertIn(
            str(shared),
            result.stdout,
            'the doctor did not name the file that refused the removal: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertNotIn(
            'repaired: worktree config hooks installed',
            result.stdout,
            'the doctor reported a repair it could not make: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertTrue(
            self._the_hooks_path_is_still_there(shared),
            'the old shared hooks path is gone even though the write was refused',
        )

    def test_the_setup_worktree_script_fails_when_the_hooks_path_stays(self):
        shared = self._prepare()

        result = self._run_setup_worktree()

        self.assertNotEqual(
            0, result.returncode,
            'the migration reported success over a shared hooks path it could '
            f'not remove: {result.stdout}{result.stderr}',
        )
        self.assertIn(
            str(shared),
            result.stdout + result.stderr,
            'the failure does not name the file that refused the removal: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertTrue(
            self._the_hooks_path_is_still_there(shared),
            'the old shared hooks path is gone even though the write was refused',
        )

    def test_the_recipe_fails_when_the_hooks_path_stays(self):
        shared = self._prepare()

        result = self._run_recipe()

        self.assertNotEqual(
            0, result.returncode,
            'the recipe reported success over a shared hooks path it could not '
            f'remove: {result.stdout}{result.stderr}',
        )
        self.assertIn(
            str(shared),
            result.stdout + result.stderr,
            'the failure does not name the file that refused the removal: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertTrue(
            self._the_hooks_path_is_still_there(shared),
            'the old shared hooks path is gone even though the write was refused',
        )


class WorktreeConfigSwitchTest(MigrationFixture):
    """The switch is read the way Git reads it, before it is written.

    `extensions.worktreeConfig` is a boolean for Git, so "yes", "on" and "1"
    are the boolean true — a repository that already has it on is not written
    to again. The write is a write into the SHARED config, and a shared
    config that refuses writes is a repository that cannot be repaired that
    way; a migration that writes the switch again would report a failure that
    did not happen.
    """

    def _the_switch_is_on(self) -> None:
        _git(
            'config', 'extensions.worktreeConfig', 'yes',
            cwd=self.repo, env=self._env(),
        )

    def test_the_doctor_leaves_a_switch_that_is_already_on_alone(self):
        self._the_switch_is_on()
        shared = self._lock_the_shared_config()

        result = self._run_doctor('--fix')

        self.assertNotIn(
            'extensions.worktreeConfig could not be written',
            result.stdout,
            'the doctor tried to write a switch that was already on: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertEqual(
            'yes', self._config_get(shared, 'extensions.worktreeConfig'),
            'the switch was rewritten: ' + result.stdout + result.stderr,
        )

    def test_the_setup_worktree_script_leaves_a_switch_that_is_already_on_alone(self):
        self._the_switch_is_on()
        shared = self._lock_the_shared_config()

        result = self._run_setup_worktree()

        self.assertNotIn(
            'could not write extensions.worktreeConfig',
            result.stdout + result.stderr,
            'the script tried to write a switch that was already on: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertEqual(
            'yes', self._config_get(shared, 'extensions.worktreeConfig'),
            'the switch was rewritten: ' + result.stdout + result.stderr,
        )

    def test_the_recipe_leaves_a_switch_that_is_already_on_alone(self):
        self._the_switch_is_on()
        shared = self._lock_the_shared_config()

        result = self._run_recipe()

        self.assertNotIn(
            'extensions.worktreeConfig could not be written',
            result.stdout + result.stderr,
            'the recipe tried to write a switch that was already on: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertEqual(
            'yes', self._config_get(shared, 'extensions.worktreeConfig'),
            'the switch was rewritten: ' + result.stdout + result.stderr,
        )



class UnreadableSwitchTest(MigrationFixture):
    """A switch Git cannot read stops the migration before it writes anything.

    `extensions.worktreeConfig` is a boolean for Git, and a value Git cannot
    read is NOT a switch that is off: Git refuses to START in such a
    repository ("fatal: bad boolean config value"), so every write the
    migration makes is a write into a repository that does not work — and the
    write of the switch itself fails too, AFTER the writes that came before
    it.

    So the switch is validated in the ONE place all three implementations read
    it from, and the migration refuses there: before the first write, and
    before any implementation reads the unreadable value as "off" and tries to
    write it.
    """

    def setUp(self) -> None:
        super().setUp()
        _git(
            'config', '--file', str(self._shared_config()),
            'extensions.worktreeConfig', 'bogus',
            cwd=self.repo, env=self._env(),
        )

    def _config_snapshot(self) -> dict[str, str]:
        """The content of every config file the migration may write."""
        snapshot: dict[str, str] = {}
        for path in (self._shared_config(), self._primary_config(), self._linked_config()):
            if path.exists():
                snapshot[str(path)] = path.read_text(encoding='utf-8')
        return snapshot

    def test_the_doctor_refuses_a_switch_git_cannot_read(self):
        result = self._run_doctor('--fix')

        self.assertNotEqual(
            0, result.returncode,
            'the doctor accepted a switch git cannot read: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertIn(
            'cannot read', result.stdout + result.stderr,
            'the refusal did not say what is wrong: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertIn(
            'bad boolean config value', result.stdout + result.stderr,
            'the refusal did not name the value in git\'s own words: '
            f'{result.stdout}{result.stderr}',
        )

    def test_the_setup_worktree_script_refuses_a_switch_git_cannot_read(self):
        result = self._run_setup_worktree()

        self.assertNotEqual(
            0, result.returncode,
            'the script accepted a switch git cannot read: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertIn(
            'cannot read', result.stdout + result.stderr,
            'the refusal did not say what is wrong: '
            f'{result.stdout}{result.stderr}',
        )

    def test_the_recipe_refuses_a_switch_git_cannot_read(self):
        result = self._run_recipe()

        self.assertNotEqual(
            0, result.returncode,
            'the recipe accepted a switch git cannot read: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertIn(
            'cannot read', result.stdout + result.stderr,
            'the refusal did not say what is wrong: '
            f'{result.stdout}{result.stderr}',
        )

    def test_no_config_file_is_written(self):
        """The refusal comes BEFORE the first write — not after it."""
        before = self._config_snapshot()

        self._run_doctor('--fix')
        self._run_setup_worktree()
        self._run_recipe()

        self.assertEqual(
            before, self._config_snapshot(),
            'a migration wrote into a repository git itself refuses to start in',
        )

    def test_the_switch_is_not_rewritten_as_the_boolean_true(self):
        """The unreadable value is not "off" — so it is not written over."""
        self._run_doctor('--fix')
        self._run_setup_worktree()
        self._run_recipe()

        self.assertEqual(
            'bogus',
            self._shared('extensions.worktreeConfig'),
            'the unreadable switch was overwritten: the operator\'s value is gone',
        )


class SeparateGitDirPrimaryTest(MigrationFixture):
    """A primary worktree that cannot be seen is not a bare repository.

    `git init --separate-git-dir` puts the git dir somewhere else and leaves a
    `.git` FILE in the checkout that names it. Git 2.56 writes no
    `core.worktree` for that layout, so the checkout's path is recorded
    NOWHERE in the repository: from a linked worktree, the primary checkout
    cannot be found at all. (Measured on git 2.56: `git worktree list
    --porcelain` names the GIT DIR as the main worktree in this layout, and in
    the layout of a bare repository alike.)

    So "no primary found" is not the same as "this is a bare repository": the
    primary is either a checkout that has to be prepared, or the bare
    repository's own main entry, which must not be touched — and the write
    that tells them apart (`core.bare = false` into the common dir's
    `config.worktree`, which is BOTH the primary's config file and the bare
    repository's own main entry) is the destructive one.

    The migration therefore refuses there: it writes nothing, it does not
    switch the repo-wide extension on, and it says what the operator can do.
    """

    def setUp(self) -> None:
        self.tmp = pathlib.Path(tempfile.mkdtemp(prefix='separate-git-dir-'))
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.home = self.tmp / 'home'
        self.home.mkdir()

        # The git dir has a name of its own — it does not end in `.git`, so it
        # cannot be reconstructed from the name of the checkout.
        self.git_dir = self.tmp / 'metadata'
        self.repo = self.tmp / 'repository'
        self.repo.mkdir()
        _git(
            'init', '-q', '-b', 'main',
            '--separate-git-dir', str(self.git_dir),
            str(self.repo),
            cwd=self.tmp, env=self._env(),
        )
        _git('config', 'user.email', 'migration@example.com', cwd=self.repo, env=self._env())
        _git('config', 'user.name', 'migration', cwd=self.repo, env=self._env())
        self._install_checkout_files(self.repo)
        (self.repo / 'README.md').write_text('# fixture\n', encoding='utf-8')
        _git('add', 'README.md', cwd=self.repo, env=self._env())
        _git('commit', '-q', '-m', 'init', cwd=self.repo, env=self._env())

        self.linked = self.tmp / 'linked'
        _git(
            'worktree', 'add', '-q', '-b', 'linked', str(self.linked),
            cwd=self.repo, env=self._env(),
        )
        self._install_checkout_files(self.linked)

        self._write_sgate(self.repo, 'repo')
        self._write_sgate(self.linked, 'linked')

        # The corruption this migration repairs: the shared config claims the
        # repository is bare. The repository's own record — it was created
        # WITH a work tree — survives it.
        _git(
            'config', '--file', str(self._shared_config()),
            'core.bare', 'true',
            cwd=self.repo, env=self._env(),
        )

    # The config files live in the separate git dir, not in the checkout.

    def _shared_config(self) -> pathlib.Path:
        return self.git_dir / 'config'

    def _primary_config(self) -> pathlib.Path:
        return self.git_dir / 'config.worktree'

    def _linked_config(self) -> pathlib.Path:
        return self.git_dir / 'worktrees' / 'linked' / 'config.worktree'

    def _config_snapshot(self) -> dict[str, str]:
        """The content of every config file the migration may write."""
        snapshot: dict[str, str] = {}
        for path in (self._shared_config(), self._primary_config(), self._linked_config()):
            if path.exists():
                snapshot[str(path)] = path.read_text(encoding='utf-8')
        return snapshot

    def test_the_doctor_refuses_a_primary_it_cannot_identify(self):
        result = self._run_doctor('--fix', cwd=self.linked)

        self.assertNotEqual(
            0, result.returncode,
            'the doctor accepted a primary worktree it cannot identify: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertIn(
            'cannot be identified', result.stdout + result.stderr,
            'the refusal did not say what it could not decide: '
            f'{result.stdout}{result.stderr}',
        )

    def test_the_setup_worktree_script_refuses_a_primary_it_cannot_identify(self):
        result = self._run_setup_worktree(cwd=self.linked)

        self.assertNotEqual(
            0, result.returncode,
            'the script accepted a primary worktree it cannot identify: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertIn(
            'cannot be identified', result.stdout + result.stderr,
            'the refusal did not say what it could not decide: '
            f'{result.stdout}{result.stderr}',
        )

    def test_the_recipe_refuses_a_primary_it_cannot_identify(self):
        result = self._run_recipe(cwd=self.linked)

        self.assertNotEqual(
            0, result.returncode,
            'the recipe accepted a primary worktree it cannot identify: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertIn(
            'cannot be identified', result.stdout + result.stderr,
            'the refusal did not say what it could not decide: '
            f'{result.stdout}{result.stderr}',
        )

    def test_nothing_is_written(self):
        """The refusal comes BEFORE the first write."""
        before = self._config_snapshot()

        self._run_doctor('--fix', cwd=self.linked)
        self._run_setup_worktree(cwd=self.linked)
        self._run_recipe(cwd=self.linked)

        self.assertEqual(
            before, self._config_snapshot(),
            'a migration wrote into a repository whose primary it cannot see',
        )

    def test_the_switch_is_not_switched_on(self):
        """A repo-wide switch is not switched on while the primary is unknown."""
        self._run_doctor('--fix', cwd=self.linked)
        self._run_setup_worktree(cwd=self.linked)
        self._run_recipe(cwd=self.linked)

        self.assertNotEqual(
            'true', self._shared('extensions.worktreeConfig'),
            'the extension was switched on while the primary worktree was '
            'unprepared: every worktree of the repository reads its own '
            'config.worktree from now on',
        )

    def test_the_primary_is_not_given_a_bare_flag_of_its_own(self):
        """The primary's config file is the bare repository's main entry too."""
        self._run_doctor('--fix', cwd=self.linked)
        self._run_setup_worktree(cwd=self.linked)
        self._run_recipe(cwd=self.linked)

        self.assertNotEqual(
            'false', self._config_get(self._primary_config(), 'core.bare'),
            'the primary was given a core.bare = false on a guess: the file is '
            'the bare repository\'s own main entry in the other reading',
        )

    def test_the_same_layout_migrates_when_the_config_does_not_claim_bare(self):
        """The refusal is about the UNKNOWN, not about the layout.

        The same repository, with a shared config that does not claim the
        repository is bare: the main entry is a work tree in git's own
        default reading, so the migration runs — and the primary stays
        usable.
        """
        _git(
            'config', '--file', str(self._shared_config()),
            'core.bare', 'false',
            cwd=self.repo, env=self._env(),
        )

        result = self._run_setup_worktree(cwd=self.linked)

        self.assertEqual(
            0, result.returncode,
            'the migration refused a repository it could decide: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertEqual(
            'true', self._shared('extensions.worktreeConfig'),
            'the extension was not switched on: '
            f'{result.stdout}{result.stderr}',
        )
        status = subprocess.run(
            ['git', '-C', str(self.repo), 'rev-parse', '--is-bare-repository'],
            capture_output=True, text=True, env=self._env(),
        )
        self.assertEqual(
            'false', status.stdout.strip(),
            'the primary checkout does not work after the migration: '
            f'{status.stdout}{status.stderr}',
        )


    def _assert_the_primary_was_repaired(self, result: subprocess.CompletedProcess) -> None:
        self.assertNotIn(
            'cannot be identified', result.stdout + result.stderr,
            'the primary was refused although it stands right here: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertEqual(
            'false', self._config_get(self._primary_config(), 'core.bare'),
            'the primary was not given a bare flag of its own: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertEqual(
            'true', self._shared('extensions.worktreeConfig'),
            'the extension was not switched on: '
            f'{result.stdout}{result.stderr}',
        )
        status = subprocess.run(
            ['git', '-C', str(self.repo), 'rev-parse', '--is-bare-repository'],
            capture_output=True, text=True, env=self._env(),
        )
        self.assertEqual(
            'false', status.stdout.strip(),
            'the primary checkout does not work after the migration: '
            f'{status.stdout}{status.stderr}',
        )

    def test_the_primary_checkout_repairs_the_corrupted_bare_flag(self):
        """The refusal is about the UNKNOWN — and from the primary it is known.

        The same repository, with the same corrupted `core.bare = true`, run
        from the checkout it was created in: the primary IS visible from here,
        so the main entry is identified, and the migration REPAIRS the flag
        instead of refusing it.

        This is the case the refusal must not swallow: a repair that is
        refused from the primary is a repair that cannot be done at all.
        """
        result = self._run_setup_worktree(cwd=self.repo)

        self.assertEqual(
            0, result.returncode,
            'the migration refused a repository it could decide: '
            f'{result.stdout}{result.stderr}',
        )
        self._assert_the_primary_was_repaired(result)

    def test_the_doctor_repairs_the_corrupted_bare_flag_from_the_primary(self):
        result = self._run_doctor('--fix', cwd=self.repo)

        self._assert_the_primary_was_repaired(result)

    def test_the_recipe_repairs_the_corrupted_bare_flag_from_the_primary(self):
        result = self._run_recipe(cwd=self.repo)

        self.assertEqual(
            0, result.returncode,
            'the recipe refused a repository it could decide: '
            f'{result.stdout}{result.stderr}',
        )
        self._assert_the_primary_was_repaired(result)


class UnreadableWorktreeConfigTest(MigrationFixture):
    """A per-worktree config Git cannot read stops the migration.

    `extensions.worktreeConfig` is repo-wide: the moment it is on, every
    worktree reads its OWN `config.worktree`, and Git refuses to start in a
    worktree whose file holds a boolean it cannot read ("fatal: bad boolean
    config value" — measured on git 2.56: a worktree whose `config.worktree`
    holds `core.logallrefupdates = bogus` fails every command that reads that
    key, with `git commit` among them).

    Until the switch is on, such a file is INERT — so the value is not a
    broken repository yet: it is one the migration would BREAK, by switching
    the repo-wide extension on. And the write that repairs the value the
    migration writes (`core.bare = false`) cannot repair the OTHER booleans in
    the same file: the file stays unreadable for Git.

    So the per-worktree files are validated in the ONE place all three
    implementations read them from, and the migration refuses there: before
    the first write, and before the switch is turned on.
    """

    def setUp(self) -> None:
        super().setUp()
        self._break(self._linked_config())

    def _break(self, config_file: pathlib.Path, key: str = 'core.bare',
               value: str = 'bogus') -> pathlib.Path:
        """Put a value Git cannot read into a per-worktree config file.

        The key is written the way Git writes it — the section in brackets
        and the name under it — so the file holds a value Git cannot READ,
        not a line Git cannot PARSE. (A line it cannot parse is a different
        defect, and Git names it in different words.)
        """
        section, _, name = key.rpartition('.')
        config_file.write_text(f'[{section}]\n\t{name} = {value}\n', encoding='utf-8')
        return config_file

    def _restore(self, config_file: pathlib.Path) -> None:
        """Undo a break — a worktree whose file is not there at all."""
        if config_file.exists():
            config_file.unlink()

    def _config_snapshot(self) -> dict[str, str]:
        """The content of every config file the migration may write."""
        snapshot: dict[str, str] = {}
        for path in (self._shared_config(), self._primary_config(), self._linked_config()):
            if path.exists():
                snapshot[str(path)] = path.read_text(encoding='utf-8')
        return snapshot

    def test_the_doctor_refuses_a_worktree_config_git_cannot_read(self):
        result = self._run_doctor('--fix')

        self.assertNotEqual(
            0, result.returncode,
            'the doctor accepted a worktree config git cannot read: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertIn(
            'cannot read', result.stdout + result.stderr,
            'the refusal did not say what is wrong: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertIn(
            'bad boolean config value', result.stdout + result.stderr,
            'the refusal did not name the value in git\'s own words: '
            f'{result.stdout}{result.stderr}',
        )

    def test_the_setup_worktree_script_refuses_a_worktree_config_git_cannot_read(self):
        result = self._run_setup_worktree()

        self.assertNotEqual(
            0, result.returncode,
            'the script accepted a worktree config git cannot read: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertIn(
            'cannot read', result.stdout + result.stderr,
            'the refusal did not say what is wrong: '
            f'{result.stdout}{result.stderr}',
        )

    def test_the_recipe_refuses_a_worktree_config_git_cannot_read(self):
        result = self._run_recipe()

        self.assertNotEqual(
            0, result.returncode,
            'the recipe accepted a worktree config git cannot read: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertIn(
            'cannot read', result.stdout + result.stderr,
            'the refusal did not say what is wrong: '
            f'{result.stdout}{result.stderr}',
        )

    def test_no_config_file_is_written(self):
        """The refusal comes BEFORE the first write — not after it."""
        before = self._config_snapshot()

        self._run_doctor('--fix')
        self._run_setup_worktree()
        self._run_recipe()

        self.assertEqual(
            before, self._config_snapshot(),
            'a migration wrote into a repository git itself refuses to start in',
        )

    def test_the_switch_stays_off(self):
        """The switch is what makes the broken file visible to git."""
        self._run_doctor('--fix')
        self._run_setup_worktree()
        self._run_recipe()

        self.assertEqual(
            '', self._shared('extensions.worktreeConfig'),
            'the switch was turned on over a worktree git cannot read: '
            'the worktree breaks the moment it is',
        )

    def test_a_value_the_write_cannot_repair_is_refused_too(self):
        """The write repairs `core.bare` — it cannot repair the other keys.

        `core.bare` is the value the migration writes, so a broken one is
        overwritten. The booleans BESIDE it are not written at all, and a
        file that holds one of them broken stays unreadable for Git after the
        write — so it is refused before the write, not after it.
        """
        self._restore(self._linked_config())
        self._break(self._linked_config(), key='core.logallrefupdates')

        result = self._run_setup_worktree()

        self.assertNotEqual(
            0, result.returncode,
            'the script accepted a worktree config with a boolean it cannot repair: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertEqual(
            '', self._shared('extensions.worktreeConfig'),
            'the switch was turned on over a worktree git cannot read: '
            f'{result.stdout}{result.stderr}',
        )

    def test_the_primary_worktree_config_is_validated_too(self):
        """The primary's own config file is a per-worktree config file.

        It is the common dir's `config.worktree` — and it is the file the
        linked-worktree loop does not cover, so a migration that validated
        only the linked ones would write into it without ever reading it.
        """
        self._restore(self._linked_config())
        self._break(self._primary_config())

        result = self._run_setup_worktree(cwd=self.linked)

        self.assertNotEqual(
            0, result.returncode,
            'the script accepted a primary config git cannot read: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertEqual(
            '', self._shared('extensions.worktreeConfig'),
            'the switch was turned on over a primary git cannot read: '
            f'{result.stdout}{result.stderr}',
        )


class WorktreeConfigGitAcceptsTest(MigrationFixture):
    """A value Git itself accepts is not a broken config.

    `core.logallrefupdates = always` is the one string Git compares outside
    the boolean set, and it WORKS: a repository configured with it records
    reflogs. `git config --type=bool` refuses to read that very same file —
    so a reader that used the boolean converter alone would call a working
    repository broken, and the migration would refuse where it could run.
    """

    def setUp(self) -> None:
        super().setUp()
        self._linked_config().write_text(
            '[core]\n\tlogallrefupdates = always\n', encoding='utf-8',
        )

    def test_the_migration_is_not_refused_by_a_value_git_accepts(self):
        result = self._run_setup_worktree()

        self.assertEqual(
            0, result.returncode,
            'the migration refused a repository git can read: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertNotIn(
            'cannot read', result.stdout + result.stderr,
            'a value git itself accepts was called broken: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertEqual(
            'true', self._shared('extensions.worktreeConfig'),
            'the extension was not switched on: '
            f'{result.stdout}{result.stderr}',
        )


class UnreadableSharedReflogTest(MigrationFixture):
    """A shared reflog record Git cannot read stops the migration — in EVERY layout.

    `core.logallrefupdates` is not only the record that tells a checkout from a
    bare repository: Git reads it ITSELF whenever it writes a reflog, and a
    value it cannot read makes those commands fail ("fatal: bad boolean config
    value", measured on git 2.56: `git commit` in such a repository fails).

    So the record is validated in every layout, not only where the bare flag
    is the discriminator: an ordinary checkout — one whose shared config says
    `core.bare = false` — is refused there as well, and nothing is written.
    """

    def setUp(self) -> None:
        super().setUp()
        # An ORDINARY checkout: the shared config says it is not bare, so the
        # bare flag is not the discriminator here and the record is not read as
        # part of it.
        _git(
            'config', '--file', str(self._shared_config()),
            'core.bare', 'false',
            cwd=self.repo, env=self._env(),
        )
        _git(
            'config', '--file', str(self._shared_config()),
            'core.logallrefupdates', 'bogus',
            cwd=self.repo, env=self._env(),
        )

    def _config_snapshot(self) -> dict[str, str]:
        """The content of every config file the migration may write."""
        snapshot: dict[str, str] = {}
        for path in (self._shared_config(), self._primary_config(), self._linked_config()):
            if path.exists():
                snapshot[str(path)] = path.read_text(encoding='utf-8')
        return snapshot

    def test_the_doctor_refuses_a_shared_reflog_value_git_cannot_read(self):
        result = self._run_doctor('--fix')

        self.assertNotEqual(
            0, result.returncode,
            'the doctor accepted a shared reflog record git cannot read: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertIn(
            'cannot read', result.stdout + result.stderr,
            'the refusal did not say what is wrong: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertIn(
            'core.logallrefupdates', result.stdout + result.stderr,
            'the refusal did not name the value that has to be fixed: '
            f'{result.stdout}{result.stderr}',
        )

    def test_the_setup_worktree_script_refuses_a_shared_reflog_value_git_cannot_read(self):
        result = self._run_setup_worktree()

        self.assertNotEqual(
            0, result.returncode,
            'the script accepted a shared reflog record git cannot read: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertIn(
            'cannot read', result.stdout + result.stderr,
            'the refusal did not say what is wrong: '
            f'{result.stdout}{result.stderr}',
        )

    def test_the_recipe_refuses_a_shared_reflog_value_git_cannot_read(self):
        result = self._run_recipe()

        self.assertNotEqual(
            0, result.returncode,
            'the recipe accepted a shared reflog record git cannot read: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertIn(
            'cannot read', result.stdout + result.stderr,
            'the refusal did not say what is wrong: '
            f'{result.stdout}{result.stderr}',
        )

    def test_no_config_file_is_written(self):
        """The refusal comes BEFORE the first write."""
        before = self._config_snapshot()

        self._run_doctor('--fix')
        self._run_setup_worktree()
        self._run_recipe()

        self.assertEqual(
            before, self._config_snapshot(),
            'a migration wrote into a repository git itself refuses to work in',
        )

    def test_the_switch_stays_off(self):
        self._run_doctor('--fix')
        self._run_setup_worktree()
        self._run_recipe()

        self.assertNotEqual(
            'true', self._shared('extensions.worktreeConfig'),
            'the switch was turned on over a shared config git cannot read: '
            'every worktree of the repository reads its own config from now on',
        )

    def test_the_hooks_are_not_installed(self):
        """A refusal installs no hooks."""
        self._run_doctor('--fix')
        self._run_setup_worktree()
        self._run_recipe()

        self.assertEqual(
            '', self._config_get(self._primary_config(), 'hook.hk-pre-commit.command'),
            'hooks were installed in a repository the migration refused: '
            'the refusal has to come before the first write',
        )


class SwitchWriteFailureAgreesTest(MigrationFixture):
    """The three implementations leave the SAME state when the switch fails.

    The order the three share: every worktree's bare flag first, then the
    hook entries, then the repo-wide switch, and only then the obsolete
    hooks paths. Until the switch is on, the per-worktree config is INERT —
    so a switch that cannot be written leaves the hooks written but
    invisible, and the obsolete hooks path still in place, which means the
    hooks that were running keep running.

    The three used to disagree about this: the doctor and the recipe switched
    the extension on FIRST, so a switch that could not be written left a
    repository without hooks written at all, while the script had already
    written them. The state below is the one all three leave now.
    """

    def _assert_the_same_state(self, result: subprocess.CompletedProcess) -> None:
        self.assertNotEqual(
            'true', self._shared('extensions.worktreeConfig'),
            'the switch was switched on although it could not be written: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertEqual(
            'bash .githooks/pre-commit',
            self._config_get(self._primary_config(), 'hook.hk-pre-commit.command'),
            'the hook entries are not in the worktree config: the three '
            'implementations have to leave the same state behind: '
            f'{result.stdout}{result.stderr}',
        )

    def test_the_doctor_leaves_the_hooks_written_and_the_switch_off(self):
        self._lock_the_shared_config()

        result = self._run_doctor('--fix')

        self.assertIn(
            'NOT repaired', result.stdout,
            'the doctor did not say that the repair failed: '
            f'{result.stdout}{result.stderr}',
        )
        self._assert_the_same_state(result)

    def test_the_script_leaves_the_hooks_written_and_the_switch_off(self):
        self._lock_the_shared_config()

        result = self._run_setup_worktree()

        self.assertNotEqual(
            0, result.returncode,
            'the script reported success over a switch it could not write: '
            f'{result.stdout}{result.stderr}',
        )
        self._assert_the_same_state(result)

    def test_the_recipe_leaves_the_hooks_written_and_the_switch_off(self):
        self._lock_the_shared_config()

        result = self._run_recipe()

        self.assertNotEqual(
            0, result.returncode,
            'the recipe reported success over a switch it could not write: '
            f'{result.stdout}{result.stderr}',
        )
        self._assert_the_same_state(result)

    # ── the hooks that were running keep running ───────────────────────────

    def _install_an_active_hooks_path(self) -> None:
        """Put an ACTIVE hooks path into this worktree's own config.

        `.githooks` is where this repository's hooks live, so a worktree
        whose config names it runs them. The migration removes that value —
        but only AFTER the switch is on, so that the moment the new hooks
        become visible is the moment the old ones stop being used. A failed
        switch write has to leave the old hooks running.
        """
        _git(
            'config', '--file', str(self._primary_config()),
            'core.hooksPath', '.githooks',
            cwd=self.repo, env=self._env(),
        )

    def _assert_the_old_hooks_are_still_there(self, result: subprocess.CompletedProcess) -> None:
        self.assertEqual(
            '.githooks',
            self._config_get(self._primary_config(), 'core.hooksPath'),
            'the old hooks path was removed although the switch could not be '
            'written — the checkout is left with no hooks at all: '
            f'{result.stdout}{result.stderr}',
        )

    def test_the_doctor_keeps_the_old_hooks_path_when_the_switch_fails(self):
        self._install_an_active_hooks_path()
        self._lock_the_shared_config()

        result = self._run_doctor('--fix')

        self._assert_the_old_hooks_are_still_there(result)

    def test_the_script_keeps_the_old_hooks_path_when_the_switch_fails(self):
        self._install_an_active_hooks_path()
        self._lock_the_shared_config()

        result = self._run_setup_worktree()

        self._assert_the_old_hooks_are_still_there(result)

    def test_the_recipe_keeps_the_old_hooks_path_when_the_switch_fails(self):
        self._install_an_active_hooks_path()
        self._lock_the_shared_config()

        result = self._run_recipe()

        self._assert_the_old_hooks_are_still_there(result)


class WorktreeConfigWriteFailureAgreesTest(MigrationFixture):
    """A worktree config that refuses the write stops all three the same way.

    The preparation of a worktree — the `core.bare = false` that every
    worktree needs before the switch goes on — is a write into that
    worktree's own config file. A file that refuses the write is a
    fail-closed condition: the switch stays off, no hook entries are
    written, and the hooks that were running keep running. The three
    implementations have to leave the SAME state behind.
    """

    def _lock_the_primary_config(self) -> pathlib.Path:
        """Make the primary worktree's own config unwritable, and readable.

        The config is a symlink to a file in a directory that cannot be
        written. Git resolves the symlink before it locks the file, so the
        write fails — while every read still works, which is what leaves the
        migration free to get as far as the write.
        """
        primary = self._primary_config()
        primary.parent.mkdir(parents=True, exist_ok=True)
        primary.write_text('[core]\n\tbare = false\n', encoding='utf-8')
        locked_dir = self.tmp / 'locked-primary'
        locked_dir.mkdir()
        locked_config = locked_dir / 'config.worktree'
        locked_config.write_text(primary.read_text(encoding='utf-8'), encoding='utf-8')
        locked_dir.chmod(0o555)
        self.addCleanup(locked_dir.chmod, 0o755)
        primary.unlink()
        primary.symlink_to(locked_config)
        return primary

    def _assert_the_same_state(self, result: subprocess.CompletedProcess) -> None:
        self.assertNotEqual(
            'true', self._shared('extensions.worktreeConfig'),
            'the switch was switched on although a worktree config refused the '
            f'write: {result.stdout}{result.stderr}',
        )
        self.assertEqual(
            '', self._config_get(self._primary_config(), 'hook.hk-pre-commit.command'),
            'the hook entries were written although a worktree config refused '
            f'the write: {result.stdout}{result.stderr}',
        )
        self.assertIn(
            'core.bare=false',
            result.stdout + result.stderr,
            'the refusal did not say which write failed: '
            f'{result.stdout}{result.stderr}',
        )

    def test_the_doctor_stops_at_the_worktree_that_refuses_the_write(self):
        self._lock_the_primary_config()

        result = self._run_doctor('--fix')

        self._assert_the_same_state(result)

    def test_the_script_stops_at_the_worktree_that_refuses_the_write(self):
        self._lock_the_primary_config()

        result = self._run_setup_worktree()

        self.assertNotEqual(
            0, result.returncode,
            'the script reported success over a worktree config that refused '
            f'the write: {result.stdout}{result.stderr}',
        )
        self._assert_the_same_state(result)

    def test_the_recipe_stops_at_the_worktree_that_refuses_the_write(self):
        self._lock_the_primary_config()

        result = self._run_recipe()

        self.assertNotEqual(
            0, result.returncode,
            'the recipe reported success over a worktree config that refused '
            f'the write: {result.stdout}{result.stderr}',
        )
        self._assert_the_same_state(result)


class SharedReflogAlwaysIsAcceptedTest(MigrationFixture):
    """`always` is a value Git ACCEPTS, so it does not stop the migration.

    `core.logallrefupdates = always` is the one string Git compares outside
    the boolean set. The migration reads the record with the boolean
    converter, so a reader that used the converter alone would refuse a
    repository that works — and the record is read in EVERY layout now, so
    the exception has to hold in every layout too.
    """

    def setUp(self) -> None:
        super().setUp()
        _git(
            'config', '--file', str(self._shared_config()),
            'core.logallrefupdates', 'always',
            cwd=self.repo, env=self._env(),
        )

    def _assert_the_migration_ran(self, result: subprocess.CompletedProcess) -> None:
        self.assertNotIn(
            'cannot read', result.stdout + result.stderr,
            'a value git accepts was refused: ' + result.stdout + result.stderr,
        )
        self.assertEqual(
            'true', self._shared('extensions.worktreeConfig'),
            'the migration did not run over a value git accepts: '
            + result.stdout + result.stderr,
        )

    def test_the_doctor_migrates_over_the_accepted_value(self):
        result = self._run_doctor('--fix')

        self._assert_the_migration_ran(result)

    def test_the_script_migrates_over_the_accepted_value(self):
        result = self._run_setup_worktree()

        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self._assert_the_migration_ran(result)

    def test_the_recipe_migrates_over_the_accepted_value(self):
        result = self._run_recipe()

        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self._assert_the_migration_ran(result)


class SwitchWriteFailureRollsBackTest(MigrationFixture):
    """A switch that cannot be written puts the removed hooks paths BACK.

    The order the three implementations share: every worktree's bare flag,
    then the hook entries, then the obsolete hooks paths, and the switch LAST.

    The switch is last because it is what makes the new entries visible, and
    a checkout that has both the old hooks path and the new entries runs its
    hooks TWICE. So the paths are taken away first — and a switch that cannot
    be written has to give them back, because a checkout whose old hooks are
    gone and whose new hooks are invisible runs NO hooks at all.

    The three used to disagree about this: the doctor and the recipe switched
    the extension on FIRST, so a switch that could not be written left a
    repository without hooks written at all, while the script had already
    written them.
    """

    def _assert_the_old_hooks_paths_are_back(self, result: subprocess.CompletedProcess) -> None:
        self.assertEqual(
            str(self.repo / '.githooks'),
            self._shared('core.hooksPath'),
            'the shared hooks path was not put back although the switch could '
            'not be written — the checkout is left with no hooks at all: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertEqual(
            '.githooks',
            self._config_get(self._primary_config(), 'core.hooksPath'),
            'the hooks path of this worktree was not put back although the '
            'switch could not be written — the checkout is left with no hooks '
            f'at all: {result.stdout}{result.stderr}',
        )
        self.assertNotEqual(
            'true', self._shared('extensions.worktreeConfig'),
            'the switch was switched on although it could not be written: '
            f'{result.stdout}{result.stderr}',
        )

    def test_the_doctor_puts_the_hooks_paths_back(self):
        self._install_the_old_hooks_paths()
        self._refuse_the_switch_write()

        result = self._run_doctor('--fix')

        self._assert_the_old_hooks_paths_are_back(result)

    def test_the_script_puts_the_hooks_paths_back(self):
        self._install_the_old_hooks_paths()
        self._refuse_the_switch_write()

        result = self._run_setup_worktree()

        self.assertNotEqual(
            0, result.returncode,
            'the script reported success over a switch it could not write: '
            f'{result.stdout}{result.stderr}',
        )
        self._assert_the_old_hooks_paths_are_back(result)

    def test_the_recipe_puts_the_hooks_paths_back(self):
        self._install_the_old_hooks_paths()
        self._refuse_the_switch_write()

        result = self._run_recipe()

        self.assertNotEqual(
            0, result.returncode,
            'the recipe reported success over a switch it could not write: '
            f'{result.stdout}{result.stderr}',
        )
        self._assert_the_old_hooks_paths_are_back(result)

    # ── the switch is the LAST write ───────────────────────────────────────

    def _assert_the_paths_were_gone_before_the_switch(self, record: pathlib.Path) -> None:
        seen = record.read_text(encoding='utf-8')
        self.assertIn(
            'shared=\n', seen,
            'the shared hooks path was still in place when the switch was '
            f'written: {seen}',
        )
        self.assertIn(
            'worktree=\n', seen,
            'the hooks path of this worktree was still in place when the '
            f'switch was written: {seen}',
        )

    def test_the_doctor_writes_the_switch_last(self):
        self._install_the_old_hooks_paths()
        record = self._refuse_the_switch_write()

        self._run_doctor('--fix')

        self._assert_the_paths_were_gone_before_the_switch(record)

    def test_the_script_writes_the_switch_last(self):
        self._install_the_old_hooks_paths()
        record = self._refuse_the_switch_write()

        self._run_setup_worktree()

        self._assert_the_paths_were_gone_before_the_switch(record)

    def test_the_recipe_writes_the_switch_last(self):
        self._install_the_old_hooks_paths()
        record = self._refuse_the_switch_write()

        self._run_recipe()

        self._assert_the_paths_were_gone_before_the_switch(record)


class HooksRunOnceAfterMigrationTest(MigrationFixture):
    """A migrated checkout runs its hooks ONCE.

    Git runs the configured hook FIRST and the hook in the hooks directory
    LAST (git-hook(1), git 2.54+), so a checkout that has both runs its hooks
    twice. The migration removes the old hooks path before the switch makes
    the new entries visible — and this is what that buys.

    The first test is the reason the order is what it is: it is a checkout
    that has both, and its hook runs twice. The second is the state the
    migration leaves behind, and its hook runs once.
    """

    def _install_a_counting_hook(self) -> pathlib.Path:
        """A pre-commit hook that counts how often it ran."""
        counter = self.repo / 'hook-count'
        hook = self.repo / '.githooks' / 'pre-commit'
        hook.write_text(
            '#!/usr/bin/env bash\nprintf "run\\n" >> hook-count\nexit 0\n',
            encoding='utf-8',
        )
        hook.chmod(0o755)
        return counter

    def _commit(self) -> None:
        (self.repo / 'a-new-file.txt').write_text('content\n', encoding='utf-8')
        _git('add', 'a-new-file.txt', cwd=self.repo, env=self._env())
        _git('commit', '-q', '-m', 'a commit', cwd=self.repo, env=self._env())

    def _runs(self, counter: pathlib.Path) -> int:
        if not counter.exists():
            return 0
        return len(counter.read_text(encoding='utf-8').splitlines())

    def test_a_checkout_with_both_runs_its_hook_twice(self):
        """The reason for the order: git runs the configured hook AND the hook in the directory."""
        counter = self._install_a_counting_hook()
        _git(
            'config', '--file', str(self._shared_config()),
            'core.hooksPath', str(self.repo / '.githooks'),
            cwd=self.repo, env=self._env(),
        )
        _git(
            'config', '--file', str(self._primary_config()),
            'core.hooksPath', '.githooks',
            cwd=self.repo, env=self._env(),
        )
        _git('config', 'extensions.worktreeConfig', 'true', cwd=self.repo, env=self._env())
        _git(
            'config', '--file', str(self._primary_config()),
            'hook.hk-pre-commit.command', 'bash .githooks/pre-commit',
            cwd=self.repo, env=self._env(),
        )
        _git(
            'config', '--file', str(self._primary_config()),
            'hook.hk-pre-commit.event', 'pre-commit',
            cwd=self.repo, env=self._env(),
        )

        self._commit()

        self.assertEqual(
            2, self._runs(counter),
            'git did not run the hook twice in a checkout that has both the '
            'hooks path and the config hooks — the order of the migration '
            'rests on this behaviour, and this git does not have it',
        )

    def test_the_migrated_checkout_runs_its_hook_once(self):
        counter = self._install_a_counting_hook()
        _git(
            'config', '--file', str(self._shared_config()),
            'core.hooksPath', str(self.repo / '.githooks'),
            cwd=self.repo, env=self._env(),
        )
        _git(
            'config', '--file', str(self._primary_config()),
            'core.hooksPath', '.githooks',
            cwd=self.repo, env=self._env(),
        )

        result = self._run_doctor('--fix')
        self.assertIn(
            'repaired', result.stdout,
            'the doctor did not repair the checkout: ' + result.stdout + result.stderr,
        )

        self._commit()

        self.assertEqual(
            1, self._runs(counter),
            'the migrated checkout ran its hook more than once — the old '
            'hooks path is still in place next to the new config hooks',
        )


class AlreadyEnabledSwitchTest(MigrationFixture):
    """The extension is ALREADY on: the entries are written after the paths are gone.

    While the extension is off, the per-worktree config is INERT — an entry
    written into it is not the hook git runs yet. While the extension is ON,
    the very same entry is LIVE, and a live entry next to the old hooks path
    runs the hook TWICE (git runs the configured hook first and the hook in
    the hooks directory last).

    So the order cannot be "the entries, then the paths": it is "the paths,
    then the entries" — in every case, and not only when the migration turns
    the extension on itself. A migration that writes the entries first leaves
    a checkout that runs its hook twice for as long as the old path is there,
    and a removal that fails afterwards leaves that double run behind.
    """

    def _switch_the_extension_on(self) -> None:
        _git('config', 'extensions.worktreeConfig', 'true', cwd=self.repo, env=self._env())

    def _assert_the_paths_were_gone_when_the_entries_were_written(
        self, record: pathlib.Path,
    ) -> None:
        self.assertTrue(
            record.exists(),
            'the hook entries were never written — the migration did not get '
            'that far, so this test says nothing about the order',
        )
        seen = record.read_text(encoding='utf-8')
        self.assertIn(
            'shared=\n', seen,
            'the shared hooks path was still in place when the hook entries '
            f'were written — the entries were live next to it: {seen}',
        )
        self.assertIn(
            'worktree=\n', seen,
            'the hooks path of this worktree was still in place when the hook '
            f'entries were written — the entries were live next to it: {seen}',
        )

    def test_the_doctor_writes_the_entries_after_the_paths_are_gone(self):
        self._install_the_old_hooks_paths()
        self._switch_the_extension_on()
        record = self._install_the_git_shim(GIT_SHIM_HOOK_ENTRY)

        self._run_doctor('--fix')

        self._assert_the_paths_were_gone_when_the_entries_were_written(record)

    def test_the_script_writes_the_entries_after_the_paths_are_gone(self):
        self._install_the_old_hooks_paths()
        self._switch_the_extension_on()
        record = self._install_the_git_shim(GIT_SHIM_HOOK_ENTRY)

        self._run_setup_worktree()

        self._assert_the_paths_were_gone_when_the_entries_were_written(record)

    def test_the_recipe_writes_the_entries_after_the_paths_are_gone(self):
        self._install_the_old_hooks_paths()
        self._switch_the_extension_on()
        record = self._install_the_git_shim(GIT_SHIM_HOOK_ENTRY)

        self._run_recipe()

        self._assert_the_paths_were_gone_when_the_entries_were_written(record)

    def _assert_no_entry_was_written(self, result: subprocess.CompletedProcess) -> None:
        self.assertEqual(
            '', self._config_get(self._primary_config(), 'hook.hk-pre-commit.command'),
            'the hook entry was written although the old hooks path was still '
            'in place — the entry is live next to it, so the checkout runs '
            'its hook twice: ' + result.stdout + result.stderr,
        )

    def test_the_doctor_leaves_no_entry_next_to_the_old_path(self):
        """A removal that fails leaves the checkout as it was — with no entry."""
        self._install_the_old_hooks_paths()
        self._switch_the_extension_on()
        self._lock_the_shared_config()

        result = self._run_doctor('--fix')

        self._assert_no_entry_was_written(result)

    def test_the_script_leaves_no_entry_next_to_the_old_path(self):
        self._install_the_old_hooks_paths()
        self._switch_the_extension_on()
        self._lock_the_shared_config()

        result = self._run_setup_worktree()

        self._assert_no_entry_was_written(result)

    def test_the_recipe_leaves_no_entry_next_to_the_old_path(self):
        self._install_the_old_hooks_paths()
        self._switch_the_extension_on()
        self._lock_the_shared_config()

        result = self._run_recipe()

        self._assert_no_entry_was_written(result)

    def test_the_migrated_checkout_runs_its_hook_once(self):
        """The point of the order, in behaviour: one run, not two."""
        log = self._install_the_directory_hook()
        self._install_the_old_hooks_paths()
        self._switch_the_extension_on()

        result = self._run_doctor('--fix')
        self.assertIn(
            'repaired', result.stdout,
            'the doctor did not repair the checkout: ' + result.stdout + result.stderr,
        )

        self._make_a_commit()

        self.assertEqual(
            ['hook'], self._hook_runs(log),
            'the migrated checkout did not run its hook exactly once — the '
            'old hooks path is still in place next to the new config hooks',
        )


class RollbackKeepsTheHooksWorkingTest(MigrationFixture):
    """A rolled-back migration leaves the checkout running the hooks it ran before.

    A rollback is not a matter of config values: the hooks have to WORK. So
    the test does what a developer does — it commits — and looks at what ran.

    Two hooks are in play. The hook in the hooks directory is the old
    installation, and it is what the rollback has to bring back. The hook in
    the config is the new one, and after a rollback it cannot run at all: the
    switch is off, so git does not read the per-worktree config. The config
    hook that is probed here is named `custom-pre-commit` on purpose — the
    migration does not manage it, so it survives the migration untouched and
    says whether ANY config hook was live.
    """

    def _rollback_the_migration(self, run) -> subprocess.CompletedProcess:
        """Run a migration that cannot finish, and leave the checkout rolled back."""
        self._install_the_old_hooks_paths()
        self._install_a_config_hook()
        self._install_the_directory_hook()
        self._refuse_the_switch_write()
        return run()

    def _assert_the_old_hook_still_works(self, result: subprocess.CompletedProcess) -> None:
        log = self.repo / 'hook-runs'
        self._make_a_commit()
        self.assertEqual(
            ['hook'], self._hook_runs(log),
            'the hooks that ran before the migration do not run after the '
            'rollback — the checkout was left without hooks: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertNotEqual(
            'true', self._shared('extensions.worktreeConfig'),
            'the switch was switched on although it could not be written: '
            f'{result.stdout}{result.stderr}',
        )

    def test_the_doctor_leaves_the_old_hook_working(self):
        result = self._rollback_the_migration(lambda: self._run_doctor('--fix'))

        self._assert_the_old_hook_still_works(result)

    def test_the_script_leaves_the_old_hook_working(self):
        result = self._rollback_the_migration(self._run_setup_worktree)

        self.assertNotEqual(
            0, result.returncode,
            'the script reported success over a switch it could not write: '
            f'{result.stdout}{result.stderr}',
        )
        self._assert_the_old_hook_still_works(result)

    def test_the_recipe_leaves_the_old_hook_working(self):
        result = self._rollback_the_migration(self._run_recipe)

        self.assertNotEqual(
            0, result.returncode,
            'the recipe reported success over a switch it could not write: '
            f'{result.stdout}{result.stderr}',
        )
        self._assert_the_old_hook_still_works(result)


class RollbackFailureWarnsTest(MigrationFixture):
    """A rollback that cannot put the hooks path back says the checkout runs no hooks.

    The rollback is the last line of defence: a checkout whose old hooks are
    gone and whose new hooks are invisible runs NO hooks at all — and that is
    worse than running them twice. So when the rollback itself cannot put the
    path back, the implementations have to say so, in those words.

    The shim refuses exactly two writes: the switch, and the write that puts a
    hooks path back. The removal still works, so the migration gets as far as
    the point where it has to give the path back.
    """

    def _refuse_the_rollback(self) -> None:
        self._install_the_git_shim(GIT_SHIM_ROLLBACK)

    def _assert_the_warning(self, result: subprocess.CompletedProcess, expected: str) -> None:
        output = result.stdout + result.stderr
        self.assertIn(
            expected, output,
            'the checkout was left without hooks and nobody was told: ' + output,
        )

    def test_the_doctor_says_the_checkout_runs_no_hooks(self):
        self._install_the_old_hooks_paths()
        self._refuse_the_rollback()

        result = self._run_doctor('--fix')

        self._assert_the_warning(
            result,
            'AND the hooks paths could not be put back: this checkout runs no '
            'hooks until the repair succeeds',
        )

    def test_the_script_says_the_checkout_runs_no_hooks(self):
        self._install_the_old_hooks_paths()
        self._refuse_the_rollback()

        result = self._run_setup_worktree()

        self._assert_the_warning(
            result,
            'AND the hooks paths could not be put back: this checkout runs no '
            'hooks until the migration succeeds',
        )

    def test_the_recipe_says_the_checkout_runs_no_hooks(self):
        self._install_the_old_hooks_paths()
        self._refuse_the_rollback()

        result = self._run_recipe()

        self._assert_the_warning(
            result,
            'AND the hooks paths could not be put back: this checkout runs no '
            'hooks until the recipe succeeds',
        )


class HookEntryWriteFailureTest(MigrationFixture):
    """A hook entry that cannot be written is taken away again — EXACTLY.

    The hook entries are written last of the migration, so a failure there
    happens after the old hooks paths were taken away. The rollback has to put
    them back, and it has to put them back EXACTLY:

    * a key that was not there before has to go away again — and a key that
      refuses the removal answers 5 ("you try to unset an option which does
      not exist"), which is the state the rollback wants, not a failure;
    * a key that WAS there has to come back with ALL of its values — a hook
      key can hold several values (`hook.<name>.event` is multi-valued), and
      `git config --get` returns only the last one.

    And when the entries cannot be put back at all, the old hooks paths have
    to STAY away: a checkout that has both the old hooks path and the entries
    the migration wrote runs its hook twice.
    """

    def _install_a_multi_valued_hook_entry(self) -> None:
        """A hook key with TWO values — the migration's own write cannot land on it.

        `git config key value` refuses to overwrite a multi-valued key, so the
        migration fails on its own here — no shim needed, and the failure is
        the one a real checkout hits.
        """
        _git(
            'config', '--file', str(self._primary_config()),
            'hook.hk-pre-commit.event', 'pre-commit',
            cwd=self.repo, env=self._env(),
        )
        _git(
            'config', '--file', str(self._primary_config()),
            '--add', 'hook.hk-pre-commit.event', 'commit-msg',
            cwd=self.repo, env=self._env(),
        )

    def _the_multi_valued_entry_is_intact(self, result: subprocess.CompletedProcess) -> None:
        self.assertEqual(
            ['pre-commit', 'commit-msg'],
            self._config_get_all(self._primary_config(), 'hook.hk-pre-commit.event'),
            'the rollback did not put the two event registrations back — one of '
            'them is gone for good: ' + result.stdout + result.stderr,
        )

    def _the_entries_are_gone_again(self, result: subprocess.CompletedProcess) -> None:
        for name in ('hk-pre-commit', 'hk-post-checkout', 'hk-post-merge', 'hk-pre-push'):
            for suffix in ('command', 'event'):
                key = f'hook.{name}.{suffix}'
                values = self._config_get_all(self._primary_config(), key)
                if name == 'hk-pre-commit' and suffix == 'event':
                    continue
                self.assertEqual(
                    [], values,
                    f'the entry {key} was left behind by the rollback — the '
                    'checkout runs a hook the migration was supposed to take '
                    'away: ' + result.stdout + result.stderr,
                )

    def _the_old_hooks_path_is_back(self) -> None:
        self.assertEqual(
            '.githooks', self._config_get(self._primary_config(), 'core.hooksPath'),
            'the old hooks path was not put back — the checkout runs no hooks '
            'until the migration succeeds',
        )

    def _the_old_hook_still_works(self, result: subprocess.CompletedProcess) -> None:
        log = self.repo / 'hook-runs'
        self._make_a_commit()
        self.assertEqual(
            ['hook'], self._hook_runs(log),
            'the hooks that ran before the migration do not run after the '
            f'rollback: {result.stdout}{result.stderr}',
        )

    def _no_missing_hooks_warning(self, result: subprocess.CompletedProcess) -> None:
        output = result.stdout + result.stderr
        self.assertNotIn(
            'runs no hooks', output,
            'the rollback did exactly what it was asked to do, and the checkout '
            'still runs its hooks — but nobody was told it runs none: ' + output,
        )

    def _the_migration_failed(self, result: subprocess.CompletedProcess) -> None:
        self.assertNotEqual(
            0, result.returncode,
            'the migration reported success over a hook entry it could not '
            f'write: {result.stdout}{result.stderr}',
        )

    def _fail_on_a_multi_valued_entry(self, run) -> subprocess.CompletedProcess:
        self._install_the_old_hooks_paths()
        self._install_the_directory_hook()
        self._install_a_multi_valued_hook_entry()
        return run()

    def test_the_doctor_puts_the_multi_valued_entry_back(self):
        result = self._fail_on_a_multi_valued_entry(lambda: self._run_doctor('--fix'))

        self._the_migration_failed(result)
        self._the_multi_valued_entry_is_intact(result)
        self._the_entries_are_gone_again(result)
        self._the_old_hooks_path_is_back()
        self._the_old_hook_still_works(result)
        self._no_missing_hooks_warning(result)

    def test_the_script_puts_the_multi_valued_entry_back(self):
        result = self._fail_on_a_multi_valued_entry(self._run_setup_worktree)

        self._the_migration_failed(result)
        self._the_multi_valued_entry_is_intact(result)
        self._the_entries_are_gone_again(result)
        self._the_old_hooks_path_is_back()
        self._the_old_hook_still_works(result)
        self._no_missing_hooks_warning(result)

    def test_the_recipe_puts_the_multi_valued_entry_back(self):
        result = self._fail_on_a_multi_valued_entry(self._run_recipe)

        self._the_migration_failed(result)
        self._the_multi_valued_entry_is_intact(result)
        self._the_entries_are_gone_again(result)
        self._the_old_hooks_path_is_back()
        self._the_old_hook_still_works(result)
        self._no_missing_hooks_warning(result)

    def _fail_on_a_hook_write(self, run) -> subprocess.CompletedProcess:
        self._install_the_old_hooks_paths()
        self._install_the_directory_hook()
        self._install_the_git_shim(GIT_SHIM_HOOK_WRITE)
        return run()

    def test_the_doctor_takes_a_failed_hook_entry_away_again(self):
        result = self._fail_on_a_hook_write(lambda: self._run_doctor('--fix'))

        self._the_migration_failed(result)
        self._the_entries_are_gone_again(result)
        self._the_old_hooks_path_is_back()
        self._the_old_hook_still_works(result)
        self._no_missing_hooks_warning(result)

    def test_the_script_takes_a_failed_hook_entry_away_again(self):
        result = self._fail_on_a_hook_write(self._run_setup_worktree)

        self._the_migration_failed(result)
        self._the_entries_are_gone_again(result)
        self._the_old_hooks_path_is_back()
        self._the_old_hook_still_works(result)
        self._no_missing_hooks_warning(result)

    def test_the_recipe_takes_a_failed_hook_entry_away_again(self):
        result = self._fail_on_a_hook_write(self._run_recipe)

        self._the_migration_failed(result)
        self._the_entries_are_gone_again(result)
        self._the_old_hooks_path_is_back()
        self._the_old_hook_still_works(result)
        self._no_missing_hooks_warning(result)

    def _the_paths_stay_away(self) -> None:
        self.assertEqual(
            '', self._config_get(self._primary_config(), 'core.hooksPath'),
            'the old hooks path was put back although the entries could not be '
            'put back — the checkout runs its hook twice',
        )

    def test_the_doctor_keeps_the_paths_away_when_the_entries_stay_away(self):
        self._install_the_old_hooks_paths()
        self._install_the_git_shim(GIT_SHIM_ENTRY_RESTORE)

        result = self._run_doctor('--fix')

        self._the_migration_failed(result)
        self._the_paths_stay_away()
        self.assertIn(
            'the hook entries could not be put back', result.stdout + result.stderr,
            'the checkout was left in a state nobody was told about: '
            + result.stdout + result.stderr,
        )

    def test_the_script_keeps_the_paths_away_when_the_entries_stay_away(self):
        self._install_the_old_hooks_paths()
        self._install_the_git_shim(GIT_SHIM_ENTRY_RESTORE)

        result = self._run_setup_worktree()

        self._the_migration_failed(result)
        self._the_paths_stay_away()
        self.assertIn(
            'the hook entries could not be put back', result.stdout + result.stderr,
            'the checkout was left in a state nobody was told about: '
            + result.stdout + result.stderr,
        )

    def test_the_recipe_keeps_the_paths_away_when_the_entries_stay_away(self):
        self._install_the_old_hooks_paths()
        self._install_the_git_shim(GIT_SHIM_ENTRY_RESTORE)

        result = self._run_recipe()

        self._the_migration_failed(result)
        self._the_paths_stay_away()
        self.assertIn(
            'the hook entries could not be put back', result.stdout + result.stderr,
            'the checkout was left in a state nobody was told about: '
            + result.stdout + result.stderr,
        )


if __name__ == '__main__':
    unittest.main()
