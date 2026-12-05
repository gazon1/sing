"""Tests for `scripts/doctor.py` — the verdicts it gives, and where it repairs.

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

What is held here:

  - the repair lands in THIS worktree's own `config.worktree`, and the shared
    config keeps no `core.hooksPath` at all;
  - the bare repository ITSELF is not un-bared — it is not a worktree of one,
    and a `core.bare = false` in its main entry turns it into a non-bare
    repository that nothing else would notice;
  - a relative hooks path that leads nowhere is reported BROKEN, and the
    report names the path relative to the repository root — because that is
    how git resolves it, and a path resolved against the current directory is
    a different path entirely;
  - the gate tooling is asked which checkout it serves, because the gate CLI
    is an editable install and serves exactly one.

The verdicts are decided against a FAKE git: the doctor takes its runner as
an argument, so a test answers for git instead of running it, and the
questions asked of git — and the files written — are the thing under test.
The two integration tests at the end run the real script against a throwaway
repository, because the destination of the repair is a fact about git
itself.
"""

import importlib.util
import json
import pathlib
import shutil
import subprocess
import sys
import tempfile
import unittest

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
SCRIPT = REPO_ROOT / 'scripts' / 'doctor.py'
HELPER = REPO_ROOT / 'scripts' / 'git_layout.py'
DECLARATION = REPO_ROOT / 'config' / 'checkout-invariants.json'


def _load(path: pathlib.Path, name: str):
    """Load a module from a path.

    @param path the file to load.
    @param name the name to give the module.
    @return the loaded module.
    """
    spec = importlib.util.spec_from_file_location(name, path)
    assert spec is not None and spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    # The module is registered before it runs: a dataclass asks
    # `sys.modules` for its own module while it is being built.
    sys.modules[name] = module
    spec.loader.exec_module(module)
    return module


doctor = _load(SCRIPT, 'doctor')
git_layout = _load(HELPER, 'git_layout')


class FakeGit:
    """A git that answers from a state the test holds, and remembers the writes.

    @param effective the values `git config --get` reads.
    @param files the values `git config --file` reads, keyed by file.
    @param bare the answer of `git rev-parse --is-bare-repository`.
    @param remote the answer of `git remote get-url origin`.
    @param branch the answer of `git rev-parse --abbrev-ref HEAD`.
    @param upstream the answer of `git rev-parse --abbrev-ref --symbolic-full-name @{upstream}`.
    @param worktrees the lines `git worktree list` prints.
    @param whereami the answer of `sgate whereami`.
    """

    def __init__(
        self,
        effective=None,
        files=None,
        bare='false',
        remote='git@example.invalid:owner/repo.git',
        branch='main',
        upstream='origin/main',
        worktrees=('/checkout',),
        whereami='',
    ):
        """Hold the state this git answers from.

        @param effective the values `git config --get` reads.
        @param files the values `git config --file` reads, keyed by file.
        @param bare the answer of `git rev-parse --is-bare-repository`.
        @param remote the answer of `git remote get-url origin`.
        @param branch the answer of `git rev-parse --abbrev-ref HEAD`.
        @param upstream the answer of `git rev-parse --abbrev-ref --symbolic-full-name @{upstream}`.
        @param worktrees the lines `git worktree list` prints.
        @param whereami the answer of `sgate whereami`.
        """
        self.effective = dict(effective or {})
        self.files = {path: dict(values) for path, values in (files or {}).items()}
        self.bare = bare
        self.remote = remote
        self.branch = branch
        self.upstream = upstream
        self.worktrees = list(worktrees)
        self.whereami = whereami
        self.calls = []
        self.writes = []

    def __call__(self, args, cwd=None):
        """Answer one command.

        @param args the command and its arguments.
        @param cwd the directory it would run in.
        @return the finished process.
        """
        args = list(args)
        self.calls.append(args)

        if args[0] == 'git' and args[1] == 'config':
            return self._config(args)
        if args[0] == 'git' and args[1] == 'rev-parse':
            return self._rev_parse(args)
        if args[0] == 'git' and args[1] == 'remote':
            return self._done(args, self.remote + '\n' if self.remote else '')
        if args[0] == 'git' and args[1] == 'worktree':
            return self._done(args, '\n'.join(self.worktrees) + '\n')
        if args[0].endswith('sgate'):
            return self._done(args, self.whereami + '\n' if self.whereami else '')
        return self._done(args, '')

    def _config(self, args):
        """Answer a `git config` call.

        @param args the command and its arguments.
        @return the finished process.
        """
        if '--get' in args:
            key = args[-1]
            if '--file' in args:
                config_file = args[args.index('--file') + 1]
                value = self.files.get(config_file, {}).get(key, '')
            else:
                value = self.effective.get(key, '')
            return self._done(args, value + '\n' if value else '')
        config_file = args[args.index('--file') + 1]
        key = args[-2]
        value = args[-1]
        self.files.setdefault(config_file, {})[key] = value
        self.writes.append((config_file, key, value))
        return self._done(args, '')

    def _rev_parse(self, args):
        """Answer a `git rev-parse` call.

        @param args the command and its arguments.
        @return the finished process.
        """
        if '--is-bare-repository' in args:
            return self._done(args, self.bare + '\n')
        if '--symbolic-full-name' in args:
            return self._done(args, self.upstream + '\n' if self.upstream else '')
        return self._done(args, self.branch + '\n' if self.branch else '')

    @staticmethod
    def _done(args, stdout: str) -> 'subprocess.CompletedProcess[str]':
        """A finished process that succeeded.

        @param args the command and its arguments.
        @param stdout what it printed.
        @return the finished process.
        """
        return subprocess.CompletedProcess(args, 0, stdout, '')


