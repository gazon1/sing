#!/usr/bin/env python3
"""gradle-stop-all.py — stop the Gradle daemons of every worktree.

WHY

Each worktree has its own GRADLE_USER_HOME and therefore its own daemon
registry (ADR 2026-10-04-gradle-daemon-isolation). That isolation is the
point — but it also means there is no single command that stops all of them:
`<wt>/gradlew --stop` only ever reaches that worktree's own registry.

With 33 worktrees and a 3 GB daemon each, the daemons of worktrees nobody is
working in are the largest single consumer of the machine's memory. Their
idle timeout is what eventually reclaims them — this script does it now
instead of in three hours.

NO NETWORK

The daemon's Gradle version is taken from the directory name
`daemon/<version>/`, and the client binary is the one already downloaded in
`wrapper/dists/`. The wrapper script is deliberately NOT used: it would try to
resolve and download the distribution the branch's wrapper points at, and
"stop the daemons" must not be an operation that downloads a Gradle.

If a version's distribution is not on disk, that version is skipped with a
warning — the daemon it belongs to cannot be stopped by this script, and
pretending otherwise would be a lie the caller acts on.

THE SHARED ~/.gradle IS NEVER TOUCHED

It is not one of the worktree homes, and it is not in the list this script
walks. A daemon there belongs to whoever ran a bare `./gradlew` (the
pre-commit hook used to do exactly that); stopping it would kill a build
somebody else is running.

USAGE

  scripts/gradle-stop-all.py            # stop them
  scripts/gradle-stop-all.py --dry-run  # list what would be stopped
  scripts/gradle-stop-all.py --force    # do not ask for confirmation
"""

from __future__ import annotations

import os
import pathlib
import subprocess
import sys
import time
from collections.abc import Callable

# The sgate package lives in this checkout's own `scripts/src`, and the answer
# this script takes from it — the list of the variables git exports to a hook —
# is about this checkout. The bootstrap puts that root on the path before the
# import, the way every script that imports the package does.
_scripts_src = str(pathlib.Path(__file__).resolve().parent / "src")
if _scripts_src not in sys.path:
    sys.path.insert(0, _scripts_src)

from sgate.gatekit.gitenv import tree_env  # noqa: E402

#: Where the process information lives. Injectable so that a test can point
#: the reader at a tree of fake processes instead of the machine's own.
DEFAULT_PROC_ROOT = pathlib.Path("/proc")

#: The processes that hold the memory of a build.
DAEMON_PATTERNS = ("GradleDaemon", "KotlinCompileDaemon")

#: The answers that mean "yes".
CONFIRMATIONS = ("y", "Y", "yes", "YES")


class HelpRequested(Exception):
    """The caller asked for the usage text."""


class UsageError(Exception):
    """The caller said something the script does not understand."""


class Registry:
    """One daemon registry: a private Gradle home and the version in it."""

    def __init__(self, home: str, version: str, binary: str) -> None:
        """@param home: the private Gradle home. @param version: the Gradle version.
        @param binary: the client binary already downloaded in that home."""
        self.home = home
        self.version = version
        self.binary = binary

    def __repr__(self) -> str:  # pragma: no cover — a debugging aid
        return f"<Registry {self.home} Gradle {self.version}>"


def parse_args(argv: list[str]) -> tuple[bool, bool]:
    """The flags the caller gave.

    @param argv: the command line arguments.
    @return: whether the run is a dry run, and whether it skips the question.
    @raise HelpRequested: the caller asked for the usage text.
    @raise UsageError: the caller said something the script does not understand.
    """
    dry_run = False
    force = False
    for arg in argv:
        if arg == "--dry-run":
            dry_run = True
        elif arg == "--force":
            force = True
        elif arg in ("-h", "--help"):
            raise HelpRequested()
        else:
            raise UsageError(f"gradle-stop-all: unknown argument '{arg}' (try --dry-run, --force)")
    return dry_run, force


