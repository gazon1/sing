#!/usr/bin/env python3
"""gw-progress.py — run `./gw` with a live progress line.

Why this exists
---------------
A Gradle build in this repository runs for minutes, and for most of them the
terminal says nothing at all: Gradle's own console output is quiet until a
task finishes, and the long tasks are the ones worth watching. A session that
cannot tell a running build from a hung build waits, or kills a build that
was about to succeed.

So the wrapper shows what Gradle is doing: the most recent `> Task ` line and
an elapsed-time counter, redrawn in place on stderr every two seconds. When
the build ends it prints the `actionable tasks:` summary line — the one line
of Gradle output that says how many tasks failed — and then replays the whole
log on stdout, so a caller that captures stdout still sees everything the
build printed.

The exit code is the build's exit code: the wrapper reports the build, it
does not decide whether it passed.

The script used to be Bash. The interesting part is the log handling — a
temporary file, a tail of it, a teardown that removes it — and a teardown
that a shell forgets when it is interrupted leaves a file nobody knows about.
The tests now drive the Python file.

Usage: python3 scripts/gw-progress.py :shared:jvmTest [extra gw args...]

Exit code: the exit code of `./gw`.
"""

from __future__ import annotations

import os
import pathlib
import subprocess
import sys
import tempfile
import time
from collections.abc import Sequence
from typing import IO

#: The checkout this script belongs to.
ROOT = pathlib.Path(__file__).resolve().parent.parent

#: How often the progress line is redrawn, in seconds.
POLL_INTERVAL_SECONDS = 2.0

#: The prefix of the Gradle output lines that name the running task.
TASK_LINE_PREFIX = '> Task '

#: The marker of the summary line Gradle prints when it is done.
ACTIONABLE_MARKER = 'actionable tasks:'


def last_task_line(text: str) -> str:
    """The most recent `> Task ` line of a build output.

    @param text the build output so far.
    @return the line, or an empty string when the output names no task yet.
    """
    last = ''
    for line in text.splitlines():
        if line.startswith(TASK_LINE_PREFIX):
            last = line
    return last


def actionable_summary_line(text: str) -> str:
    """The most recent `actionable tasks:` line of a build output.

    @param text the build output.
    @return the line, or an empty string when the build printed none.
    """
    last = ''
    for line in text.splitlines():
        if ACTIONABLE_MARKER in line:
            last = line
    return last


def format_progress(elapsed_seconds: int, task: str) -> str:
    """The progress line, as it is redrawn in place.

    The carriage return and the erase-to-end-of-line are what make it a
    redraw rather than a scroll.

    @param elapsed_seconds how long the build has been running.
    @param task the most recent task line, possibly empty.
    @return the line to write to stderr.
    """
    return f'\r\033[K[{elapsed_seconds}s] {task}'


def read_log(path: pathlib.Path) -> str:
    """The contents of a build log.

    @param path the log file.
    @return the text of the log, empty when it cannot be read.
    """
    try:
        return path.read_text(encoding='utf-8', errors='replace')
    except OSError:
        return ''


def run_build(
    command: Sequence[str],
    log_path: pathlib.Path,
    cwd: pathlib.Path,
    poll_interval: float = POLL_INTERVAL_SECONDS,
    stdout: IO[str] | None = None,
    stderr: IO[str] | None = None,
) -> int:
    """Run a build, showing its progress, and replay its log.

    The build's output goes to the log file and nowhere else while it runs;
    the progress line and the summary go to stderr, and the whole log is
    replayed on stdout once the build is over.

    @param command the command to run.
    @param log_path the file the command's output is written to.
    @param cwd the directory the command runs in.
    @param poll_interval how long to wait between two progress lines.
    @param stdout the stream the log is replayed on, or None for stdout.
    @param stderr the stream the progress and the summary are written to, or
        None for stderr.
    @return the exit code of the command.
    """
    out = sys.stdout if stdout is None else stdout
    err = sys.stderr if stderr is None else stderr
    with open(log_path, 'w', encoding='utf-8') as log:
        process = subprocess.Popen(
            list(command),
            cwd=cwd,
            stdout=log,
            stderr=subprocess.STDOUT,
        )
        start = time.monotonic()
        while True:
            task = last_task_line(read_log(log_path))
            elapsed = int(time.monotonic() - start)
            err.write(format_progress(elapsed, task))
            err.flush()
            if process.poll() is not None:
                break
            time.sleep(poll_interval)
        code = process.wait()

    err.write('\n')
    err.write(f'--- gw finished (exit {code}) ---\n')
    output = read_log(log_path)
    summary = actionable_summary_line(output)
    if summary:
        err.write(f'{summary}\n')
    out.write(output)
    out.flush()
    return code


def make_log_path(directory: str | None = None) -> pathlib.Path:
    """A unique log file, where `mktemp` would have put one.

    The directory is `TMPDIR` when it is set and `/tmp` otherwise — the
    same rule `mktemp` follows — and the name carries the prefix of the
    shell version, so a log left behind by an interrupted run is still
    recognisable.

    @param directory the directory the log is created in, or None for TMPDIR.
    @return the path of the new log file.
    """
    target = directory or os.environ.get('TMPDIR') or '/tmp'
    handle, name = tempfile.mkstemp(prefix='gw-progress-', suffix='.log', dir=target)
    os.close(handle)
    return pathlib.Path(name)


def run_and_clean(
    command: Sequence[str],
    cwd: pathlib.Path = ROOT,
    log_directory: str | None = None,
    stdout: IO[str] | None = None,
    stderr: IO[str] | None = None,
) -> int:
    """Run a build through a temporary log, and remove the log afterwards.

    The log is removed whether the build passed, failed or was interrupted —
    a log nobody knows about is a file in `/tmp` that nobody finds.

    @param command the command to run.
    @param cwd the directory the command runs in.
    @param log_directory the directory the log is created in, or None for TMPDIR.
    @param stdout the stream the log is replayed on, or None for stdout.
    @param stderr the stream the progress and the summary are written to, or
        None for stderr.
    @return the exit code of the command.
    """
    log_path = make_log_path(log_directory)
    try:
        return run_build(command, log_path, cwd, stdout=stdout, stderr=stderr)
    finally:
        log_path.unlink(missing_ok=True)


def main() -> int:
    """Run `./gw` with the arguments this script was given.

    @return the exit code of the build.
    """
    command = [str(ROOT / 'gw'), *sys.argv[1:]]
    return run_and_clean(command, ROOT)


if __name__ == '__main__':
    sys.exit(main())