class DoctorTestCase(unittest.TestCase):
    """A checkout the doctor can judge: the files it looks at, and nothing else."""

    def setUp(self) -> None:
        self.tmp = pathlib.Path(tempfile.mkdtemp(prefix='doctor-'))
        self.addCleanup(shutil.rmtree, self.tmp, True)

        self.repo = self.tmp / 'checkout'
        self.repo.mkdir()

        # The hooks the doctor is expected to point at.
        hooks = self.repo / '.githooks'
        hooks.mkdir()
        pre_push = hooks / 'pre-push'
        pre_push.write_text('#!/usr/bin/env bash\nexit 0\n', encoding='utf-8')
        pre_push.chmod(0o755)

        # The private Gradle home the doctor asks about.
        wrapper = self.repo / 'gw'
        wrapper.write_text('#!/usr/bin/env bash\nexit 0\n', encoding='utf-8')
        wrapper.chmod(0o755)

        # The declaration the doctor and the gate both read.
        config = self.repo / 'config'
        config.mkdir()
        (config / 'checkout-invariants.json').write_text(
            DECLARATION.read_text(encoding='utf-8'), encoding='utf-8',
        )

        self.git_dir = self.repo / '.git'
        self.git_dir.mkdir()
        self.shared_config = self.git_dir / 'config'
        self.worktree_config = self.git_dir / 'config.worktree'
        self.shared_config.write_text('', encoding='utf-8')
        self.worktree_config.write_text('', encoding='utf-8')

        # The gate tooling of THIS checkout: a venv named after it, whose
        # `sgate` answers `whereami` with this checkout's own path.
        self.venv = self.tmp / 'venvs' / 'singularity-todo-checkout'
        self.venv_bin = self.venv / 'bin'
        self.venv_bin.mkdir(parents=True)
        self.sgate = self.venv_bin / 'sgate'
        self.sgate.write_text('#!/usr/bin/env bash\nexit 0\n', encoding='utf-8')
        self.sgate.chmod(0o755)

        # The bare repository ITSELF: the directory IS the git dir, and its
        # `config` is a FILE — a directory of that name would be the
        # declaration folder, not the shared config.
        self.bare = self.tmp / 'bare.git'
        self.bare.mkdir()
        self.bare_shared_config = self.bare / 'config'
        self.bare_shared_config.write_text('', encoding='utf-8')
        self.bare_worktree_config = self.bare / 'config.worktree'
        self.bare_worktree_config.write_text('', encoding='utf-8')

        self.env = {
            'HOME': str(self.tmp),
            'PATH': str(self.venv_bin),
            'SINGULARITY_TOOLS_VENV': str(self.venv),
        }

    def layout(self, root_is_git_dir: bool = False):
        """The layout of the fixture checkout.

        @param root_is_git_dir whether the root IS the git dir — the bare
            repository's own main entry.
        @return the layout.
        """
        if not root_is_git_dir:
            return git_layout.GitLayout(
                root=self.repo,
                git_dir=self.git_dir,
                common_dir=self.git_dir,
                shared_config=self.shared_config,
                worktree_config=self.worktree_config,
                main_root=self.tmp,
                canonical_roots=(self.repo,),
                root_is_git_dir=False,
            )
        return git_layout.GitLayout(
            root=self.bare,
            git_dir=self.bare,
            common_dir=self.bare,
            shared_config=self.bare_shared_config,
            worktree_config=self.bare_worktree_config,
            main_root=self.tmp,
            canonical_roots=(self.bare,),
            root_is_git_dir=True,
        )

    def make_doctor(self, git: FakeGit, fix: bool = False, root_is_git_dir: bool = False):
        """The doctor over the fixture.

        @param git the git it asks.
        @param fix whether it repairs.
        @param root_is_git_dir whether the checkout IS the bare repository.
        @return the doctor.
        """
        return doctor.Doctor(
            layout=self.layout(root_is_git_dir=root_is_git_dir),
            runner=git,
            env=self.env,
            out=lambda line: self.lines.append(line),
            fix=fix,
            script_root=self.repo,
        )

    def run_doctor(self, git: FakeGit, fix: bool = False, root_is_git_dir: bool = False) -> int:
        """Run the doctor over the fixture and collect its report.

        @param git the git it asks.
        @param fix whether it repairs.
        @param root_is_git_dir whether the checkout IS the bare repository.
        @return the exit code.
        """
        self.lines = []
        return self.make_doctor(git, fix=fix, root_is_git_dir=root_is_git_dir).run()

    def verdicts(self) -> list[str]:
        """The verdict lines — the `OK` and `BROKEN` ones."""
        return [
            line for line in self.lines
            if line.startswith('  OK ') or line.startswith('  BROKEN ')
        ]

    def broken(self, subject: str) -> list[str]:
        """The broken verdict lines about one subject.

        @param subject the invariant to look for.
        @return the lines.
        """
        return [line for line in self.verdicts() if subject in line]

    def healthy_git(self, **kwargs) -> FakeGit:
        """A git that answers as a checkout holding every invariant.

        @param kwargs what to change about it.
        @return the git.
        """
        state = {
            'effective': {
                'core.hooksPath': '.githooks',
                'core.sshCommand': 'ssh -o ServerAliveInterval=30',
            },
            'files': {
                str(self.shared_config): {'extensions.worktreeConfig': 'true'},
            },
            'whereami': str(self.repo),
        }
        state.update(kwargs)
        return FakeGit(**state)