def print_help() -> None:
    """Print the usage text — the header of this file."""
    text = (__doc__ or "").strip()
    print(text)


def git_worktree_list(root: pathlib.Path) -> str:
    """The worktrees this repository knows about.

    @param root: the root of the checkout the worktrees belong to.
    @return: the `git worktree list --porcelain` output.
    """
    result = subprocess.run(
        ["git", "worktree", "list", "--porcelain"],
        cwd=str(root),
        capture_output=True,
        text=True,
        check=False,
        env=tree_env(),
    )
    return result.stdout if result.returncode == 0 else ""


def worktree_paths(output: str) -> list[str]:
    """The worktree paths out of a `git worktree list --porcelain` report.

    @param output: the report.
    @return: the path of every worktree, in the order git lists them.
    """
    paths = []
    for line in output.splitlines():
        if line.startswith("worktree "):
            paths.append(line[len("worktree ") :].strip())
    return paths


def worktree_homes(root: pathlib.Path, paths: list[str]) -> list[str]:
    """Every worktree's private home, plus this checkout's own if it is not
    already one of them (the main checkout has one too).

    @param root: the root of this checkout.
    @param paths: the worktree paths.
    @return: the private Gradle homes.
    """
    homes = []
    for path in paths:
        home = pathlib.Path(path) / ".gradle-user-home"
        if home.is_dir():
            homes.append(str(home))
    own = root / ".gradle-user-home"
    if own.is_dir():
        homes.append(str(own))
    return homes


def find_client_binary(home: str, version: str) -> str:
    """The client binary already downloaded in a home — never the wrapper.

    @param home: the private Gradle home.
    @param version: the Gradle version.
    @return: the path of the client binary, or an empty string when the
        distribution is not on disk.
    """
    dists = pathlib.Path(home) / "wrapper" / "dists" / f"gradle-{version}-bin"
    matches = sorted(dists.glob(f"*/gradle-{version}/bin/gradle"))
    return str(matches[0]) if matches else ""


def build_plan(
    homes: list[str],
    warn: Callable[[str], None],
) -> list[Registry]:
    """The daemon registries that can be stopped.

    @param homes: the private Gradle homes.
    @param warn: where the warnings about a missing distribution go.
    @return: one entry per daemon registry that has a client binary on disk.
    """
    plan: list[Registry] = []
    for home in homes:
        daemon_dir = pathlib.Path(home) / "daemon"
        if not daemon_dir.is_dir():
            continue
        for version_dir in sorted(daemon_dir.glob("*/")):
            if not version_dir.is_dir() or version_dir.name.startswith("."):
                continue
            version = version_dir.name
            binary = find_client_binary(home, version)
            if not binary:
                warn(
                    f"gradle-stop-all: Gradle {version} is not downloaded in {home} "
                    f"— skipping it (no download is attempted)"
                )
                continue
            plan.append(Registry(home, version, binary))
    return plan


def vm_rss_kb(proc_root: pathlib.Path, pid: str) -> int:
    """The resident memory of a process, in kB.

    @param proc_root: the directory the process information lives in.
    @param pid: the process id, as a directory name under `proc_root`.
    @return: the resident memory in kB, or 0 when it cannot be read.
    """
    try:
        text = (proc_root / pid / "status").read_text(encoding="utf-8", errors="replace")
    except OSError:
        return 0
    for line in text.splitlines():
        if not line.startswith("VmRSS:"):
            continue
        fields = line.split()
        if len(fields) < 2:
            return 0
        try:
            return int(fields[1])
        except ValueError:
            return 0
    return 0


