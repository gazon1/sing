#!/usr/bin/env python3
"""Legacy gradle-slot.py — superseded by heavy; retained for historical diagnostics.

WHY

Every git worktree on this machine raises its own Gradle daemon, and three
concurrent builds saturate the CPUs: /proc/pressure/cpu measured
`some avg10=48.79` on 2026-10-22 — roughly half of the time, tasks were
waiting for a CPU rather than running on one.

WHAT THE SLOT DOES NOT DO

The slot is released when the build's client process exits; the Gradle daemon
it started lives on for `org.gradle.daemon.idletimeout` afterwards. The heap
budget lives in gradle.properties and in the `maxHeapSize` of each test task
(ADR 2026-10-22-gradle-memory-budget).

WHAT THE SLOT DOES ABOUT MEMORY

The slot counts builds; the memory is what a build costs. One worktree costs
a 6 GiB daemon plus 4 × 1.5 GiB of test forks — about 12 GiB — so three of
them are 36 GiB on a 62 GiB host, before the emulator and the IDE. A fourth
one does not fit, and a build that starts without room does not fail at the
start: it fails halfway, when the forks cannot get their heap.

So a free slot is only taken when the machine can still hold the build that
is about to start. Below the threshold the pool waits, exactly as it waits
for a busy slot. The threshold is the free memory a build needs before it
starts, and it lives in the budget record beside the heaps it is derived
from.

HOW THE SLOT IS HELD

flock(2) locks the *open file description*, not the process. The lock file is
opened on a descriptor that stays open for the whole run of this process, so
the lock survives the locking call exiting — which is the whole point: the
lock must outlive the call that took it.

The child is started without that descriptor. If the Gradle daemon inherited
it, the daemon would hold the slot for its whole lifetime and the pool would
leak slots one build at a time.

EXIT CODES

  0..96  the command's own exit code, passed through untouched
  97     the wait for a free slot timed out — distinct from Gradle's 0/1
         and from the "slot busy" 75, so no caller can confuse it with
         either a failed build or a busy slot
"""

from __future__ import annotations

import fcntl
import os
import pathlib
import re
import subprocess
import sys
import time
from collections.abc import Callable

#: The exit code the pool uses for "the wait for a free slot timed out".
SLOT_TIMEOUT = 97

#: How many slots the pool has, how long it waits, and what a build needs —
#: the defaults, each of them overridable from the environment.
DEFAULT_SLOT_COUNT = 3
DEFAULT_WAIT_SECS = 1800
DEFAULT_MIN_FREE_GIB = 16

#: The kernel's units are kB: 1 GiB is 1048576 of them.
GIB_KB = 1024 * 1024

#: The budget record the memory threshold is read from, and its key.
BUDGET_FILE = pathlib.Path("config/docs/gradle-memory-budget.properties")
BUDGET_KEY = "gradle.slot.min.free.gib"

#: Where the process information lives. Injectable so that a test can point
#: the reader at a tree of fake processes instead of the machine's own.
DEFAULT_PROC_ROOT = pathlib.Path("/proc")

#: The processes that hold the memory of a build.
DAEMON_PATTERNS = ("GradleDaemon", "KotlinCompileDaemon")


def slots_dir_of(env: dict[str, str]) -> str:
    """Where the slot files live. Machine-wide, so every worktree shares one pool.

    `SINGULARITY_GRADLE_SLOTS_DIR=0` disables the pool entirely — that is the
    opt-out, and it is an explicit opt-out: the pool being off "because nobody
    set the variable" was the mistake this line exists to prevent.

    @param env: the environment the script runs in.
    @return: the directory of the slot files, or "0" when the pool is off.
    """
    configured = env.get("SINGULARITY_GRADLE_SLOTS_DIR", "")
    if configured:
        return configured
    runtime_dir = env.get("XDG_RUNTIME_DIR", "")
    base = runtime_dir if runtime_dir else "/tmp"
    return f"{base}/singularity-gradle-slots"