class VerdictTest(DoctorTestCase):
    """The doctor has to be able to say that everything holds — and that it does not."""

    def test_a_healthy_checkout_passes(self):
        """The doctor has to be able to say that everything holds."""
        git = self.healthy_git()

        code = self.run_doctor(git)

        self.assertEqual(0, code, '\n'.join(self.lines))
        self.assertIn('checkout doctor: every invariant holds', self.lines)

    def test_a_lost_hooks_path_is_broken(self):
        """Git runs NO hooks without it, and the silence reads as a green push."""
        git = self.healthy_git(effective={})

        code = self.run_doctor(git)

        self.assertEqual(1, code, '\n'.join(self.lines))
        broken = self.broken('core.hooksPath')
        self.assertEqual(1, len(broken), '\n'.join(self.lines))
        self.assertIn('not set', broken[0])

    def test_a_hooks_path_that_leads_nowhere_is_broken(self):
        """Git resolves a relative path against the top level — not the CWD."""
        git = self.healthy_git(effective={'core.hooksPath': 'nowhere-hooks'})

        code = self.run_doctor(git)

        self.assertEqual(1, code, '\n'.join(self.lines))
        broken = self.broken('core.hooksPath')
        self.assertEqual(1, len(broken), '\n'.join(self.lines))
        self.assertIn('nowhere-hooks', broken[0])
        # The path is named as it is configured — relative to the root — and
        # not resolved against the directory the doctor ran in.
        self.assertNotIn(str(self.tmp / 'nested'), broken[0])

    def test_an_absolute_hooks_path_is_broken(self):
        """An absolute path is right in exactly one checkout."""
        git = self.healthy_git(effective={'core.hooksPath': str(self.repo / '.githooks')})

        code = self.run_doctor(git)

        self.assertEqual(1, code, '\n'.join(self.lines))
        broken = self.broken('core.hooksPath')
        self.assertEqual(1, len(broken), '\n'.join(self.lines))
        self.assertIn('.githooks', broken[0])

    def test_a_ssh_command_without_the_keepalive_is_broken(self):
        """The push dies with 141 after the hook already said the tree was clean."""
        git = self.healthy_git(
            effective={
                'core.hooksPath': '.githooks',
                'core.sshCommand': 'ssh -i /home/me/.ssh/id_ed25519',
            },
        )

        code = self.run_doctor(git)

        self.assertEqual(1, code, '\n'.join(self.lines))
        broken = self.broken('core.sshCommand')
        self.assertEqual(1, len(broken), '\n'.join(self.lines))
        self.assertIn('keepalive', broken[0])

    def test_a_missing_remote_is_broken(self):
        """Pushes have nowhere to go."""
        git = self.healthy_git(remote='')

        code = self.run_doctor(git)

        self.assertEqual(1, code, '\n'.join(self.lines))
        broken = self.broken('remote origin')
        self.assertEqual(1, len(broken), '\n'.join(self.lines))
        self.assertIn('not configured', broken[0])

    def test_a_missing_gradle_wrapper_is_broken(self):
        """One worktree's `./gradlew --stop` kills another's daemons."""
        (self.repo / 'gw').unlink()
        git = self.healthy_git()

        code = self.run_doctor(git)

        self.assertEqual(1, code, '\n'.join(self.lines))
        broken = self.broken('private Gradle home')
        self.assertEqual(1, len(broken), '\n'.join(self.lines))
        self.assertIn('not executable', broken[0])

    def test_the_tooling_that_serves_another_checkout_is_broken(self):
        """The gate CLI is an editable install: it serves ONE checkout.

        A gate run through another checkout's install measures that tree, and
        every finding it produces is about code nobody is working on. The
        symptom names neither the cause nor the checkout, which is why the
        doctor has to ask the tooling.
        """
        other = self.tmp / 'some-other-checkout'
        other.mkdir()
        git = self.healthy_git(whereami=str(other))

        code = self.run_doctor(git)

        self.assertEqual(1, code, '\n'.join(self.lines))
        broken = self.broken('gate tooling')
        self.assertEqual(1, len(broken), '\n'.join(self.lines))
        self.assertIn(str(other), broken[0])

    def test_a_checkout_without_its_own_tooling_is_broken(self):
        """A checkout that cannot run its own gates is not sound.

        The venv is named after the checkout, and the doctor says which name it
        looked for — a name nobody knows is a name nobody puts on PATH.
        """
        shutil.rmtree(self.venv)
        git = self.healthy_git(whereami=str(self.repo))

        code = self.run_doctor(git)

        self.assertEqual(1, code, '\n'.join(self.lines))
        broken = self.broken('gate tooling')
        self.assertEqual(1, len(broken), '\n'.join(self.lines))
        self.assertIn('setup-local-tools.py', broken[0])

    def test_the_tooling_of_this_checkout_is_found_by_its_own_name(self):
        """Without an override, the venv is the one named after the checkout.

        Two checkouts of the same repository can share a directory name — this
        machine has two "jellyfish" — and the name is then not the checkout.
        The doctor asks the venv of THIS checkout and compares the answer.
        """
        del self.env['SINGULARITY_TOOLS_VENV']
        self.env['HOME'] = str(self.tmp)
        named = self.tmp / '.venvs' / 'singularity-todo-checkout'
        named_bin = named / 'bin'
        named_bin.mkdir(parents=True)
        sgate = named_bin / 'sgate'
        sgate.write_text('#!/usr/bin/env bash\nexit 0\n', encoding='utf-8')
        sgate.chmod(0o755)
        git = self.healthy_git(whereami=str(self.repo))

        code = self.run_doctor(git)

        self.assertEqual(0, code, '\n'.join(self.lines))
        ok = [line for line in self.verdicts() if 'gate tooling' in line]
        self.assertEqual(1, len(ok), '\n'.join(self.lines))
        self.assertTrue(ok[0].startswith('  OK '), ok[0])


