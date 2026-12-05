#!/usr/bin/env python3
"""acp-bridge-probe.py — the application's ACP client, against a real agent bridge.

Why this exists
---------------
The tests talk to a fake agent: ours, taught to answer what our client expects.
This script puts the same client against a bridge — somebody else's implementation
of the protocol — and prints what came back. What the bridge sends that the fake
does not is the point: a notification our adapter has never seen, a capability
shape our model does not have, a field our fake never sends.

It is a script and not a test because it needs a real `npx`, a real network and a
real bridge. A test that cannot run is a skipped test, and this repository does
not allow skipped tests: a class that no population selects is a class that stops
running, silently.

Usage
-----
    ./scripts/acp-bridge-probe.py                       # the Claude bridge
    ./scripts/acp-bridge-probe.py npx -y @agentclientprotocol/codex-acp

The exit code is the verdict: zero when the client completed the handshake against
the real bridge, one when it did not.

Exit codes
  0 — the handshake completed.
  1 — the probe did not run, did not finish, or did not connect. The build's own
      failure code is passed through when the build itself failed.
"""

from __future__ import annotations

import os
import pathlib
import re
import shutil
import subprocess
import sys
import tempfile
from collections.abc import Callable, Sequence

#: The checkout this script belongs to. The probe runs from the root, because
#: the build is what has the compiled classes and the runtime classpath.
ROOT = pathlib.Path(__file__).resolve().parent.parent

#: The bridge used when the caller names none: the Claude agent bridge.
DEFAULT_BRIDGE = ('npx', '-y', '@agentclientprotocol/claude-agent-acp')

#: Where the scratch files go when the caller names no TMPDIR. A shared /tmp
#: fills up, and `mktemp` in a full /tmp starts failing.
DEFAULT_TMPDIR = pathlib.Path.home() / '.cache' / 'pompano-tmp'

#: How a command is run: the command and its arguments in, the finished process
#: out. The seam the tests inject.
Runner = Callable[..., 'subprocess.CompletedProcess[str]']

#: The lines of the probe's output that carry the handshake. The trailing
#: alternative (a space) keeps the indented lines of a nested section.
PROBE_LINE_PATTERN = re.compile(
    r'^(bridge|working directory|connected|agent|failure|methods|frames| )'
)

#: The verdict line, and the verdict that counts as a handshake.
VERDICT_PATTERN = re.compile(r'^connected:')
CONNECTED_PATTERN = re.compile(r'^connected: true')

#: How many lines of the log the failure messages quote.
LOG_TAIL_LINES = 40


def run(
    args: Sequence[str],
    cwd: pathlib.Path | None = None,
) -> subprocess.CompletedProcess[str]:
    """Run a command and collect what it said.

    The probe's own output is the log, so stdout and stderr are collected
    together: the log is one file, and the lines a reader greps for can come
    from either stream.

    @param args the command and its arguments.
    @param cwd the directory to run it in.
    @return the finished process.
    """
    return subprocess.run(
        list(args),
        cwd=str(cwd) if cwd else None,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        check=False,
    )


def bridge_command(argv: Sequence[str]) -> list[str]:
    """The bridge to drive.

    The caller's arguments stay arguments — they are not joined into a string
    and split again.

    @param argv the arguments, without the program name.
    @return the bridge command, one argument per element.
    """
    if argv:
        return list(argv)
    return list(DEFAULT_BRIDGE)


def needs_npx(bridge: Sequence[str]) -> bool:
    """Whether the bridge is an npx invocation.

    `npx` is only required when the bridge *is* an npx invocation. A bridge
    that is installed some other way does not need node, and a script that
    refused it would be a script about npx rather than about the client.

    @param bridge the bridge command.
    @return True when the bridge starts with npx.
    """
    return bool(bridge) and bridge[0] == 'npx'


def write_command_file(path: pathlib.Path, bridge: Sequence[str]) -> None:
    """Write the bridge's command line into a file, one argument per line.

    The command travels into a file because the daemon's environment is not
    this shell's: the command line is data here, not something to re-parse.

    @param path the file to write.
    @param bridge the bridge command.
    """
    path.write_text(''.join(f'{arg}\n' for arg in bridge), encoding='utf-8')


def tail_lines(text: str, count: int = LOG_TAIL_LINES) -> list[str]:
    """The last lines of a text.

    @param text the text to take the tail of.
    @param count how many lines to keep.
    @return the lines, in order.
    """
    lines = text.splitlines()
    return lines[-count:]


def matching_lines(text: str) -> list[str]:
    """The lines of the probe's output that carry the handshake.

    @param text the probe's output.
    @return the matching lines, in order.
    """
    return [line for line in text.splitlines() if PROBE_LINE_PATTERN.match(line)]


