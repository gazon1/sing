"""Tests for `scripts/doctor.sh` — the repairs it writes, and where it writes them.

The doctor exists because a broken checkout is silent: a lost `core.hooksPath`
means git runs no hooks at all and every push reads as a green one, and a
`core.bare = true` makes every command in the checkout refuse.

The repair used to be written with a plain `git config`, which lands in the
SHARED config — the one every worktree of the clone reads. So one worktree's
repair became twenty checkouts' configuration: an absolute `core.hooksPath`
made every worktree run one checkout's hooks, and a `core.bare = false`
un-bared the repository for everyone at once (ADR
`docs/decisions/2026-10-23-the-bare-flag-lives-in-the-worktree-config.md`).
The gate that holds the doctor and the gate to one declaration
(`scripts/check-checkout-invariants.py` against `config/checkout-invariants.json`)
went red over it, because the doctor wrote an absolute path where the
declaration says a relative one.

Three properties are held here, each on a throwaway repository in a temporary
directory — the real checkout of this machine is never judged, never repaired
and never written to:

  - the repair lands in THIS worktree's own `config.worktree`, and the shared
    config keeps no `core.hooksPath` at all;
  - the verdict does not depend on the directory the doctor was started from:
    the same checkout, started from its root and from a subdirectory, is
    judged the same way and repaired the same way;
  - a relative hooks path that leads nowhere is reported BROKEN, and the report
    names the path relative to the repository root — because that is how git
    resolves it, and a path resolved against the current directory is a
    different path entirely.

The environment is the sandbox the repository already uses
(`scripts/tests/git_sandbox.py`): the variables git exports to a hook are
removed, the upward walk stops at the fixture's own directory, and HOME and the
global git config point inside the temporary directory — so a test that writes
a config value writes it into the fixture and nowhere else.
"""

import os
import pathlib
import shutil
import subprocess
import sys
import tempfile
import unittest

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
SCRIPT = REPO_ROOT / 'scripts' / 'doctor.sh'
SETUP_WORKTREE = REPO_ROOT / 'scripts' / 'setup-worktree.sh'
HELPER = REPO_ROOT / 'config' / 'git-layout.sh'
DECLARATION = REPO_ROOT / 'config' / 'checkout-invariants.json'
sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))

from git_sandbox import assert_own_repository, git as _git, sandbox_env  # noqa: E402

#: The snippet that sources the helper and prints what it resolved. It is the
#: helper's own contract: the variables it sets, one per line.
RESOLVE = r'''
set -u
. "$1"
for name in GIT_LAYOUT_ROOT GIT_LAYOUT_GIT_DIR GIT_LAYOUT_COMMON_DIR \
            GIT_LAYOUT_SHARED_CONFIG GIT_LAYOUT_WORKTREE_CONFIG \
            GIT_LAYOUT_MAIN_ROOT GIT_LAYOUT_ROOT_IS_GIT_DIR; do
    printf '%s=%s\n' "$name" "${!name}"
done
printf 'GIT_LAYOUT_CANONICAL_ROOTS=%s\n' "${GIT_LAYOUT_CANONICAL_ROOTS[*]}"
'''