class RepairTest(DoctorTestCase):
    """The repairs, and the one place they may land."""

    def test_the_repair_lands_in_this_worktree_and_not_in_the_shared_config(self):
        """The defect: a plain `git config` lands in the config of every worktree."""
        git = self.healthy_git(effective={})

        code = self.run_doctor(git, fix=True)

        self.assertEqual(1, code, '\n'.join(self.lines))
        self.assertEqual(
            [(str(self.worktree_config), 'core.hooksPath', '.githooks')],
            git.writes,
            'the repair did not land in this worktree\'s own config, and only there',
        )

    def test_the_bare_flag_is_never_written_into_the_shared_config(self):
        """ADR: a `core.bare = false` in the shared config un-bares every worktree."""
        git = self.healthy_git(effective={'core.bare': 'true'}, bare='true')

        code = self.run_doctor(git, fix=True)

        self.assertEqual(1, code, '\n'.join(self.lines))
        self.assertIn(
            (str(self.worktree_config), 'core.bare', 'false'),
            git.writes,
        )
        for config_file, _, _ in git.writes:
            self.assertNotEqual(
                str(self.shared_config),
                config_file,
                'the shared config was written to',
            )

    def test_a_broken_hooks_path_is_not_repaired_when_nothing_is_there(self):
        """A repair that points at nothing is not a repair."""
        shutil.rmtree(self.repo / '.githooks')
        git = self.healthy_git(effective={'core.hooksPath': 'nowhere-hooks'})

        code = self.run_doctor(git, fix=True)

        self.assertEqual(1, code, '\n'.join(self.lines))
        self.assertEqual([], git.writes, 'the doctor pointed the hooks at nothing')
        self.assertTrue(
            any('NOT fixed' in line for line in self.lines),
            '\n'.join(self.lines),
        )

    def test_the_bare_repository_itself_is_not_un_bared(self):
        """A `core.bare = false` in its main entry turns it into a non-bare one.

        The bare repository is not a worktree of itself, and nothing else in
        the tree would notice the change. The doctor says so instead.
        """
        git = self.healthy_git(
            effective={'core.bare': 'true'},
            bare='true',
            files={
                str(self.shared_config): {'extensions.worktreeConfig': 'true'},
                str(self.bare_shared_config): {'core.bare': 'true'},
            },
        )

        code = self.run_doctor(git, fix=True, root_is_git_dir=True)

        self.assertEqual(1, code, '\n'.join(self.lines))
        self.assertEqual([], git.writes, 'the bare repository was un-bared')
        self.assertTrue(
            any('bare repository ITSELF' in line for line in self.lines),
            '\n'.join(self.lines),
        )

    def test_an_inert_worktree_config_is_said_so(self):
        """A repair written into an inert file is not a repair."""
        git = self.healthy_git(effective={}, files={})

        code = self.run_doctor(git, fix=True)

        self.assertEqual(1, code, '\n'.join(self.lines))
        self.assertTrue(
            any('extensions.worktreeConfig is off' in line for line in self.lines),
            '\n'.join(self.lines),
        )

    def test_without_fix_the_doctor_says_what_to_run(self):
        """The doctor names the command that repairs — in the new spelling."""
        git = self.healthy_git(effective={})

        code = self.run_doctor(git)

        self.assertEqual(1, code, '\n'.join(self.lines))
        self.assertTrue(
            any("scripts/doctor.py --fix" in line for line in self.lines),
            '\n'.join(self.lines),
        )