def int_from_env(env: dict[str, str], name: str, default: int) -> int:
    """An integer out of the environment, or the default when it is not one.

    @param env: the environment the script runs in.
    @param name: the name of the variable.
    @param default: the value to use when the variable is unset or not a number.
    @return: the value of the variable.
    """
    raw = env.get(name, "")
    try:
        return int(raw)
    except ValueError:
        return default


def read_meminfo_gib(meminfo_path: pathlib.Path, key: str) -> int | None:
    """The memory the machine reports under a key, in GiB — or nothing.

    An unknown amount is NOT zero. The first version of this read
    `/proc/meminfo` and turned every failure into `0`, and zero is below every
    threshold: on a machine whose memory the kernel does not report, the pool
    blocked every build and exited 97 with "the build did not start". A gate
    that cannot see the constraint must not enforce it.

    @param meminfo_path: the file the memory is read from.
    @param key: the key to read, e.g. "MemAvailable".
    @return: the amount in GiB, or None when the machine does not say.
    """
    try:
        text = meminfo_path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return None
    for line in text.splitlines():
        if not line.startswith(f"{key}:"):
            continue
        fields = line.split()
        if len(fields) < 2:
            return 0
        try:
            kib = int(fields[1])
        except ValueError:
            return 0
        return kib // GIB_KB
    return None


def recorded_min_free_gib(root: pathlib.Path) -> str:
    """The threshold the budget record holds — beside the heaps it comes from.

    A daemon of `gradle.daemon.heap` plus `test.forks.module.shared` forks
    of `test.heap.module.shared`, with room for the rest of the daemon.

    @param root: the root of the checkout the record belongs to.
    @return: the recorded threshold, or an empty string when there is none.
    """
    try:
        text = (root / BUDGET_FILE).read_text(encoding="utf-8", errors="replace")
    except OSError:
        return ""
    found = []
    for line in text.splitlines():
        if line.startswith(f"{BUDGET_KEY}="):
            fields = line.split("=")
            found.append("".join(fields[1].split()) if len(fields) > 1 else "")
    return "\n".join(found)


def min_free_gib(env: dict[str, str], root: pathlib.Path, meminfo_path: pathlib.Path) -> int:
    """The free memory a build needs before it may start, in GiB.

    `SINGULARITY_GRADLE_MIN_FREE_GIB` overrides the recorded number for a
    machine that is not this one.

    A threshold that is not a number would make the arithmetic below fail and
    the pool wait forever. 16 GiB is the recorded default either way.

    A machine with less memory than the threshold cannot satisfy it: cap the
    threshold at HALF of what the machine has. An 8 GiB laptop asked for
    16 GiB free would wait for memory that can never be free, and the wait
    ends as a timeout that names slots — which is the wrong reason.

    Half, and not less: a quarter of the machine's memory would be reachable
    on every machine and would quietly weaken the guard everywhere — a 32 GiB
    box asked for 16 GiB free would have been let off with 8, and a build
    that dies halfway for want of memory is exactly what this gate is for.
    Half leaves every machine with 32 GiB or more at the recorded threshold,
    and asks a smaller machine only for what it can actually give.

    A threshold of zero would let a build start with no room at all, which is
    the failure the gate exists to prevent.

    @param env: the environment the script runs in.
    @param root: the root of the checkout the budget record belongs to.
    @param meminfo_path: the file the memory is read from.
    @return: the threshold in GiB.
    """
    override = env.get("SINGULARITY_GRADLE_MIN_FREE_GIB", "")
    recorded = recorded_min_free_gib(root)
    value = override if override else (recorded if recorded else str(DEFAULT_MIN_FREE_GIB))
    if not re.fullmatch(r"[0-9]+", value):
        value = str(DEFAULT_MIN_FREE_GIB)
    threshold = int(value)

    total = read_meminfo_gib(meminfo_path, "MemTotal")
    if total is not None and total > 0:
        cap = total // 2
        if cap < threshold:
            threshold = cap
    if threshold < 1:
        threshold = 1
    return threshold


def slot_lock_path(slots_dir: pathlib.Path, index: int) -> pathlib.Path:
    """The lock file of one slot.

    @param slots_dir: the directory the slot files live in.
    @param index: the number of the slot, counting from 1.
    @return: the path of the lock file.
    """
    return slots_dir / f"slot-{index}.lock"