class DoctorShTest(unittest.TestCase):
    """The doctor judges a checkout, and repairs it where it is allowed to."""

    def setUp(self) -> None:
        self.tmp = pathlib.Path(tempfile.mkdtemp(prefix='doctor-sh-'))
        self.addCleanup(shutil.rmtree, self.tmp, True)

        self.home = self.tmp / 'home'
        self.home.mkdir()

        # The gate tooling of THIS checkout: a venv named after it, whose
        # `sgate` answers `whereami` with this checkout's own path. The doctor
        # asks the tooling whose service is in question, and a checkout without
        # tooling of its own is a broken checkout — the same shape as a
        # checkout without its Gradle wrapper.
        self.venv = self.home / '.venvs' / 'singularity-todo-repo'
        self.venv_bin = self.venv / 'bin'
        self.venv_bin.mkdir(parents=True)

        self.repo = self.tmp / 'repo'
        self.repo.mkdir()
        _git('init', '-q', '-b', 'main', cwd=self.repo, env=self._env())

        # The hooks the doctor is expected to point at.
        hooks = self.repo / '.githooks'
        hooks.mkdir()
        for name in ('pre-commit', 'post-checkout', 'post-merge', 'pre-push'):
            hook = hooks / name
            hook.write_text('#!/usr/bin/env bash\nexit 0\n', encoding='utf-8')
            hook.chmod(0o755)

        # The private Gradle home the doctor asks about.
        gradle_home = self.repo / 'gw'
        gradle_home.write_text('#!/usr/bin/env bash\nexit 0\n', encoding='utf-8')
        gradle_home.chmod(0o755)

        # The declaration the doctor and the gate both read.
        config = self.repo / 'config'
        config.mkdir()
        (config / 'checkout-invariants.json').write_text(
            DECLARATION.read_text(encoding='utf-8'), encoding='utf-8',
        )

        # A remote, so that the checkout is healthy in every other respect.
        _git('remote', 'add', 'origin', str(self.tmp / 'remote.git'), cwd=self.repo, env=self._env())

        # A file and a commit: an ordinary checkout has an INDEX, and the index
        # is what tells it apart from the bare repository's own main entry — a
        # bare repository has none, because a work tree is what has an index.
        # A repository with no commits has no index either, so the fixture
        # would not be the checkout the doctor is written for: the corrupted
        # bare flag of an empty repository is indistinguishable from the bare
        # repository's own flag, and the doctor leaves both alone.
        (self.repo / 'README.md').write_text('# fixture\n', encoding='utf-8')
        _git('add', 'README.md', cwd=self.repo, env=self._env())
        _git(
            '-c', 'user.email=doctor@example.com', '-c', 'user.name=doctor',
            'commit', '-q', '-m', 'init',
            cwd=self.repo, env=self._env(),
        )

        # The gate tooling of THIS checkout: a venv named after it, whose
        # `sgate` answers `whereami` with this checkout's own path. The doctor
        # asks the tooling whose service is in question, and a checkout without
        # tooling of its own is a broken checkout — the same shape as a
        # checkout without its Gradle wrapper.
        self._write_sgate(self.repo)

        # A subdirectory: the doctor must judge the same checkout from there.
        self.subdir = self.repo / 'nested' / 'deeper'
        self.subdir.mkdir(parents=True)

        self.script = self._install()
        assert_own_repository(self, self.repo, self._env())

    # ── the fixture ─────────────────────────────────────────────────────────

    def _write_sgate(self, checkout: pathlib.Path) -> None:
        """A `sgate` that answers `whereami` with the checkout it serves."""
        sgate = self.venv_bin / 'sgate'
        sgate.write_text(
            '#!/usr/bin/env bash\n'
            f'printf "%s\\n" "{checkout}"\n',
            encoding='utf-8',
        )
        sgate.chmod(0o755)

    def _env(self) -> dict[str, str]:
        """The fixture's own environment: git cannot reach past its own tree.

        `sandbox_env` removes the variables git exports to a hook — a fixture
        that inherits `GIT_DIR` writes its configuration into the repository
        the hook is about — and stops the upward walk at the fixture's own
        directory. HOME and the global git config point inside the temporary
        directory, so nothing of the developer's own configuration is read, and
        nothing of it is written.
        """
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
        # The venv of THIS checkout, named: the doctor asks the tooling whose
        # service is in question, and the ambient environment must not decide
        # which tooling that is.
        env['SINGULARITY_TOOLS_VENV'] = str(self.venv)
        return env

    def _install(self) -> pathlib.Path:
        """Put the doctor into the fixture, the way a checkout carries it.

        The layout helper comes with it: the doctor reads the layout of a
        checkout from config/git-layout.sh, and a checkout that does not carry
        the helper cannot be judged.
        """
        scripts = self.repo / 'scripts'
        scripts.mkdir(exist_ok=True)
        target = scripts / 'doctor.sh'
        target.write_text(SCRIPT.read_text(encoding='utf-8'), encoding='utf-8')
        target.chmod(0o755)
        helper = self.repo / 'config' / 'git-layout.sh'
        helper.write_text(HELPER.read_text(encoding='utf-8'), encoding='utf-8')
        return target

    def _run(self, *args: str, cwd: pathlib.Path | None = None) -> subprocess.CompletedProcess:
        return subprocess.run(
            ['bash', str(self.script), *args],
            cwd=cwd or self.repo,
            capture_output=True,
            text=True,
            env=self._env(),
        )

    def _shared_config(self) -> pathlib.Path:
        """The config every worktree of this repository reads."""
        return self.repo / '.git' / 'config'

    def _worktree_config(self) -> pathlib.Path:
        """This worktree's own config — the only place the doctor may write."""
        return self.repo / '.git' / 'config.worktree'

    def _config_get(self, config_file: pathlib.Path, key: str) -> str:
        result = subprocess.run(
            ['git', 'config', '--file', str(config_file), '--get', key],
            env=self._env(),
            capture_output=True, text=True,
        )
        return result.stdout.strip()

    def _effective(self, key: str) -> str:
        """The value git itself reads in this checkout."""
        result = subprocess.run(
            ['git', 'config', '--get', key],
            cwd=self.repo,
            env=self._env(),
            capture_output=True, text=True,
        )
        return result.stdout.strip()

    def _verdict(self, stdout: str) -> list[str]:
        """The verdict lines — the `OK` and `BROKEN` ones."""
        return [
            line for line in stdout.splitlines()
            if line.startswith('  OK ') or line.startswith('  BROKEN ')
        ]

    def _install_hooks(self) -> None:
        """Install required hooks in this worktree's own config.worktree."""
        _git('config', 'extensions.worktreeConfig', 'true', cwd=self.repo, env=self._env())
        wt = self._worktree_config()
        for event in ('pre-commit', 'post-checkout', 'post-merge', 'pre-push'):
            _git('config', '--file', str(wt), f'hook.hk-{event}.command', f'bash .githooks/{event}', cwd=self.repo, env=self._env())
            _git('config', '--file', str(wt), f'hook.hk-{event}.event', event, cwd=self.repo, env=self._env())

    def _make_healthy(self) -> None:
        """The configuration a checkout that holds every invariant carries."""
        self._install_hooks()
        _git(
            'config', 'core.sshCommand', 'ssh -o ServerAliveInterval=30',
            cwd=self.repo, env=self._env(),
        )

    # ── the properties ──────────────────────────────────────────────────────

    def test_the_repair_lands_in_this_worktree_and_not_in_the_shared_config(self):
        """Hook installation goes to this worktree's config.worktree."""
        _git('config', 'extensions.worktreeConfig', 'true', cwd=self.repo, env=self._env())

        result = self._run('--fix')

        self.assertEqual(1, result.returncode, result.stdout + result.stderr)
        shared = self._shared_config().read_text(encoding='utf-8')
        self.assertNotIn('hooksPath', shared, f'the repair wrote core.hooksPath to shared config: {shared}')
        self.assertTrue(self._worktree_config().exists(), 'the repair did not land in config.worktree')
        self.assertEqual('bash .githooks/pre-push', self._config_get(self._worktree_config(), 'hook.hk-pre-push.command'))
        self.assertEqual('pre-push', self._config_get(self._worktree_config(), 'hook.hk-pre-push.event'))

    def test_the_bare_flag_is_never_written_into_the_shared_config(self):
        """ADR: a `core.bare = false` in the shared config un-bares every worktree."""
        _git('config', 'extensions.worktreeConfig', 'true', cwd=self.repo, env=self._env())
        _git('config', 'core.bare', 'true', cwd=self.repo, env=self._env())

        result = self._run('--fix')

        self.assertEqual(1, result.returncode, result.stdout + result.stderr)
        self.assertEqual(
            'true',
            self._config_get(self._shared_config(), 'core.bare'),
            'the shared config\'s bare flag was overwritten',
        )
        self.assertEqual(
            'false',
            self._config_get(self._worktree_config(), 'core.bare'),
        )

    def test_every_worktree_is_prepared_before_the_shared_switch_is_switched_on(self):
        """The switch is repo-wide; a worktree without the bare flag breaks.

        `extensions.worktreeConfig` is on or off for the WHOLE repository, and
        the moment it is on every worktree reads `core.bare` from its own
        config.worktree. A worktree that does not say `core.bare = false` falls
        back to the shared value, and where the shared value says `true` that
        worktree becomes a bare repository: `git status`, `git add` and
        `git commit` refuse there, while the checkout that switched the
        extension on still looks fine.

        So the doctor has to prepare every linked worktree BEFORE it switches
        the extension on — the same order scripts/setup-worktree.sh and
        `just setup-hooks` use.
        """
        _git(
            '-c', 'user.email=doctor@example.com', '-c', 'user.name=doctor',
            'commit', '-q', '--allow-empty', '-m', 'init',
            cwd=self.repo, env=self._env(),
        )
        linked = self.tmp / 'linked'
        _git('worktree', 'add', '-q', '-b', 'linked', str(linked), cwd=self.repo, env=self._env())
        # The shared config says the repository is bare — the case in which a
        # worktree without its own flag turns into a bare repository.
        _git('config', 'core.bare', 'true', cwd=self.repo, env=self._env())
        # And the hooks are broken, so that --fix has something to repair.
        _git('config', 'core.hooksPath', '.githooks', cwd=self.repo, env=self._env())

        result = self._run('--fix')

        self.assertEqual(1, result.returncode, result.stdout + result.stderr)
        linked_config = self.repo / '.git' / 'worktrees' / 'linked' / 'config.worktree'
        self.assertTrue(
            linked_config.exists(),
            'the linked worktree was not prepared before the switch: '
            f'{result.stdout}{result.stderr}',
        )
        self.assertEqual(
            'false',
            self._config_get(linked_config, 'core.bare'),
            'the linked worktree reads the shared bare flag and is broken',
        )
        self.assertEqual(
            'true',
            self._config_get(self._shared_config(), 'extensions.worktreeConfig'),
        )

    def test_the_verdict_does_not_depend_on_the_directory_the_doctor_started_in(self):
        """A subdirectory is another directory, but it is the same checkout."""
        from_root = self._run()
        from_subdir = self._run(cwd=self.subdir)

        self.assertEqual(from_root.returncode, from_subdir.returncode)
        self.assertEqual(
            self._verdict(from_root.stdout),
            self._verdict(from_subdir.stdout),
            'the doctor judged the checkout differently from a subdirectory',
        )
        self.assertEqual(from_root.stdout, from_subdir.stdout)

    def test_the_repair_is_the_same_from_a_subdirectory(self):
        """The write goes to the same file, whatever the directory was."""
        _git('config', 'extensions.worktreeConfig', 'true', cwd=self.repo, env=self._env())

        self._run('--fix', cwd=self.subdir)

        self.assertEqual('bash .githooks/pre-push', self._config_get(self._worktree_config(), 'hook.hk-pre-push.command'))
        self.assertNotIn('hooksPath', self._shared_config().read_text(encoding='utf-8'))

    def test_a_shared_obsolete_hookspath_is_broken(self):
        """Shared core.hooksPath is obsolete in the config-hook model."""
        self._install_hooks()
        _git('config', 'core.hooksPath', '.githooks', cwd=self.repo, env=self._env())

        result = self._run()

        self.assertEqual(1, result.returncode, result.stdout + result.stderr)
        broken = [line for line in self._verdict(result.stdout) if 'core.hooksPath' in line or 'hook' in line]
        self.assertTrue(any('BROKEN' in line for line in broken), result.stdout)

    def test_a_worktree_local_hookspath_is_broken(self):
        """A worktree-local core.hooksPath shadows the hooks the doctor reports.

        Git runs the hooks of the path this key names, so the worktree config
        hooks never run — while the doctor reports them as installed, and the
        checkout looks healthy while it runs nothing. The gate says the same
        about this key (scripts/check-hooks-path.py), and the two have to say
        the same thing.
        """
        self._make_healthy()
        _git(
            'config', '--file', str(self._worktree_config()), 'core.hooksPath', '.githooks',
            cwd=self.repo, env=self._env(),
        )

        result = self._run()

        self.assertEqual(1, result.returncode, result.stdout + result.stderr)
        broken = [
            line for line in self._verdict(result.stdout)
            if 'worktree core.hooksPath' in line
        ]
        self.assertEqual(1, len(broken), result.stdout)
        self.assertTrue(broken[0].startswith('  BROKEN '), broken[0])

    def test_the_fix_removes_a_worktree_local_hookspath(self):
        """The repair removes the key from THIS worktree's config.

        The repair is what the doctor does with the finding it just made: a
        key that is reported as broken and left in place is a finding the
        operator has to resolve by hand, every time.
        """
        self._make_healthy()
        _git(
            'config', '--file', str(self._worktree_config()), 'core.hooksPath', '.githooks',
            cwd=self.repo, env=self._env(),
        )

        first = self._run('--fix')
        self.assertEqual(1, first.returncode, first.stdout + first.stderr)
        self.assertNotIn(
            'core.hooksPath',
            self._worktree_config().read_text(encoding='utf-8'),
            f'the repair left the key in place: {first.stdout}{first.stderr}',
        )

        second = self._run()
        self.assertEqual(0, second.returncode, second.stdout + second.stderr)

    def test_a_healthy_checkout_passes(self):
        """The doctor has to be able to say that everything holds."""
        self._make_healthy()

        result = self._run()

        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn('every invariant holds', result.stdout)

    def test_a_switch_written_as_yes_is_switched_on(self):
        """Git reads "yes", "on" and "1" as the boolean true — so the doctor does.

        A repository whose switch is written in one of those spellings is
        switched ON for git, and its per-worktree config is visible. A doctor
        that reads the raw value answers "off" and reports a checkout that
        works as broken — which is how a working checkout gets "repaired" into
        a broken one.
        """
        self._make_healthy()
        _git('config', 'extensions.worktreeConfig', 'yes', cwd=self.repo, env=self._env())

        result = self._run()

        self.assertNotIn(
            'extensions.worktreeConfig is not enabled',
            result.stdout,
            result.stdout + result.stderr,
        )
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)

    def test_a_switch_git_cannot_read_is_broken(self):
        """A switch git cannot read is not a switch that is off.

        Git refuses to start in a repository whose boolean config is broken, so
        the checkout is not usable at all — and the doctor says which value is
        broken instead of reporting the switch as off.
        """
        self._make_healthy()
        _git('config', 'extensions.worktreeConfig', 'bogus', cwd=self.repo, env=self._env())

        result = self._run()

        self.assertEqual(1, result.returncode, result.stdout + result.stderr)
        self.assertIn('extensions.worktreeConfig', result.stdout)
        self.assertIn('cannot read', result.stdout)

    def test_a_checkout_whose_tooling_serves_another_checkout_is_broken(self):
        """The gate CLI is an editable install: it serves ONE checkout.

        A gate run through another checkout's install measures that tree, and
        every finding it produces is about code nobody is working on. The
        symptom names neither the cause nor the checkout, which is why the
        doctor has to ask the tooling.
        """
        self._write_sgate(self.tmp / 'some-other-checkout')

        result = self._run()

        self.assertEqual(1, result.returncode, result.stdout + result.stderr)
        broken = [line for line in self._verdict(result.stdout) if 'gate tooling' in line]
        self.assertEqual(1, len(broken), result.stdout)
        self.assertTrue(broken[0].startswith('  BROKEN '), broken[0])
        self.assertIn(str(self.tmp / 'some-other-checkout'), broken[0])

    def test_a_checkout_without_its_own_tooling_is_broken(self):
        """A checkout that cannot run its own gates is not sound.

        The venv is named after the checkout, and the doctor says which name it
        looked for — a name nobody knows is a name nobody puts on PATH.
        """
        shutil.rmtree(self.venv)

        result = self._run()

        self.assertEqual(1, result.returncode, result.stdout + result.stderr)
        broken = [line for line in self._verdict(result.stdout) if 'gate tooling' in line]
        self.assertEqual(1, len(broken), result.stdout)
        self.assertTrue(broken[0].startswith('  BROKEN '), broken[0])
        self.assertIn('setup-local-tools.sh', broken[0])

    def test_the_tooling_of_this_checkout_is_found_by_its_own_name(self):
        """Without an override, the venv is the one named after the checkout.

        Two checkouts of the same repository can share a directory name — this
        machine has two "jellyfish" — and the name is then not the checkout.
        The doctor asks the venv of THIS checkout and compares the answer.
        """
        self._make_healthy()
        env = self._env()
        del env['SINGULARITY_TOOLS_VENV']

        result = subprocess.run(
            ['bash', str(self.script)],
            cwd=self.repo,
            capture_output=True,
            text=True,
            env=env,
        )

        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        ok = [line for line in self._verdict(result.stdout) if 'gate tooling' in line]
        self.assertEqual(1, len(ok), result.stdout)
        self.assertTrue(ok[0].startswith('  OK '), ok[0])

    def test_the_fix_writes_both_values_into_the_worktree_config_only(self):
        """Repairs land in config.worktree; shared config is not given hooksPath."""
        _git('config', 'extensions.worktreeConfig', 'true', cwd=self.repo, env=self._env())
        _git('config', 'core.bare', 'true', cwd=self.repo, env=self._env())

        result = self._run('--fix')

        self.assertEqual(1, result.returncode, result.stdout + result.stderr)
        shared = self._shared_config().read_text(encoding='utf-8')
        self.assertNotIn('hooksPath', shared, f'the repair reached the shared config: {shared}')
        self.assertEqual('true', self._config_get(self._shared_config(), 'core.bare'))
        self.assertEqual('false', self._config_get(self._worktree_config(), 'core.bare'))
        self.assertEqual('bash .githooks/pre-push', self._config_get(self._worktree_config(), 'hook.hk-pre-push.command'))

    def test_fix_refuses_unsupported_git_version(self):
        """doctor --fix must not silently install config hooks on old Git."""
        # Make hooks broken by disabling extensions.worktreeConfig and removing hook config.
        hooks_dir = self.repo / '.githooks'
        for name in ['pre-commit', 'post-checkout', 'post-merge', 'pre-push']:
            p = hooks_dir / name
            p.write_text('#!/usr/bin/env bash\nexit 0\n', encoding='utf-8')
            p.chmod(0o755)
        subprocess.run(['git', 'config', '--unset-all', 'extensions.worktreeConfig'], cwd=self.repo, capture_output=True, text=True, env=self._env())
        wt = self.repo / '.git' / 'config.worktree'
        if wt.exists():
            wt.write_text('[core]\n\tbare = false\n', encoding='utf-8')

        bin_dir = self.tmp / 'bin'
        bin_dir.mkdir(exist_ok=True)
        real_git = shutil.which('git')
        fake_git = bin_dir / 'git'
        fake_git.write_text(
            f"""#!/usr/bin/env bash
if [[ "$1" == "--version" ]]; then echo "git version 2.53.0"; exit 0; fi
exec "{real_git}" "$@"
""",
            encoding='utf-8',
        )
        fake_git.chmod(0o755)
        env = self._env()
        env['PATH'] = f"{bin_dir}{os.pathsep}{env.get('PATH','')}"

        result = subprocess.run(
            ['bash', str(self.script), '--fix'],
            cwd=self.repo,
            capture_output=True,
            text=True,
            env=env,
        )

        output = result.stdout + result.stderr
        self.assertIn('NOT repaired', output)
        self.assertIn('2.54', output)
        self.assertNotIn('repaired: worktree config hooks installed', output)

    def test_fix_refuses_missing_hook_script(self):
        """doctor --fix must not report success when hook scripts are missing."""
        hooks_dir = self.repo / '.githooks'
        for name in ['pre-commit', 'post-checkout', 'post-merge', 'pre-push']:
            p = hooks_dir / name
            p.write_text('#!/usr/bin/env bash\nexit 0\n', encoding='utf-8')
            p.chmod(0o755)
        subprocess.run(['git', 'config', '--unset-all', 'extensions.worktreeConfig'], cwd=self.repo, capture_output=True, text=True, env=self._env())
        wt = self.repo / '.git' / 'config.worktree'
        if wt.exists():
            wt.write_text('[core]\n\tbare = false\n', encoding='utf-8')
        (hooks_dir / 'pre-push').unlink()

        result = self._run('--fix')

        output = result.stdout + result.stderr
        self.assertIn('NOT repaired', output)
        self.assertIn('pre-push', output)
        self.assertNotIn('repaired: worktree config hooks installed', output)


