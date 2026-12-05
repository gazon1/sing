#!/usr/bin/env python3
"""session-start-check.py — the automated session-start check.

Why this exists
---------------
A session that starts in a checkout nobody looked at is a session that works
against a tree it has not checked. Two facts about that tree decide whether
the work is even aimed at the right base:

  - **how far behind `origin/main` the branch is** — a branch made last week
    and merged today is not the tree the work will be based on;
  - **what the checkout carries that `origin/main` does not have** — on a
    machine with several clones, a checkout can carry another session's
    commits, and nothing inside the tree says so. `sgate checkout-state`
    answers that second question.

So the check fetches `origin`, counts the divergence, and asks `sgate` what
the checkout carries. It is a report, not a gate: nothing here refuses to
run, and a checkout that cannot answer — no `origin`, a detached HEAD, a
directory that is not a repository — reports "?" instead of failing.

The script used to be Bash. It orchestrates two commands and prints a
report, and a report a shell cannot unit-test is a report that drifts. The
tests now drive the Python file.

Usage: python3 scripts/session-start-check.py

Exit code: 0 — the check reports; it does not refuse.
"""

from __future__ import annotations

import os
import pathlib
import subprocess
import sys
from collections.abc import Sequence

#: The checkout this script belongs to.
ROOT = pathlib.Path(__file__).resolve().parent.parent

#: The ref the branch is compared against.
UPSTREAM_REF = 'origin/main'

#: The commands the check runs. They are module constants so that a test can
#: drive the same functions with a fake command.
FETCH_COMMAND: tuple[str, ...] = ('git', 'fetch', 'origin')
DIVERGENCE_COMMAND: tuple[str, ...] = (
    'git', 'rev-list', '--count', f'HEAD..{UPSTREAM_REF}'
)
CHECKOUT_STATE_COMMAND: tuple[str, ...] = ('python3', '-m', 'sgate', 'checkout-state')

#: How many lines of the fetch output are worth showing: the tail says whether
#: the fetch worked and what it brought.
FETCH_TAIL_LINES = 3

#: How many lines of the checkout-state report are worth showing.
CHECKOUT_STATE_TAIL_LINES = 20

#: The count of a checkout that cannot say how far behind it is.
UNKNOWN_DIVERGENCE = '?'


def capture(
    command: Sequence[str],
    cwd: pathlib.Path,
    env: dict[str, str] | None = None,
) -> tuple[int, str]:
    """Run a command and return its exit code and its combined output.

    The output is the two streams merged, in the order they were written —
    which is what a shell's `2>&1` pipe gives, and what the tail of the
    report below is a report of.

    @param command the command and its arguments.
    @param cwd the directory the command runs in.
    @param env the environment of the command, or None for the inherited one.
    @return the exit code and the combined output.
    """
    result = subprocess.run(
        list(command),
        cwd=cwd,
        env=env,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        check=False,
    )
    return result.returncode, result.stdout


def tail(text: str, count: int) -> list[str]:
    """The last `count` lines of a text.

    @param text the text to take the tail of.
    @param count how many lines to keep.
    @return the last lines, fewer when the text is shorter.
    """
    lines = text.splitlines()
    if count <= 0:
        return []
    return lines[-count:]


def fetch_lines(
    command: Sequence[str],
    cwd: pathlib.Path,
    env: dict[str, str] | None = None,
) -> list[str]:
    """The tail of the fetch output.

    The fetch is allowed to fail: a checkout without an `origin` prints the
    git error, and the error is the fact worth reading.

    @param command the fetch command to run.
    @param cwd the directory the command runs in.
    @param env the environment of the command, or None for the inherited one.
    @return the last lines of the fetch output.
    """
    _code, output = capture(command, cwd, env)
    return tail(output, FETCH_TAIL_LINES)


def divergence_count(
    command: Sequence[str],
    cwd: pathlib.Path,
    env: dict[str, str] | None = None,
) -> str:
    """How many commits the branch is behind `origin/main`.

    A checkout that cannot answer — no `origin/main`, a detached HEAD, a
    directory that is not a repository — answers "?" rather than failing: a
    session-start check that crashes is a session-start check that was not
    run at all.

    @param command the command that counts the divergence.
    @param cwd the directory the command runs in.
    @param env the environment of the command, or None for the inherited one.
    @return the count as text, or "?" when it cannot be computed.
    """
    result = subprocess.run(
        list(command),
        cwd=cwd,
        env=env,
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
        text=True,
        check=False,
    )
    if result.returncode != 0:
        return UNKNOWN_DIVERGENCE
    return result.stdout.strip() or UNKNOWN_DIVERGENCE


def checkout_state_lines(
    command: Sequence[str],
    cwd: pathlib.Path,
    env: dict[str, str] | None = None,
) -> list[str]:
    """The tail of the checkout-state report.

    The report is allowed to fail — an uninstalled `sgate` prints a
    traceback — and the traceback is more useful to the reader than silence.

    @param command the checkout-state command to run.
    @param cwd the directory the command runs in.
    @param env the environment of the command, or None for the inherited one.
    @return the last lines of the report.
    """
    _code, output = capture(command, cwd, env)
    return tail(output, CHECKOUT_STATE_TAIL_LINES)


def report(
    fetch_command: Sequence[str] = FETCH_COMMAND,
    divergence_command: Sequence[str] = DIVERGENCE_COMMAND,
    checkout_state_command: Sequence[str] = CHECKOUT_STATE_COMMAND,
    cwd: pathlib.Path = ROOT,
    env: dict[str, str] | None = None,
) -> list[str]:
    """The whole report, as the lines it is printed as.

    @param fetch_command the fetch command to run.
    @param divergence_command the command that counts the divergence.
    @param checkout_state_command the checkout-state command to run.
    @param cwd the directory the commands run in.
    @param env the environment of the commands, or None for the inherited one.
    @return the lines of the report.
    """
    lines: list[str] = ['=== session-start-check ===']
    lines.extend(fetch_lines(fetch_command, cwd, env))
    lines.append('--- divergence ---')
    behind = divergence_count(divergence_command, cwd, env)
    lines.append(f'commits behind origin/main: {behind}')
    if behind not in ('0', UNKNOWN_DIVERGENCE):
        lines.append(
            f'WARNING: branch is {behind} commits behind main. '
            'Consider rebase/cherry-pick.'
        )
    lines.append('--- checkout state ---')
    lines.extend(checkout_state_lines(checkout_state_command, cwd, env))
    lines.append('=== done ===')
    return lines


def checkout_state_env() -> dict[str, str]:
    """The environment the checkout-state command runs in.

    The command is `python3 -m sgate checkout-state`, and `sgate` lives in
    this checkout's `scripts/src` — the module is only importable when that
    directory is on the path. The path is this checkout's, not the one an
    installed `sgate` happens to sit in, so the answer is about the tree the
    reader stands in.

    @return the environment of the checkout-state command.
    """
    env = dict(os.environ)
    env['PYTHONPATH'] = str(ROOT / 'scripts' / 'src')
    return env


def main() -> int:
    """Run the check against this checkout and print the report.

    @return the exit code of the check: always 0, because the check reports
        and does not refuse.
    """
    env = checkout_state_env()
    for line in report(cwd=ROOT, env=env):
        print(line)
    return 0


if __name__ == '__main__':
    sys.exit(main())