def open_slot(path: pathlib.Path) -> int | None:
    """Open the lock file of a slot.

    @param path: the path of the lock file.
    @return: the descriptor, or None when the file cannot be opened.
    """
    try:
        return os.open(path, os.O_RDWR | os.O_CREAT, 0o666)
    except OSError:
        return None


def lock_slot(handle: int) -> bool:
    """Take the lock of a slot, without waiting for it.

    @param handle: the descriptor of the lock file.
    @return: whether the lock was taken.
    """
    try:
        fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except OSError:
        return False
    return True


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


def daemon_report(proc_root: pathlib.Path) -> tuple[int, int, int]:
    """What the daemons of this machine cost.

    @param proc_root: the directory the process information lives in.
    @return: the number of Gradle daemons, the number of Kotlin daemons, and
        the resident memory of both together in MiB.
    """
    gradle = 0
    kotlin = 0
    rss_kb = 0
    for pid_dir in sorted(proc_root.glob("[0-9]*")):
        try:
            raw = (pid_dir / "cmdline").read_bytes()
        except OSError:
            continue
        joined = raw.replace(b"\0", b" ").decode("utf-8", errors="replace")
        is_gradle = "GradleDaemon" in joined
        is_kotlin = "KotlinCompileDaemon" in joined
        if not is_gradle and not is_kotlin:
            continue
        if is_gradle:
            gradle += 1
        if is_kotlin:
            kotlin += 1
        rss_kb += vm_rss_kb(proc_root, pid_dir.name)
    return gradle, kotlin, rss_kb // 1024


def print_daemon_report(proc_root: pathlib.Path) -> None:
    """Print process memory independently of either slot pool."""
    gradle, kotlin, rss = daemon_report(proc_root)
    print(f"  Gradle daemons:  {gradle}")
    print(f"  Kotlin daemons:  {kotlin}")
    print(f"  JVM RSS:         {rss} MiB")


def run_child(argv: list[str], env: dict[str, str]) -> int:
    """Run the command the slot was taken for, and report its exit code.

    The child's exit code IS the result. The slot is not part of it: a command
    that exits 75 (its own "busy" code) must not be mistaken for "the slot was
    busy, run it again".

    @param argv: the command to run.
    @param env: the environment the command runs in.
    @return: the exit code of the command.
    """
    try:
        completed = subprocess.run(argv, env=env, close_fds=True)
    except OSError as error:
        print(f"gradle-slot: cannot run {argv[0]}: {error}", file=sys.stderr)
        return 127
    if completed.returncode < 0:
        # A command killed by a signal is reported the way a shell reports it.
        return 128 - completed.returncode
    return completed.returncode


def report_status(
    env: dict[str, str],
    slots_dir: str,
    slot_count: int,
    meminfo_path: pathlib.Path,
    root: pathlib.Path,
    proc_root: pathlib.Path,
) -> int:
    """Report what the pool looks like right now.

    Read-only — it takes no slot and leaves the pool exactly as it found it.

    @param env: the environment the script runs in.
    @param slots_dir: the directory the slot files live in.
    @param slot_count: how many slots the pool has.
    @param meminfo_path: the file the memory is read from.
    @param root: the root of the checkout the budget record belongs to.
    @param proc_root: the directory the process information lives in.
    @return: 0, or 1 when the slot directory cannot be used.
    """
    if slots_dir == "0" or env.get("GITHUB_ACTIONS", "") == "true":
        print(f"gradle-slot: the pool is disabled ({slots_dir})")
    else:
        directory = pathlib.Path(slots_dir)
        try:
            directory.mkdir(parents=True, exist_ok=True)
        except OSError as error:
            print(f"gradle-slot: cannot create the slot directory {slots_dir}: {error}",
                  file=sys.stderr)
            return 1
        held = 0
        for index in range(1, slot_count + 1):
            handle = open_slot(slot_lock_path(directory, index))
            if handle is None:
                continue
            if lock_slot(handle):
                print(f"  slot-{index}: free")
            else:
                print(f"  slot-{index}: HELD")
                held += 1
            os.close(handle)
        print(f"gradle-slot: {held} of {slot_count} slots held")
        available = read_meminfo_gib(meminfo_path, "MemAvailable")
        needed = min_free_gib(env, root, meminfo_path)
        print(f"  free memory:    {'' if available is None else available} GiB "
              f"(a build needs {needed} GiB)")

    print_daemon_report(proc_root)
    return 0