class GitLayoutHelperTest(unittest.TestCase):
    """The layout helper: one resolution, shared by both scripts.

    The helper resolves the layout of the checkout the caller stands in
    WITHOUT Git, because a checkout that Git already considers bare answers no
    questions, and it resolves the same way from the root of a checkout and
    from any subdirectory of it.

    Three properties are held here, each on a throwaway layout in a temporary
    directory — no real repository is read, written or judged:

      - the answer does not depend on the directory the helper was sourced
        from;
      - a layout the helper does not understand is refused with a message and
        a non-zero exit, never guessed;
      - a repository Git considers bare resolves — and the resolution does not
        call Git at all.
    """

    def setUp(self) -> None:
        self.tmp = pathlib.Path(tempfile.mkdtemp(prefix='git-layout-'))
        self.addCleanup(shutil.rmtree, self.tmp, True)

        self.home = self.tmp / 'home'
        self.home.mkdir()

        self.repo = self.tmp / 'repo'
        self.repo.mkdir()
        _git('init', '-q', '-b', 'main', cwd=self.repo, env=self._env())

        self.subdir = self.repo / 'nested' / 'deeper'
        self.subdir.mkdir(parents=True)

        # A repository Git considers bare, and a worktree linked to it.
        self.bare = self.tmp / 'bare.git'
        self.bare.mkdir()
        _git('init', '-q', '--bare', cwd=self.bare, env=self._env())
        self.linked = self.tmp / 'linked'
        _git(
            'worktree', 'add', '-q', '-b', 'b1', str(self.linked),
            cwd=self.bare, env=self._env(),
        )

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

    def _resolve(self, cwd: pathlib.Path, env: dict[str, str] | None = None):
        """Source the helper in `cwd` and return what it resolved."""
        return subprocess.run(
            ['bash', '-c', RESOLVE, 'bash', str(HELPER)],
            cwd=cwd,
            capture_output=True,
            text=True,
            env=env or self._env(),
        )

    def _resolved(self, cwd: pathlib.Path) -> dict[str, str]:
        result = self._resolve(cwd)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        return dict(
            line.split('=', 1) for line in result.stdout.splitlines() if '=' in line
        )

    # ── the properties ──────────────────────────────────────────────────────

    def test_both_scripts_take_their_layout_from_this_helper(self):
        """Two resolvers means two answers, and the two can differ.

        `doctor.sh` and `setup-worktree.sh` each used to resolve the git dir,
        the common dir and the two config files on their own. The helper
        answers once; a script that resolves the layout itself is a second
        answer waiting to differ from the first.
        """
        for script in (SCRIPT, SETUP_WORKTREE):
            text = pathlib.Path(script).read_text(encoding='utf-8')
            self.assertIn(
                'git-layout.sh',
                text,
                f'{pathlib.Path(script).name} does not take its layout from the helper',
            )
            self.assertRegex(
                text,
                r'(?m)^\s*\.\s+"?\$\{?helper',
                f'{pathlib.Path(script).name} does not source the helper',
            )

    def test_the_answer_does_not_depend_on_the_directory_it_was_sourced_from(self):
        """A subdirectory is another directory, but it is the same checkout."""
        from_root = self._resolved(self.repo)
        from_subdir = self._resolved(self.subdir)

        self.assertEqual(from_root, from_subdir)
        self.assertEqual(str(self.repo.resolve()), from_root['GIT_LAYOUT_ROOT'])
        self.assertEqual(
            str((self.repo / '.git').resolve()),
            from_root['GIT_LAYOUT_GIT_DIR'],
        )
        self.assertEqual(
            str((self.repo / '.git' / 'config').resolve()),
            from_root['GIT_LAYOUT_SHARED_CONFIG'],
        )
        self.assertEqual(
            str((self.repo / '.git' / 'config.worktree').resolve()),
            from_root['GIT_LAYOUT_WORKTREE_CONFIG'],
        )

    def test_a_layout_it_does_not_understand_is_refused(self):
        """A silent wrong answer is worse than a refusal."""
        outside = self.tmp / 'outside'
        outside.mkdir()
        for parent in [outside, *outside.parents]:
            if (parent / '.git').exists():
                self.skipTest('an ancestor of the fixture is a checkout itself')

        result = self._resolve(outside)

        self.assertNotEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn('.git', result.stderr)

    def test_a_repository_git_considers_bare_resolves(self):
        """The case that makes the "without Git" approach necessary.

        `git rev-parse --show-toplevel` refuses in a bare repository, so a
        resolution that asks Git has no answer exactly where one is needed.
        """
        resolved = self._resolved(self.linked)

        self.assertEqual(str(self.linked.resolve()), resolved['GIT_LAYOUT_ROOT'])
        self.assertEqual(
            str((self.bare / 'worktrees' / 'linked').resolve()),
            resolved['GIT_LAYOUT_GIT_DIR'],
        )
        self.assertEqual(str(self.bare.resolve()), resolved['GIT_LAYOUT_COMMON_DIR'])
        self.assertEqual(
            str((self.bare / 'config').resolve()),
            resolved['GIT_LAYOUT_SHARED_CONFIG'],
        )
        self.assertEqual(
            str((self.bare / 'worktrees' / 'linked' / 'config.worktree').resolve()),
            resolved['GIT_LAYOUT_WORKTREE_CONFIG'],
        )
        self.assertEqual('false', resolved['GIT_LAYOUT_ROOT_IS_GIT_DIR'])

    def test_the_bare_repository_itself_resolves_to_its_own_git_dir(self):
        """The bare repository has no `.git` of its own: it IS the git dir."""
        resolved = self._resolved(self.bare)

        self.assertEqual(str(self.bare.resolve()), resolved['GIT_LAYOUT_ROOT'])
        self.assertEqual(str(self.bare.resolve()), resolved['GIT_LAYOUT_GIT_DIR'])
        self.assertEqual(str(self.bare.resolve()), resolved['GIT_LAYOUT_COMMON_DIR'])
        self.assertEqual('true', resolved['GIT_LAYOUT_ROOT_IS_GIT_DIR'])

    def test_the_resolution_asks_git_about_files_only(self):
        """The helper reads the FILES. Git is never asked to RESOLVE A REPOSITORY.

        The stub below records every call. It answers the ONE documented git
        call — `git config --file`, which asks a FILE a question and resolves
        no repository — with the real git, so a resolution that only asks
        about files still succeeds. Every other call is a repository-resolving
        one (`git rev-parse`, `git status`, …), and the resolution must not
        make any: a checkout that git already considers bare answers no
        questions.
        """
        real_git = shutil.which('git')
        self.assertIsNotNone(real_git, 'the tests need a git on the PATH')
        marker = self.tmp / 'git-was-called'
        stub_dir = self.tmp / 'bin'
        stub_dir.mkdir()
        stub = stub_dir / 'git'
        stub.write_text(
            '#!/usr/bin/env bash\n'
            f'echo "$*" >> "{marker}"\n'
            'if [[ "$1" == "config" && "$2" == "--file" ]]; then\n'
            f'  exec "{real_git}" "$@"\n'
            'fi\n'
            'exit 1\n',
            encoding='utf-8',
        )
        stub.chmod(0o755)
        env = self._env()
        env['PATH'] = f'{stub_dir}{os.pathsep}{env["PATH"]}'

        result = self._resolve(self.bare, env=env)

        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        calls = marker.read_text(encoding='utf-8').splitlines() if marker.exists() else []
        for call in calls:
            self.assertTrue(
                call.startswith('config --file '),
                'the resolution asked git to resolve a repository: ' + call,
            )