def rss_of_jvms(proc_root: pathlib.Path) -> int:
    """RSS of every JVM that looks like a Gradle or Kotlin daemon, in MiB.

    A before/after pair is the only measurement that says what the script did.

    @param proc_root: the directory the process information lives in.
    @return: the resident memory in MiB.
    """
    total = 0
    for pid_dir in sorted(proc_root.glob("[0-9]*")):
        try:
            raw = (pid_dir / "cmdline").read_bytes()
        except OSError:
            continue
        joined = raw.replace(b"\0", b" ").decode("utf-8", errors="replace")
        if not any(pattern in joined for pattern in DAEMON_PATTERNS):
            continue
        total += vm_rss_kb(proc_root, pid_dir.name)
    return total // 1024


def default_stop_runner(binary: str, env: dict[str, str]) -> int:
    """Stop one registry with the client binary already on disk.

    @param binary: the client binary.
    @param env: the environment the client runs in.
    @return: the exit code of the client.
    """
    try:
        completed = subprocess.run(
            [binary, "--stop"],
            env=env,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            check=False,
        )
    except OSError:
        return 1
    return completed.returncode


def confirm() -> str | None:
    """Ask whether the daemons may be stopped.

    @return: the answer, or None when there is no answer at all (the caller
        closed the input).
    """
    sys.stderr.write("Stop these daemons? [y/N] ")
    sys.stderr.flush()
    line = sys.stdin.readline()
    if line == "":
        return None
    return line.rstrip("\n").strip(" \t")


def main(
    argv: list[str] | None = None,
    git_runner: Callable[[pathlib.Path], str] = git_worktree_list,
    runner: Callable[[str, dict[str, str]], int] = default_stop_runner,
    proc_root: pathlib.Path = DEFAULT_PROC_ROOT,
    sleep: Callable[[float], None] = time.sleep,
    root: pathlib.Path | None = None,
) -> int:
    """Stop the Gradle daemons of every worktree.

    @param argv: the command line arguments.
    @param git_runner: how the worktrees are looked up.
    @param runner: how a daemon registry is stopped.
    @param proc_root: the directory the process information lives in.
    @param sleep: how the script waits.
    @param root: the root of this checkout; the worktree homes hang off it.
    @return: 0 on success, 1 when a registry could not be stopped, 2 for an
        argument the script does not understand.
    """
    args = list(sys.argv[1:] if argv is None else argv)
    try:
        dry_run, force = parse_args(args)
    except HelpRequested:
        print_help()
        return 0
    except UsageError as error:
        print(str(error), file=sys.stderr)
        return 2

    checkout = root if root is not None else pathlib.Path(__file__).resolve().parent.parent
    homes = worktree_homes(checkout, worktree_paths(git_runner(checkout)))
    plan = build_plan(homes, lambda message: print(message, file=sys.stderr))

    if not plan:
        print("gradle-stop-all: no worktree daemon registry found — nothing to stop")
        return 0

    print(f"gradle-stop-all: {len(plan)} daemon registr(ies) found")
    before = rss_of_jvms(proc_root)
    for entry in plan:
        print(f"  {entry.home} (Gradle {entry.version})")

    if dry_run:
        print("gradle-stop-all: dry run — nothing was stopped")
        return 0

    if not force:
        reply = confirm()
        if reply is None:
            # There was no answer to read: the caller closed the input.
            return 1
        if reply not in CONFIRMATIONS:
            print("gradle-stop-all: cancelled")
            return 0

    failed = 0
    for entry in plan:
        # GRADLE_USER_HOME points the client at THIS worktree's registry, so
        # --stop reaches exactly the daemons of that worktree and no other.
        env = dict(os.environ)
        env["GRADLE_USER_HOME"] = entry.home
        if runner(entry.binary, env) == 0:
            print(f"  stopped: {entry.home} (Gradle {entry.version})")
        else:
            print(f"  FAILED:   {entry.home} (Gradle {entry.version})", file=sys.stderr)
            failed = 1

    sleep(2)
    after = rss_of_jvms(proc_root)
    print(f"gradle-stop-all: JVM RSS {before} MiB -> {after} MiB")
    return failed


if __name__ == "__main__":
    raise SystemExit(main())