def _waiting_message(
    busy: int,
    starved: int,
    slot_count: int,
    available: int | None,
    needed: int,
    wait_secs: int,
) -> str:
    """Why the pool is waiting — the facts of this round.

    @param busy: how many slots other builds hold.
    @param starved: how many slots are free but cannot be used for want of memory.
    @param slot_count: how many slots the pool has.
    @param available: the memory the machine reports, in GiB.
    @param needed: the memory a build needs, in GiB.
    @param wait_secs: how long the pool waits.
    @return: the line to print.
    """
    plural = "" if starved == 1 else "s"
    if starved and busy:
        return (
            f"gradle-slot: other builds hold {busy} of the {slot_count} slots, and the "
            f"{starved} free slot{plural} cannot be used yet: only {available} GiB of "
            f"memory is available and a build needs {needed} GiB — waiting (up to "
            f"{wait_secs}s)"
        )
    if starved:
        return (
            f"gradle-slot: a slot is free, but only {available} GiB of memory is available "
            f"and a build needs {needed} GiB — waiting (up to {wait_secs}s)"
        )
    return (
        f"gradle-slot: all {slot_count} slots are busy, waiting for a free one "
        f"(up to {wait_secs}s)"
    )


def _gave_up_message(
    busy: int,
    starved: int,
    slot_count: int,
    available: int | None,
    needed: int,
    wait_secs: int,
) -> str:
    """Why the pool gave up — the facts of the last round.

    @param busy: how many slots other builds hold.
    @param starved: how many slots are free but cannot be used for want of memory.
    @param slot_count: how many slots the pool has.
    @param available: the memory the machine reports, in GiB.
    @param needed: the memory a build needs, in GiB.
    @param wait_secs: how long the pool waited.
    @return: the line to print.
    """
    plural = "" if starved == 1 else "s"
    if starved and busy:
        return (
            f"gradle-slot: other builds held {busy} of the {slot_count} slots, and the "
            f"{starved} free slot{plural} could not be used: only {available} GiB of "
            f"memory was available and a build needs {needed} GiB — the build did not start"
        )
    if starved:
        return (
            f"gradle-slot: a slot was free, but only {available} GiB of memory was "
            f"available and a build needs {needed} GiB — the build did not start"
        )
    return (
        f"gradle-slot: all {slot_count} slots were busy for {wait_secs}s — the build did "
        f"not start"
    )


