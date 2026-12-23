"""Tests for `scripts/release/install-and-smoke.py` — the package is proved, not read.

The script installs a packaged build in a throwaway container and then proves
four things about it: the package file is really there, the install succeeds,
the launcher is where the package database says it is and can be executed, and
it reports the version the tag named. Each of those can fail in a way that
looks like a pass, so each is checked here with a fake command runner and an
injected environment — no container, no apt, no rpm.

What the tests hold:
  - a missing environment variable is a hard failure, not a default;
  - the install command goes through a shell, so the caller can write a real
    command line and not have `;`, `>` and `2>&1` reach apt as arguments;
  - the package file, the launcher listing and the executable bit are each
    checked, and each has its own message;
  - the version the launcher prints is compared against the version the tag
    named;
  - the happy path ends with the line the release log is read for.
"""

import contextlib
import importlib.util
import io
import pathlib
import subprocess
import unittest

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
SCRIPT = REPO_ROOT / 'scripts' / 'release' / 'install-and-smoke.py'

_spec = importlib.util.spec_from_file_location('install_and_smoke', SCRIPT)
assert _spec is not None and _spec.loader is not None
install_and_smoke = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(install_and_smoke)

LAUNCHER = install_and_smoke.LAUNCHER

#: An environment that satisfies every requirement.
ENV = {
    'INSTALL_CMD': 'apt-get install -y ./app.deb',
    'PKG_FORMAT': 'deb',
    'PACKAGE': '/w/app.deb',
    'EXPECT_VERSION': '0.2.1',
}

#: What the package database reports for a good package.
LISTING = '\n'.join(
    [
        '/opt/singularity-todo/',
        '/opt/singularity-todo/bin/',
        LAUNCHER,
        '/usr/share/applications/singularity-todo.desktop',
    ]
)


class FakeRunner:
    """A command runner that answers from a script and remembers the calls."""

    def __init__(
        self,
        listing=LISTING,
        version='singularity-todo 0.2.1',
        install_rc=0,
        listing_rc=0,
        version_rc=0,
    ):
        """Remember the answers.

        @param listing what the package database reports.
        @param version what the launcher prints.
        @param install_rc the exit code of the install command.
        @param listing_rc the exit code of the package database query.
        @param version_rc the exit code of the launcher.
        """
        self.listing = listing
        self.version = version
        self.install_rc = install_rc
        self.listing_rc = listing_rc
        self.version_rc = version_rc
        self.calls = []

    def __call__(self, args, cwd=None, env=None):
        """Answer one command.

        @param args the command and its arguments.
        @param cwd the directory it would run in.
        @param env the environment it would run with.
        @return the finished process.
        """
        self.calls.append(list(args))
        if args[0] == 'bash':
            return subprocess.CompletedProcess(args, self.install_rc, '', '')
        if args[0] in ('dpkg', 'rpm'):
            return subprocess.CompletedProcess(args, self.listing_rc, self.listing, '')
        if args[0] == LAUNCHER:
            return subprocess.CompletedProcess(args, self.version_rc, self.version, '')
        raise AssertionError(f'unexpected command: {args}')


def run_script(env=None, runner=None, file_exists=True, executable=True):
    """Run the script with injected seams and capture what it said.

    @param env the environment to give it.
    @param runner the command runner to give it.
    @param file_exists whether the package file is there.
    @param executable whether the launcher can be executed.
    @return the exit code, the stdout and the stderr.
    """
    out = io.StringIO()
    err = io.StringIO()
    with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
        code = install_and_smoke.main(
            ENV if env is None else env,
            FakeRunner() if runner is None else runner,
            lambda path: file_exists,
            lambda path: executable,
        )
    return code, out.getvalue(), err.getvalue()


class MissingVariableTest(unittest.TestCase):
    """A missing input is a hard failure, not a default."""

    def test_a_missing_variable_fails(self):
        for name in ENV:
            env = {key: value for key, value in ENV.items() if key != name}
            code, _, err = run_script(env=env)
            self.assertEqual(1, code)
            self.assertIn(f'::error::{name}', err)

    def test_an_empty_variable_fails(self):
        env = dict(ENV, EXPECT_VERSION='')
        code, _, err = run_script(env=env)
        self.assertEqual(1, code)
        self.assertIn('::error::EXPECT_VERSION', err)

    def test_nothing_is_run_when_a_variable_is_missing(self):
        env = {key: value for key, value in ENV.items() if key != 'PACKAGE'}
        runner = FakeRunner()
        run_script(env=env, runner=runner)
        self.assertEqual([], runner.calls)


class PackageFileTest(unittest.TestCase):
    """The artifact has to be inside the container."""

    def test_a_missing_package_is_reported(self):
        code, _, err = run_script(file_exists=False)
        self.assertEqual(1, code)
        self.assertIn(
            '::error::/w/app.deb is not inside the container; the mount or the copy failed',
            err,
        )

    def test_nothing_is_installed_when_the_package_is_missing(self):
        runner = FakeRunner()
        run_script(runner=runner, file_exists=False)
        self.assertEqual([], runner.calls)


