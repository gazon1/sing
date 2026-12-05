#!/usr/bin/env python3
"""install-and-smoke.py — install a packaged Singularity build and run it.

Why this exists
---------------
#664: release.yml verified its artifacts by reading metadata only — `dpkg -f`,
`rpm -qp`, the APK's certificate. All of that reads a header. Nothing ever
installed the artifact or executed a byte of it, and both release verifications
that shipped this repository's first ever release were wrong about correct
artifacts: one read a v1 signature an APK with `minSdk 26` does not have, the
other compared a version against jpackage's own `RELEASE=1`.

This runs in a throwaway container so the check is about the package, not about
the runner. It asserts four things, in increasing order of what they prove:

  1. the package manager installs the file at all (maintainer scripts, deps,
     arch, checksum — none of which a header records);
  2. the launcher is where the package database says it is;
  3. the launcher runs and exits 0 — which starts the bundled JRE, loads the app
     classpath, and reaches `main`. A package whose jars were mis-staged dies
     here with "Could not find or load main class", a container check that reads
     only the header would call it a pass;
  4. it prints the version the tag named — which is the runtime half of the
     metadata half. The package said 0.2.1 while every jar inside reported 0.1.0
     through `-Dsingularity.version`, so an installed user was told 0.1.0
     forever and the in-app update gate compared 0.1.0 against the releases feed.

Usage (from release.yml):
  INSTALL_CMD='apt-get install -y ./app.deb' \
  PKG_FORMAT=deb PACKAGE=/w/app.deb EXPECT_VERSION=0.2.1 \
  python3 scripts/release/install-and-smoke.py

`--version` is what makes step 3 possible at all. Before it existed, the only way
to exercise a packaged desktop build was to open a window: impossible in a
container, and the app's own headless entry points (`fire-reminder`) reach the
database, so a failure there would say nothing about packaging.

Exit codes
  0 — the package installed, the launcher is where the package database says it
      is, and it reports the version the tag named.
  1 — a check failed. The reason is on stderr, prefixed with `::error::`, which
      is the GitHub Actions annotation the release workflow relies on.
"""

from __future__ import annotations

import os
import subprocess
import sys
from collections.abc import Callable, Mapping, Sequence

#: The launcher the package is expected to install, and the only path this
#: script asserts on: it is checked against the package database, never against
#: `ls /opt`, because a file can be on disk without being owned by the package.
LAUNCHER = '/opt/singularity-todo/bin/singularity-todo'

#: The package name the package database knows the package by.
PACKAGE_NAME = 'singularity-todo'

#: How a command is run: the command and its arguments in, the finished process
#: out. The seam the tests inject.
Runner = Callable[..., 'subprocess.CompletedProcess[str]']

#: How the environment is read.
Environment = Mapping[str, str]

#: The variables this script needs, and what each one has to be. A missing or
#: empty one is a hard failure — there is nothing sensible to default it to,
#: and a default that guessed would be a check nobody wrote.
REQUIRED_ENV: dict[str, str] = {
    'INSTALL_CMD': 'the command that installs the package inside the container',
    'PKG_FORMAT': 'deb or rpm',
    'PACKAGE': 'the path to the built package inside the container',
    'EXPECT_VERSION': 'the version the tag named',
}

#: How the package database is asked for its file list, per format. `rpm -ql`
#: is also what proves the rpm's own file list is intact.
LISTING_COMMAND: dict[str, list[str]] = {
    'deb': ['dpkg', '-L', PACKAGE_NAME],
    'rpm': ['rpm', '-ql', PACKAGE_NAME],
}


def run(
    args: Sequence[str],
    cwd: str | None = None,
    env: dict[str, str] | None = None,
) -> subprocess.CompletedProcess[str]:
    """Run a command and collect what it said.

    @param args the command and its arguments.
    @param cwd the directory to run it in.
    @param env the environment to run it with.
    @return the finished process.
    """
    return subprocess.run(
        list(args),
        cwd=cwd,
        env=env,
        capture_output=True,
        text=True,
        check=False,
    )


def is_file(path: str) -> bool:
    """Whether the path is a regular file.

    @param path the path to look at.
    @return True when the path is a file.
    """
    return os.path.isfile(path)


def is_executable(path: str) -> bool:
    """Whether the path can be executed.

    @param path the path to look at.
    @return True when the path is executable.
    """
    return os.access(path, os.X_OK)


def missing_variable(env: Environment) -> str | None:
    """The first required variable the environment does not carry.

    @param env the environment to read.
    @return the name of the missing variable, or None when all of them are there.
    """
    for name in REQUIRED_ENV:
        if not env.get(name):
            return name
    return None


def install_package(
    install_cmd: str,
    runner: Runner = run,
) -> subprocess.CompletedProcess[str]:
    """Install the package.

    `bash -c`, not a bare expansion of the command: word splitting would pass
    `;`, `>` and `2>&1` to apt as literal arguments — which is what an
    unquoted expansion turns them into. Quoted, the shell parses it, so the
    caller can write a real command line.

    @param install_cmd the command line to install the package.
    @param runner the command runner.
    @return the finished process.
    """
    return runner(['bash', '-c', install_cmd])