class LayoutTest(DoctorTestCase):
    """The layout comes from the helper, and the helper's refusal is a verdict."""

    def test_the_layout_comes_from_the_helper_and_not_from_an_eval(self):
        """One resolver means one answer.

        `doctor.py` and `setup-worktree.py` each used to resolve the git dir,
        the common dir and the two config files on their own. The helper
        answers once; a script that resolves the layout itself is a second
        answer waiting to differ from the first.
        """
        source = SCRIPT.read_text(encoding='utf-8')
        self.assertIn('git_layout', source)
        self.assertNotIn('eval(', source)

    def test_a_checkout_that_cannot_be_resolved_is_reported_as_broken(self):
        """The helper's refusal is the broken invariant the doctor reports."""
        lines: list[str] = []

        code = doctor.report_no_repository(lines.append)

        self.assertEqual(1, code)
        self.assertTrue(
            any('no git repository here' in line for line in lines),
            '\n'.join(lines),
        )


class CommandLineTest(unittest.TestCase):
    """The flags, and the exit codes they carry."""

    def test_an_unknown_argument_is_refused(self):
        """A typo must not be read as a flag."""
        code = doctor.main(['--repair'])

        self.assertEqual(2, code)

    def test_help_is_printed_and_succeeds(self):
        """`--help` is a question, not a repair."""
        code = doctor.main(['--help'])

        self.assertEqual(0, code)