class InstallTest(unittest.TestCase):
    """The install command runs, and runs through a shell."""

    def test_the_install_command_goes_through_a_shell(self):
        runner = FakeRunner()
        run_script(runner=runner)
        self.assertEqual(['bash', '-c', ENV['INSTALL_CMD']], runner.calls[0])

    def test_a_failed_install_is_reported(self):
        runner = FakeRunner(install_rc=100)
        code, _, err = run_script(runner=runner)
        self.assertEqual(1, code)
        self.assertIn('::error::the install command exited 100', err)

    def test_a_failed_install_stops_the_checks(self):
        runner = FakeRunner(install_rc=100)
        run_script(runner=runner)
        self.assertEqual([['bash', '-c', ENV['INSTALL_CMD']]], runner.calls)


class PackageDatabaseTest(unittest.TestCase):
    """The launcher is where the package database says it is."""

    def test_the_launcher_must_be_listed(self):
        runner = FakeRunner(listing='/opt/singularity-todo/bin/other\n')
        code, _, err = run_script(runner=runner)
        self.assertEqual(1, code)
        self.assertIn(f'::error::deb does not list {LAUNCHER}', err)

    def test_the_error_shows_where_the_package_put_its_binaries(self):
        listing = '/opt/singularity-todo/bin/other\n/opt/singularity-todo/bin/singularity\n'
        runner = FakeRunner(listing=listing)
        _, _, err = run_script(runner=runner)
        self.assertIn('/opt/singularity-todo/bin/other', err)
        self.assertIn('/opt/singularity-todo/bin/singularity', err)

    def test_an_unknown_format_is_refused(self):
        env = dict(ENV, PKG_FORMAT='snap')
        code, _, err = run_script(env=env)
        self.assertEqual(1, code)
        self.assertIn("::error::unknown PKG_FORMAT 'snap'", err)

    def test_the_rpm_is_asked_its_own_question(self):
        env = dict(ENV, PKG_FORMAT='rpm')
        runner = FakeRunner()
        run_script(env=env, runner=runner)
        self.assertIn(['rpm', '-ql', 'singularity-todo'], runner.calls)

    def test_the_deb_is_asked_its_own_question(self):
        runner = FakeRunner()
        run_script(runner=runner)
        self.assertIn(['dpkg', '-L', 'singularity-todo'], runner.calls)


class ExecutableTest(unittest.TestCase):
    """The launcher has to be executable."""

    def test_a_launcher_that_is_not_executable_is_reported(self):
        code, _, err = run_script(executable=False)
        self.assertEqual(1, code)
        self.assertIn(f'::error::{LAUNCHER} is not executable after install', err)

    def test_a_launcher_that_is_not_executable_is_never_run(self):
        runner = FakeRunner()
        run_script(runner=runner, executable=False)
        self.assertNotIn([LAUNCHER, '--version'], runner.calls)


class VersionTest(unittest.TestCase):
    """The launcher must report the version the tag named."""

    def test_a_wrong_version_is_reported(self):
        runner = FakeRunner(version='singularity-todo 0.1.0')
        code, out, err = run_script(runner=runner)
        self.assertEqual(1, code)
        self.assertIn(
            "::error::the installed launcher reports a version that is not the tag's",
            err,
        )
        self.assertIn('  tag:      0.2.1', err)
        self.assertIn('  reported: singularity-todo 0.1.0', err)

    def test_a_broken_launcher_is_reported(self):
        runner = FakeRunner(version_rc=1)
        code, _, err = run_script(runner=runner)
        self.assertEqual(1, code)
        self.assertIn(
            f'::error::{LAUNCHER} --version exited 1; '
            'the launcher or its bundled runtime is broken',
            err,
        )


class HappyPathTest(unittest.TestCase):
    """The path that has to work."""

    def test_a_good_package_passes(self):
        code, out, err = run_script()
        self.assertEqual(0, code)
        self.assertEqual('', err)
        self.assertIn('installed launcher reports: singularity-todo 0.2.1', out)
        self.assertIn('install-and-smoke OK (deb 0.2.1)', out)

    def test_the_rpm_passes_too(self):
        env = dict(ENV, PKG_FORMAT='rpm')
        code, out, _ = run_script(env=env)
        self.assertEqual(0, code)
        self.assertIn('install-and-smoke OK (rpm 0.2.1)', out)

    def test_the_checks_run_in_order(self):
        runner = FakeRunner()
        run_script(runner=runner)
        self.assertEqual(
            [
                ['bash', '-c', ENV['INSTALL_CMD']],
                ['dpkg', '-L', 'singularity-todo'],
                [LAUNCHER, '--version'],
            ],
            runner.calls,
        )


if __name__ == '__main__':
    unittest.main()
