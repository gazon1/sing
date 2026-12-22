#!/usr/bin/env python3
"""gradle-daemons.py — which Gradle daemons are running, and where.

WHY

`ps -eo pid,etime,args | grep GradleDaemon` prints ~40 KB of JVM command
lines (every --add-opens, every jar, every path), and `pgrep -f` is worse: it
matches the very shell command that does the grepping. So read the daemon's OWN
/proc/<pid>/cmdline (NUL separated) and print one short line per daemon.

The table is what an operator reads to answer "which worktree is holding the
memory", so every field on the line is a fact and nothing else: the pid, how
long the daemon has been up, the Gradle version, and the worktree the daemon
belongs to. A daemon on the GLOBAL Gradle home carries no worktree at all, and
that is shown as "?" — a fact about the machine, not a guess.

Usage: scripts/gradle-daemons.py
"""

from __future__ import annotations

import os
import pathlib
import sys

#: The class a Gradle daemon runs. The match is on a whole argument, not a
#: substring: the class name also appears in the jar paths of other JVMs.
DAEMON_CLASS = "org.gradle.launcher.daemon.bootstrap.GradleDaemon"

#: Where the process information lives. Injectable so that a test can point
#: the reader at a tree of fake processes instead of the machine's own.
DEFAULT_PROC_ROOT = pathlib.Path("/proc")


def read_cmdline(proc_root: pathlib.Path, pid: str) -> list[str]:
    """The arguments of a process, read from its own cmdline file.

    The file is NUL separated, so the arguments can contain spaces without
    quoting. An unreadable or empty cmdline is an empty argument list: the
    process is not a JVM, and there is nothing to say about it.

    @param proc_root: the directory the process information lives in.
    @param pid: the process id, as a directory name under `proc_root`.
    @return: the arguments, in order.
    """
    try:
        raw = (proc_root / pid / "cmdline").read_bytes()
    except OSError:
        return []
    parts = raw.split(b"\0")
    if parts and parts[-1] == b"":
        parts.pop()
    return [part.decode("utf-8", errors="replace") for part in parts]


def uptime_seconds(proc_root: pathlib.Path) -> int:
    """How long the machine has been up, in whole seconds.

    @param proc_root: the directory the process information lives in.
    @return: the uptime in seconds, or 0 when the machine does not report it.
    """
    try:
        text = (proc_root / "uptime").read_text(encoding="utf-8", errors="replace")
    except OSError:
        return 0
    fields = text.split()
    if not fields:
        return 0
    try:
        return int(float(fields[0]))
    except ValueError:
        return 0


def clock_ticks() -> int:
    """The number of clock ticks per second — the unit of a start time.

    @return: the tick rate of the kernel, or 100 when it does not say.
    """
    try:
        return os.sysconf("SC_CLK_TCK")
    except (AttributeError, OSError, ValueError):
        return 100


def start_ticks(proc_root: pathlib.Path, pid: str) -> int:
    """When a process started, in ticks since boot.

    The start time is field 22 of /proc/<pid>/stat, and the comm field may
    contain spaces, so the "pid (comm) " prefix is cut first. A process whose
    stat cannot be read gets 0: the age then reads as the uptime of the
    machine, which is what a missing start time amounts to.

    @param proc_root: the directory the process information lives in.
    @param pid: the process id, as a directory name under `proc_root`.
    @return: the start time in ticks.
    """
    try:
        text = (proc_root / pid / "stat").read_text(encoding="utf-8", errors="replace")
    except OSError:
        return 0
    marker = text.rfind(")")
    if marker < 0:
        return 0
    fields = text[marker + 1 :].split()
    if len(fields) < 20:
        return 0
    try:
        return int(fields[19])
    except ValueError:
        return 0


def format_age(seconds: int) -> str:
    """An age, short enough to sit in a column.

    @param seconds: the age in seconds.
    @return: "2h 5m", "17m" or "9s".
    """
    if seconds >= 3600:
        return f"{seconds // 3600}h{(seconds % 3600) // 60}m"
    if seconds >= 60:
        return f"{seconds // 60}m"
    return f"{seconds}s"


def daemon_facts(args: list[str]) -> tuple[str, str]:
    """The version and the worktree a daemon belongs to.

    The version is the argument that follows the daemon class. The worktree is
    the owner of the private Gradle home: <worktree>/.gradle-user-home/... A
    daemon on the GLOBAL Gradle home carries no worktree at all, and that is
    reported as "?".

    @param args: the arguments of the daemon process.
    @return: the Gradle version and the worktree path.
    """
    version = "?"
    cp_arg = ""
    guh_arg = ""
    cache_arg = ""
    for index, arg in enumerate(args):
        following = args[index + 1] if index + 1 < len(args) else ""
        if arg == DAEMON_CLASS:
            version = following
        elif arg == "-cp":
            cp_arg = following
        elif arg == "--gradle-user-home":
            guh_arg = following
        elif arg.startswith("-Dorg.gradle.projectcachedir="):
            cache_arg = arg.split("=", 1)[1]

    worktree = "?"
    if cache_arg:
        worktree = str(pathlib.Path(cache_arg).parent)
    elif "/.gradle-user-home/" in cp_arg:
        worktree = cp_arg.split("/.gradle-user-home/", 1)[0]
    elif guh_arg and "/" in guh_arg:
        worktree = str(pathlib.Path(guh_arg).parent)
    return version, worktree


def scan(proc_root: pathlib.Path, uptime: int, ticks: int) -> tuple[list[str], int]:
    """Every Gradle daemon on the machine, one line each.

    @param proc_root: the directory the process information lives in.
    @param uptime: how long the machine has been up, in seconds.
    @param ticks: the number of clock ticks per second.
    @return: the lines of the table, and how many JVMs were not daemons.
    """
    lines: list[str] = []
    skipped = 0
    for pid_dir in sorted(proc_root.glob("[0-9]*")):
        args = read_cmdline(proc_root, pid_dir.name)
        if not args:
            continue
        if DAEMON_CLASS not in args:
            if args[0].endswith("/java"):
                skipped += 1
            continue
        version, worktree = daemon_facts(args)
        age = format_age(uptime - start_ticks(proc_root, pid_dir.name) // ticks)
        lines.append(f"{f'pid:{pid_dir.name}':<14} {age:<7} gradle {version:<8} {worktree}")
    return lines, skipped


def render(proc_root: pathlib.Path) -> str:
    """The whole report, as the text the script prints.

    @param proc_root: the directory the process information lives in.
    @return: the table and its header.
    """
    lines, skipped = scan(proc_root, uptime_seconds(proc_root), clock_ticks())
    out = list(lines)
    if lines:
        out.append(f"total Gradle daemons: {len(lines)}")
    else:
        out.append("no Gradle daemons")
    out.append(f"skipped non-daemon JVMs: {skipped}")
    return "\n".join(out) + "\n"


def main(argv: list[str] | None = None) -> int:
    """Print the daemon table.

    @param argv: the command line arguments; unused, the script takes none.
    @return: 0 — a diagnostic that fails is a failure of the thing it diagnoses.
    """
    sys.stdout.write(render(DEFAULT_PROC_ROOT))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