def run_in_pool(
    argv: list[str],
    env: dict[str, str],
    slots_dir: str,
    slot_count: int,
    wait_secs: int,
    meminfo_path: pathlib.Path,
    root: pathlib.Path,
    clock: Callable[[], float] = time.monotonic,
    sleep: Callable[[float], None] = time.sleep,
) -> int:
    """Take a slot, run the command in it, and give the slot back.

    @param argv: the command to run.
    @param env: the environment the command runs in.
    @param slots_dir: the directory the slot files live in.
    @param slot_count: how many slots the pool has.
    @param wait_secs: how long to wait for a free slot.
    @param meminfo_path: the file the memory is read from.
    @param root: the root of the checkout the budget record belongs to.
    @param clock: what tells the time, in seconds.
    @param sleep: how the script waits between two rounds.
    @return: the exit code of the command, or 97 when the wait timed out.
    """
    directory = pathlib.Path(slots_dir)
    try:
        directory.mkdir(parents=True, exist_ok=True)
    except OSError as error:
        print(f"gradle-slot: cannot create the slot directory {slots_dir}: {error}",
              file=sys.stderr)
        return 1

    needed = min_free_gib(env, root, meminfo_path)
    deadline = clock() + wait_secs
    announced = False
    available: int | None = None
    busy = 0
    starved = 0

    while True:
        # How the pool looks right now: how many slots other builds hold, and
        # how many are free but cannot be used for want of memory. Both facts
        # belong in the message — a pool where every slot is busy and a pool
        # where a slot is free but the machine has no room for a build are
        # different problems, and a message that names only one of them sends
        # the reader looking for the wrong one.
        busy = 0
        starved = 0
        for index in range(1, slot_count + 1):
            handle = open_slot(slot_lock_path(directory, index))
            if handle is None:
                print(f"gradle-slot: cannot open the slot lock "
                      f"{slot_lock_path(directory, index)}", file=sys.stderr)
                return 1
            if not lock_slot(handle):
                os.close(handle)
                busy += 1
                continue

            # A free slot is not a free machine. The build that is about to start
            # needs its daemon and its forks, and a build that starts without
            # room for them dies halfway instead of at the start.
            #
            # A memory reading the machine does not give is NOT a reading of
            # zero: an unknown amount is not a constraint, and a gate that
            # cannot see the constraint must not enforce it.
            available = read_meminfo_gib(meminfo_path, "MemAvailable")
            if available is not None and available < needed:
                os.close(handle)
                starved += 1
                continue

            # The lock stays with THIS process while the child runs: the slot is
            # held for as long as the build is, and the child does not inherit
            # the descriptor, so the daemon cannot hold the slot for its life.
            child_env = dict(env)
            child_env["SINGULARITY_GRADLE_SLOT_HELD"] = "1"
            try:
                return run_child(argv, child_env)
            finally:
                os.close(handle)

        if clock() >= deadline:
            # The reason the pool waited is the reason the reader needs. A wait for
            # memory and a wait for a slot are different problems, and the message
            # used to name the slots in both cases — so a machine that had a free
            # slot and too little RAM was sent looking for a busy lock.
            print(
                _gave_up_message(busy, starved, slot_count, available, needed, wait_secs),
                file=sys.stderr,
            )
            return SLOT_TIMEOUT

        # One message, not one every five seconds: a per-iteration notice turns a
        # two-minute wait into a wall of identical lines.
        if not announced:
            print(
                _waiting_message(busy, starved, slot_count, available, needed, wait_secs),
                file=sys.stderr,
            )
            announced = True
        sleep(5)


def main(argv: list[str] | None = None) -> int:
    """Run a command while holding one of the machine's slots.

    @param argv: the command line arguments; the first one may be "--status".
    @return: the exit code of the command, 0 for --status, or 97 when the wait
        for a free slot timed out.
    """
    args = list(sys.argv[1:] if argv is None else argv)
    if args == ["--jvm-status"]:
        print_daemon_report(DEFAULT_PROC_ROOT)
        return 0
    print("gradle-slot: LEGACY pool, not the Gradle execution semaphore; use ./gw --heavy-status",
          file=sys.stderr)
    env = dict(os.environ)
    root = pathlib.Path(__file__).resolve().parent.parent
    slots_dir = slots_dir_of(env)
    slot_count = int_from_env(env, "SINGULARITY_GRADLE_SLOT_COUNT", DEFAULT_SLOT_COUNT)
    wait_secs = int_from_env(env, "SINGULARITY_GRADLE_SLOT_WAIT_SECS", DEFAULT_WAIT_SECS)
    meminfo_path = pathlib.Path(env.get("SINGULARITY_MEMINFO_FILE", "") or "/proc/meminfo")

    if args[:1] == ["--status"]:
        return report_status(env, slots_dir, slot_count, meminfo_path, root,
                             DEFAULT_PROC_ROOT)

    # 1. A nested call: an outer process already holds a slot. Take a second one?
    #    No — three parents would each hold a slot and wait for their children to
    #    take one, and the pool would deadlock on itself.
    if env.get("SINGULARITY_GRADLE_SLOT_HELD", "") == "1":
        return run_child(args, env)

    # 2. CI: one checkout per runner, but the jobs on it run in parallel — they
    #    would fight over slots that exist for a different reason.
    if slots_dir == "0" or env.get("GITHUB_ACTIONS", "") == "true":
        return run_child(args, env)

    return run_in_pool(args, env, slots_dir, slot_count, wait_secs, meminfo_path, root)


if __name__ == "__main__":
    raise SystemExit(main())
