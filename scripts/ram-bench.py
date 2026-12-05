#!/usr/bin/env python3
"""ram-bench.py — JVM/Linux RAM measurement for the Singularity Todo desktop app.

Why this exists
---------------
Two numbers in this project are easy to regress without any test failing:
resident memory over a long session, and startup cost as the DI graph grows.
This measures the running app, so that a regression is a number somebody can
compare against the last known-good run instead of a feeling.

Metrics measured:
  - VmRSS  — resident set size (actual physical RAM used)
  - VmPeak  — peak RSS since process start
  - VmSwap  — swapped-out memory
  - Threads  — number of OS threads
  - jcmd GC.heap_info — JVM heap usage (used / max)
  - jcmd VM.native_memory — JVM metaspace + native overhead

Run after:
  - cold start (wait 5s after launch)
  - idle 30s on main screen
  - after opening AI chat screen
  - after creating 100 tasks (stress test)

Usage
-----
    ./scripts/ram-bench.py [pid]

With no PID the process is found via `pgrep -f singularity-todo`, and the first
match wins.

Exit codes
  0 — the measurement was printed.
  1 — the app process was not found.
"""

from __future__ import annotations

import pathlib
import re
import shutil
import subprocess
import sys
from collections.abc import Callable, Sequence
from datetime import datetime

#: The process this measures. The desktop app is a JVM, and its name is what
#: `pgrep -f` looks for.
APP_NAME = 'singularity-todo'

#: The rule around the report. It was a fixed-width banner in the shell
#: version, and it is one here: a report that reflows is harder to read in a
#: terminal than a report that lines up.
BANNER = '=' * 46

#: The /proc tree. A parameter, so that a test can hand the script a tree it
#: made itself instead of the machine's live processes.
PROC_ROOT = pathlib.Path('/proc')

#: How a command is run: the command and its arguments in, the finished process
#: out. The seam the tests inject.
Runner = Callable[..., 'subprocess.CompletedProcess[str]']

#: The `/proc/<pid>/status` fields this reports, in the order they are
#: printed.
STATUS_FIELDS = ('VmRSS', 'VmPeak', 'VmSwap')

#: The lines of `jcmd VM.native_memory summary` that say something: the
#: totals and the two categories that grow for their own reasons.
NATIVE_MEMORY_PATTERN = re.compile(r'Total:|Metaspace:|Class loading:|Internal:')

#: The lines of the probe's output that carry the handshake. The trailing
#: alternative (a space) keeps the indented lines of a nested section.
PROBE_LINE_PATTERN = re.compile(
    r'^(bridge|working directory|connected|agent|failure|methods|frames| )'
)


def run(args: Sequence[str]) -> subprocess.CompletedProcess[str]:
    """Run a command and collect what it said.

    @param args the command and its arguments.
    @return the finished process.
    """
    try:
        return subprocess.run(
            list(args),
            capture_output=True,
            text=True,
            check=False,
        )
    except FileNotFoundError:
        # A tool that is not installed is not a crash: the report says so.
        return subprocess.CompletedProcess(list(args), 127, '', '')


def find_pid(runner: Runner = run, app_name: str = APP_NAME) -> str:
    """The PID of the app, found by name.

    @param runner the command runner.
    @param app_name the process name to look for.
    @return the PID, or an empty string when the app is not running.
    """
    result = runner(['pgrep', '-f', app_name])
    lines = result.stdout.splitlines()
    if not lines:
        return ''
    return lines[0].strip()


def parse_status(text: str) -> dict[str, str]:
    """The memory figures from a `/proc/<pid>/status` file.

    @param text the contents of the status file.
    @return the value of each wanted field, in kB, keyed by field name.
    """
    values: dict[str, str] = {}
    for line in text.splitlines():
        name, _, rest = line.partition(':')
        if name not in STATUS_FIELDS:
            continue
        parts = rest.split()
        if parts:
            values[name] = parts[0]
    return values


def parse_pmap(text: str) -> list[tuple[str, str, str]]:
    """The mappings of a `pmap -x` table.

    The table is read the way the shell version read it: the first field is
    the address, the second and third are the two size columns, and
    everything after them is the mapping.

    @param text the output of `pmap -x`.
    @return one tuple per mapping: the two size fields and the mapping text.
    """
    rows: list[tuple[str, str, str]] = []
    for line in text.splitlines():
        if line.startswith('total'):
            # The totals line is not a mapping.
            continue
        # The shell version read four whitespace-separated names and let the
        # last one keep the rest of the line. A short line therefore still
        # produced a row, with the missing names empty.
        fields = line.split(None, 3)
        fields += [''] * (4 - len(fields))
        _, rss, dirty, mapping = fields
        rows.append((rss, dirty, mapping))
    return rows