def package_listing(
    pkg_format: str,
    runner: Runner = run,
) -> tuple[list[str], str | None]:
    """The files the package database says the package owns.

    @param pkg_format the package format, deb or rpm.
    @param runner the command runner.
    @return the listed paths, and an error message when the format is unknown
        or the package database could not be read.
    """
    command = LISTING_COMMAND.get(pkg_format)
    if command is None:
        return [], f"unknown PKG_FORMAT '{pkg_format}'"
    result = runner(command)
    if result.returncode != 0:
        return [], (
            f"'{' '.join(command)}' exited {result.returncode}; "
            'the package is not in the database'
        )
    return result.stdout.splitlines(), None


def lists_launcher(listed: Sequence[str]) -> bool:
    """Whether the package database lists the launcher.

    The comparison is per line and exact: the shell version matched with
    `grep -qx`, so a line that merely contains the path does not count.

    @param listed the paths the package database reported.
    @return True when the launcher is among them.
    """
    return any(line.strip() == LAUNCHER for line in listed)


def launcher_bin_lines(listed: Sequence[str]) -> list[str]:
    """The listed paths under a `bin` directory.

    These are what the error message shows when the launcher is missing: the
    question "where did it put the executable" is the one a reader asks next.

    @param listed the paths the package database reported.
    @return the paths that look like executables.
    """
    return [line for line in listed if '/bin/' in line]


def main(
    env: Environment | None = None,
    runner: Runner = run,
    file_exists: Callable[[str], bool] = is_file,
    executable: Callable[[str], bool] = is_executable,
) -> int:
    """Install the package and prove that it runs.

    @param env the environment to read the inputs from.
    @param runner the command runner.
    @param file_exists whether a path is a file.
    @param executable whether a path can be executed.
    @return the exit code: 0 when every check passed, 1 otherwise.
    """
    env = os.environ if env is None else env

    missing = missing_variable(env)
    if missing is not None:
        print(
            f'::error::{missing} is {REQUIRED_ENV[missing]}',
            file=sys.stderr,
        )
        return 1

    install_cmd = env['INSTALL_CMD']
    pkg_format = env['PKG_FORMAT']
    package = env['PACKAGE']
    expect_version = env['EXPECT_VERSION']

    # The mount is the only thing carrying the artifact into the container, and
    # a `cp` that produced nothing leaves an empty directory that
    # `apt-get install ./app.deb` reports as "No such file" — a message about a
    # filename, not about the copy.
    if not file_exists(package):
        print(
            f'::error::{package} is not inside the container; the mount or the copy failed',
            file=sys.stderr,
        )
        return 1

    installed = install_package(install_cmd, runner)
    # The runner captures the output; the CI log should still show what the
    # install did, so it is replayed here.
    for stream in (installed.stdout, installed.stderr):
        if stream:
            print(stream, end='' if stream.endswith('\n') else '\n')
    if installed.returncode != 0:
        print(
            f'::error::the install command exited {installed.returncode}: {install_cmd}',
            file=sys.stderr,
        )
        return 1

    listed, error = package_listing(pkg_format, runner)
    if error is not None:
        print(f'::error::{error}', file=sys.stderr)
        return 1

    if not lists_launcher(listed):
        print(
            f'::error::{pkg_format} does not list {LAUNCHER}; it installs:',
            file=sys.stderr,
        )
        for line in launcher_bin_lines(listed):
            print(line, file=sys.stderr)
        return 1

    if not executable(LAUNCHER):
        print(f'::error::{LAUNCHER} is not executable after install', file=sys.stderr)
        return 1

    # Deliberately not asserted: that the launcher is on `PATH`. jpackage
    # creates no /usr/bin symlink, so nothing is on PATH and asserting it would
    # be asserting a packaging decision nobody made. The constant that does
    # reference a launcher path, `REMINDER_LAUNCHER_PATH`, is checked against a
    # real installed package by `JvmReminderSchedulerLauncherPathTest` and by
    # this script's path above.
    reported = runner([LAUNCHER, '--version'])
    if reported.stderr:
        print(
            reported.stderr,
            end='' if reported.stderr.endswith('\n') else '\n',
            file=sys.stderr,
        )
    if reported.returncode != 0:
        print(
            f'::error::{LAUNCHER} --version exited {reported.returncode}; '
            'the launcher or its bundled runtime is broken',
            file=sys.stderr,
        )
        return 1

    out = reported.stdout.rstrip('\n')
    print(f'installed launcher reports: {out}')

    if expect_version not in out:
        print(
            "::error::the installed launcher reports a version that is not the tag's",
            file=sys.stderr,
        )
        print(f'  tag:      {expect_version}', file=sys.stderr)
        print(f'  reported: {out}', file=sys.stderr)
        return 1

    print(f'install-and-smoke OK ({pkg_format} {expect_version})')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