def has_verdict(text: str) -> bool:
    """Whether the probe printed a verdict at all.

    @param text the probe's output.
    @return True when a verdict line is present.
    """
    return any(VERDICT_PATTERN.match(line) for line in text.splitlines())


def connected(text: str) -> bool:
    """Whether the handshake completed.

    @param text the probe's output.
    @return True when the verdict says the client connected.
    """
    return any(CONNECTED_PATTERN.match(line) for line in text.splitlines())


def main(
    argv: Sequence[str],
    runner: Runner = run,
    which: Callable[[str], str | None] = shutil.which,
    tmp_dir: pathlib.Path | None = None,
    root: pathlib.Path = ROOT,
) -> int:
    """Drive the ACP client against a real bridge and report the verdict.

    Three different things can happen here, and they are three different
    answers: the build failed (nothing was probed), the probe ran and did not
    connect (the bridge did not answer), and the probe ran and connected (the
    verdict). Only the third is a success. The build's own failure and the
    probe's verdict are different things, and the task does not fail the build
    on a failed probe — so the exit code alone cannot tell them apart: the
    verdict is read out of the probe's own output.

    @param argv the arguments, without the program name.
    @param runner the command runner.
    @param which how a program is looked up on PATH.
    @param tmp_dir where the scratch files go; the TMPDIR environment variable
        is used when this is not given.
    @param root the checkout to run the build in.
    @return the exit code: 0 for a completed handshake, otherwise the failure's
        own code.
    """
    bridge = bridge_command(argv)

    if needs_npx(bridge) and which('npx') is None:
        print(
            "acp-bridge-probe: node is not installed — the bridge is an 'npx' "
            'invocation, so there is nothing to drive.',
            file=sys.stderr,
        )
        return 1

    base_dir = tmp_dir if tmp_dir is not None else pathlib.Path(
        os.environ.get('TMPDIR') or DEFAULT_TMPDIR
    )
    base_dir.mkdir(parents=True, exist_ok=True)

    # The command file is scratch: it goes when the script does. The log stays
    # — its path is printed, and a reader who wants the frames goes and reads
    # it.
    log_handle, log_name = tempfile.mkstemp(
        prefix='acp-bridge-probe.', suffix='.log', dir=str(base_dir)
    )
    log_path = pathlib.Path(log_name)
    with os.fdopen(log_handle, 'w', encoding='utf-8') as log_file:
        command_handle, command_name = tempfile.mkstemp(
            prefix='acp-bridge-command.', dir=str(base_dir)
        )
    command_path = pathlib.Path(command_name)
    with os.fdopen(command_handle, 'w', encoding='utf-8'):
        pass

    try:
        write_command_file(command_path, bridge)

        print('=== the client meets a real bridge ===')
        print('bridge: ' + ' '.join(bridge))
        print(f'log: {log_path}')

        # The probe is a program, not a test: it needs the compiled classes and
        # the JVM runtime classpath, and the build is the thing that has both.
        result = runner(
            [
                './gw',
                ':shared:acpBridgeProbe',
                f'-PacpBridgeFile={command_path}',
                '--console=plain',
                '--quiet',
            ],
            cwd=root,
        )
        log_text = result.stdout or ''
        with log_path.open('w', encoding='utf-8') as log_file:
            log_file.write(log_text)

        if result.returncode != 0:
            # The shell version wrote the report and the complaint with
            # separate echo calls, so the reader saw them in that order. The
            # flush keeps that order when stdout is a pipe.
            sys.stdout.flush()
            print(
                'acp-bridge-probe: the probe did not run — the build failed, or '
                'the task was stopped. The log says:',
                file=sys.stderr,
            )
            for line in tail_lines(log_text):
                print(line, file=sys.stderr)
            return result.returncode

        if not has_verdict(log_text):
            sys.stdout.flush()
            print(
                'acp-bridge-probe: the probe did not print a verdict — it did '
                'not finish. The log says:',
                file=sys.stderr,
            )
            for line in tail_lines(log_text):
                print(line, file=sys.stderr)
            return 1

        for line in matching_lines(log_text):
            print(line)

        if connected(log_text):
            print('=== the client completed the handshake against the real bridge ===')
            return 0

        sys.stdout.flush()
        print(
            '=== the client did not complete the handshake against the real '
            'bridge ===',
            file=sys.stderr,
        )
        return 1
    finally:
        command_path.unlink(missing_ok=True)


if __name__ == '__main__':
    raise SystemExit(main(sys.argv[1:]))