def top_mappings(text: str, limit: int = 5) -> list[tuple[str, str, str]]:
    """The mappings with the most resident memory.

    `pmap -x` prints its columns as address, kB, RSS and dirty, so the
    third column of the table is the RSS — sorting on it is sorting on RSS.
    The two size columns keep the positions the shell version printed them
    in, so the report reads the same.

    @param text the output of `pmap -x`.
    @param limit how many mappings to keep.
    @return the mappings, largest RSS first.
    """
    rows = parse_pmap(text)
    rows.sort(key=lambda row: (-_as_number(row[1]), row[2]))
    return rows[:limit]


def _as_number(text: str) -> float:
    """A size column as a number.

    @param text the column, e.g. "4096" or "4096K".
    @return the number, or 0.0 when the column is not one.
    """
    cleaned = text.strip().rstrip('kK')
    try:
        return float(cleaned)
    except ValueError:
        return 0.0


def thread_count(pid: str, proc_root: pathlib.Path = PROC_ROOT) -> int:
    """How many threads the process has.

    @param pid the process to count.
    @param proc_root the /proc tree to count in.
    @return the number of threads, or 0 when the process is gone.
    """
    task_dir = proc_root / pid / 'task'
    try:
        return sum(1 for _ in task_dir.iterdir())
    except OSError:
        return 0


def indent(text: str, prefix: str = '  ') -> str:
    """Text with every line indented.

    @param text the text to indent.
    @param prefix what to put in front of each line.
    @return the indented text, without a trailing newline.
    """
    lines = text.splitlines()
    if not lines:
        return ''
    return '\n'.join(prefix + line for line in lines)


def native_memory_lines(text: str) -> list[str]:
    """The lines of a native memory summary that say something.

    @param text the output of `jcmd VM.native_memory summary`.
    @return the matching lines.
    """
    return [line for line in text.splitlines() if NATIVE_MEMORY_PATTERN.search(line)]


def main(
    argv: Sequence[str],
    runner: Runner = run,
    which: Callable[[str], str | None] = shutil.which,
    proc_root: pathlib.Path = PROC_ROOT,
) -> int:
    """Measure the app's memory and print the report.

    @param argv the arguments, without the program name.
    @param runner the command runner.
    @param which how a program is looked up on PATH.
    @param proc_root the /proc tree to read.
    @return the exit code: 0 when the report was printed, 1 when the app is
        not running.
    """
    pid = argv[0] if argv else find_pid(runner)
    if not pid:
        print(f"ERROR: Process '{APP_NAME}' not found. Start the app first.")
        return 1

    print(BANNER)
    print(f' RAM Benchmark — {datetime.now().strftime("%Y-%m-%d %H:%M:%S")}')
    print(f' PID: {pid}')
    print(BANNER)

    status_path = proc_root / pid / 'status'
    try:
        status_text = status_path.read_text(encoding='utf-8', errors='replace')
    except OSError:
        status_text = ''
    values = parse_status(status_text)

    print()
    print(f'--- /proc/{pid}/status ---')
    for name in STATUS_FIELDS:
        value = values.get(name)
        label = f'  {name + ":":<9}'
        print(label if value is None else f'{label}{value} kB')
    print(f'  {"Threads:":<9}{thread_count(pid, proc_root)}')

    pmap_result = runner(['pmap', '-x', pid])
    print()
    print('--- pmap RSS (top 5 by RSS) ---')
    for rss, dirty, mapping in top_mappings(pmap_result.stdout):
        print(f'  {rss}  {dirty} kB  {mapping}')

    jcmd_present = which('jcmd') is not None

    print()
    print('--- jcmd GC.heap_info ---')
    if jcmd_present:
        heap = runner(['jcmd', pid, 'GC.heap_info'])
        indented = indent(heap.stdout)
        if indented:
            print(indented)
    else:
        print('  (jcmd not found — install JDK to enable)')

    print()
    print('--- jcmd VM.native_memory summary ---')
    if jcmd_present:
        native = runner(['jcmd', pid, 'VM.native_memory', 'summary'])
        lines = native_memory_lines(native.stdout)
        if lines:
            print(indent('\n'.join(lines)))
        # The shell version piped jcmd through a grep and ended the pipeline
        # with "|| echo", so the note appeared whenever the pipeline failed:
        # when jcmd itself failed, and when the grep matched nothing.
        if native.returncode != 0 or not lines:
            print(
                '  (Native memory tracking not enabled — '
                'run with -XX:NativeMemoryTracking=summary)'
            )
    else:
        print('  (jcmd not found)')

    print()
    print(BANNER)
    print(' Done.')
    print(BANNER)
    return 0


if __name__ == '__main__':
    raise SystemExit(main(sys.argv[1:]))