class DoctorShBareRepositoryTest(unittest.TestCase):
    """The bare repository ITSELF: it is not a worktree, and must stay bare.

    A `core.bare = false` written into the main entry of a bare repository
    turns that repository into a non-bare one — and nothing else in the tree
    would notice. The doctor therefore says so instead of repairing it.
    """

    def setUp(self) -> None:
        self.tmp = pathlib.Path(tempfile.mkdtemp(prefix='doctor-sh-bare-'))
        self.addCleanup(shutil.rmtree, self.tmp, True)

        self.home = self.tmp / 'home'
        self.home.mkdir()

        self.bare = self.tmp / 'bare.git'
        self.bare.mkdir()
        _git('init', '-q', '--bare', cwd=self.bare, env=self._env())

        self.script = self._install()
        self._assert_own_bare_repository()

    def _assert_own_bare_repository(self) -> None:
        """The fixture is a repository of its own, and it is the bare one.

        `assert_own_repository` from the sandbox cannot be used here: a bare
        repository has no work tree, and `--show-toplevel` refuses in it. The
        git dir is the answer instead.
        """
        result = subprocess.run(
            ['git', 'rev-parse', '--absolute-git-dir'],
            cwd=self.bare,
            env=self._env(),
            capture_output=True, text=True,
        )
        self.assertEqual(self.bare.resolve(), pathlib.Path(result.stdout.strip()).resolve())
        self.assertEqual('true', self._is_bare())

    def _is_bare(self) -> str:
        result = subprocess.run(
            ['git', 'rev-parse', '--is-bare-repository'],
            cwd=self.bare,
            env=self._env(),
            capture_output=True, text=True,
        )
        return result.stdout.strip()

    def _install(self) -> pathlib.Path:
        scripts = self.bare / 'scripts'
        scripts.mkdir(exist_ok=True)
        target = scripts / 'doctor.sh'
        target.write_text(SCRIPT.read_text(encoding='utf-8'), encoding='utf-8')
        target.chmod(0o755)
        # A bare repository's `config` is a FILE, not a directory: there is no
        # config/ to carry the layout helper in. It sits next to the script
        # instead, and GIT_LAYOUT_HELPER says so.
        helper = scripts / 'git-layout.sh'
        helper.write_text(HELPER.read_text(encoding='utf-8'), encoding='utf-8')
        return target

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
        env['GIT_LAYOUT_HELPER'] = str(self.bare / 'scripts' / 'git-layout.sh')
        return env

    def _run(self, *args: str) -> subprocess.CompletedProcess:
        return subprocess.run(
            ['bash', str(self.script), *args],
            cwd=self.bare,
            capture_output=True,
            text=True,
            env=self._env(),
        )

    def _config_get(self, config_file: pathlib.Path, key: str) -> str:
        result = subprocess.run(
            ['git', 'config', '--file', str(config_file), '--get', key],
            env=self._env(),
            capture_output=True, text=True,
        )
        return result.stdout.strip()

    def test_the_bare_repository_is_not_un_bared(self):
        result = self._run('--fix')

        self.assertEqual(
            'true',
            self._config_get(self.bare / 'config', 'core.bare'),
            'the bare repository was un-bared',
        )
        self.assertNotEqual(
            'false',
            self._config_get(self.bare / 'config.worktree', 'core.bare'),
            'the bare repository\'s main entry was given a core.bare = false',
        )
        self.assertIn('bare repository', result.stdout)


if __name__ == '__main__':
    unittest.main()