class IntegrationTest(unittest.TestCase):
    """The real script against a throwaway repository.

    The destination of the repair is a fact about git itself: a `git config
    --file` writes exactly the file it is given. These two tests run the real
    thing, in a repository of their own, and look at the files.
    """

    def setUp(self) -> None:
        self.tmp = pathlib.Path(tempfile.mkdtemp(prefix='doctor-real-'))
        self.addCleanup(shutil.rmtree, self.tmp, True)

        self.home = self.tmp / 'home'
        self.home.mkdir()

        self.repo = self.tmp / 'repo'
        self.repo.mkdir()
        subprocess.run(
            ['git', 'init', '-q', '-b', 'main', str(self.repo)],
            check=True,
            capture_output=True,
        )

        hooks = self.repo / '.githooks'
        hooks.mkdir()
        pre_push = hooks / 'pre-push'
        pre_push.write_text('#!/usr/bin/env bash\nexit 0\n', encoding='utf-8')
        pre_push.chmod(0o755)

        wrapper = self.repo / 'gw'
        wrapper.write_text('#!/usr/bin/env bash\nexit 0\n', encoding='utf-8')
        wrapper.chmod(0o755)

        config = self.repo / 'config'
        config.mkdir()
        (config / 'checkout-invariants.json').write_text(
            DECLARATION.read_text(encoding='utf-8'), encoding='utf-8',
        )

        subprocess.run(
            ['git', 'remote', 'add', 'origin', str(self.tmp / 'remote.git')],
            cwd=self.repo, check=True, capture_output=True,
        )

        # The gate tooling of THIS checkout.
        self.venv = self.home / '.venvs' / 'singularity-todo-repo'
        self.venv_bin = self.venv / 'bin'
        self.venv_bin.mkdir(parents=True)
        sgate = self.venv_bin / 'sgate'
        sgate.write_text(
            '#!/usr/bin/env bash\nprintf "%s\\n" "' + str(self.repo) + '"\n',
            encoding='utf-8',
        )
        sgate.chmod(0o755)

        self.script = self._install()

    def _install(self) -> pathlib.Path:
        """Put the doctor into the fixture, the way a checkout carries it.

        The layout helper comes with it: the doctor reads the layout of a
        checkout from the helper, and a checkout that does not carry the
        helper cannot be judged.
        """
        scripts = self.repo / 'scripts'
        scripts.mkdir(exist_ok=True)
        target = scripts / 'doctor.py'
        target.write_text(SCRIPT.read_text(encoding='utf-8'), encoding='utf-8')
        target.chmod(0o755)
        helper = scripts / 'git_layout.py'
        helper.write_text(HELPER.read_text(encoding='utf-8'), encoding='utf-8')
        return target

    def _env(self) -> dict[str, str]:
        """The fixture's own environment: git cannot reach past its own tree.

        The variables git exports to a hook are removed — a fixture that
        inherits `GIT_DIR` writes its configuration into the repository the
        hook is about — and the upward walk stops at the fixture's own
        directory. HOME and the global git config point inside the temporary
        directory, so nothing of the developer's own configuration is read,
        and nothing of it is written.
        """
        env = {
            'HOME': str(self.home),
            'PATH': f'{self.venv_bin}:/usr/bin:/bin',
            'GIT_CONFIG_GLOBAL': str(self.home / '.gitconfig'),
            'GIT_CONFIG_NOSYSTEM': '1',
            'GIT_CEILING_DIRECTORIES': str(self.tmp),
            'SINGULARITY_TOOLS_VENV': str(self.venv),
        }
        for name in ('GIT_DIR', 'GIT_WORK_TREE', 'GIT_COMMON_DIR', 'GIT_INDEX_FILE'):
            env.pop(name, None)
        return env

    def _run(self, *args: str, cwd: pathlib.Path | None = None) -> 'subprocess.CompletedProcess[str]':
        return subprocess.run(
            [sys.executable, str(self.script), *args],
            cwd=cwd or self.repo,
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

    def test_the_repair_lands_in_the_worktree_config_and_not_in_the_shared_one(self):
        """The defect this script exists to prevent, against a real git."""
        subprocess.run(
            ['git', 'config', 'extensions.worktreeConfig', 'true'],
            cwd=self.repo, check=True, capture_output=True,
        )

        result = self._run('--fix')

        self.assertEqual(1, result.returncode, result.stdout + result.stderr)
        shared = self.repo / '.git' / 'config'
        self.assertNotIn('hooksPath', shared.read_text(encoding='utf-8'))
        self.assertEqual(
            '.githooks',
            self._config_get(self.repo / '.git' / 'config.worktree', 'core.hooksPath'),
        )

    def test_the_verdict_does_not_depend_on_the_directory_the_doctor_started_in(self):
        """A subdirectory is another directory, but it is the same checkout."""
        nested = self.repo / 'nested' / 'deeper'
        nested.mkdir(parents=True)

        from_root = self._run()
        from_subdir = self._run(cwd=nested)

        self.assertEqual(from_root.returncode, from_subdir.returncode)
        self.assertEqual(from_root.stdout, from_subdir.stdout)


if __name__ == '__main__':
    unittest.main()
