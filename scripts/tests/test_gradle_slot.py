"""Tests for scripts/gradle-slot.py — the pool that waits for memory.

The pool counts builds and reads the machine's free memory. The reading is a
GUARD: a build that starts without room for its daemon and its forks dies
halfway, when the forks cannot get their heap — which is later and harder to
read than a build that never started.

Two things went wrong with that guard, and both are silent:

* a memory the machine would not report was read as ZERO, and zero is below
  every threshold — so on such a machine the pool blocked every build and
  exited 97 with "the build did not start";
* the threshold was absolute, so a machine with less memory than the threshold
  could never satisfy it and waited for memory that could never be free.

And one thing was wrong with the message: the timeout always named the SLOTS,
even when the memory was what blocked the build. A reader sent looking for a
busy lock does not find one.

The tests drive the script the way a caller does — through the environment it
reads — and never touch a real daemon: the memory comes from a file the test
writes, and the slots are lock files in a temporary directory.
"""

import fcntl
import importlib.util
import io
import os
import pathlib
import subprocess
import sys
import tempfile
import unittest
from contextlib import redirect_stderr

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
SCRIPT = ROOT / "scripts" / "gradle-slot.py"

_spec = importlib.util.spec_from_file_location("gradle_slot", SCRIPT)
gradle_slot = importlib.util.module_from_spec(_spec)
gradle_slot.__name__ = "gradle_slot"
gradle_slot.__file__ = str(SCRIPT)
sys.modules["gradle_slot"] = gradle_slot  # must precede exec_module
_spec.loader.exec_module(gradle_slot)

#: The kernel's units are kB: 1 GiB is 1048576 of them.
GIB = 1024 * 1024


def pool_env() -> dict[str, str]:
    """The environment the pool runs in, with its opt-outs taken away.

    The pool has two ways to switch itself off: `SINGULARITY_GRADLE_SLOTS_DIR=0`
    and `GITHUB_ACTIONS=true` (one checkout per runner, the jobs on it share it).
    Both are deliberate, and both are in force on a CI runner — where these
    tests are run too. Without removing them the script never reaches the
    arithmetic these tests are about: it runs the command and exits 0, and the
    test says "the guard did not guard" about a guard that was switched off.

    A test that measures the pool has to switch the pool on.
    """
    env = dict(os.environ)
    for opt_out in ("GITHUB_ACTIONS", "SINGULARITY_GRADLE_SLOT_HELD"):
        env.pop(opt_out, None)
    return env


def meminfo(total_gib: float, available_gib: float) -> str:
    """The contents of a /proc/meminfo that reports the given amounts."""
    return (
        f"MemTotal:       {int(total_gib * GIB)} kB\n"
        f"MemAvailable:   {int(available_gib * GIB)} kB\n"
    )


class FakeClock:
    """A clock that only moves when it is asked."""

    def __init__(self) -> None:
        self.now = 0.0

    def __call__(self) -> float:
        value = self.now
        self.now += 1.0
        return value


class MemoryReadingTest(unittest.TestCase):
    """What the pool does when it knows the memory, and when it does not."""

    def _run(self, content: str | None, **env_extra: str) -> subprocess.CompletedProcess:
        env = pool_env()
        env["SINGULARITY_GRADLE_SLOT_WAIT_SECS"] = "0"
        env["SINGULARITY_GRADLE_MIN_FREE_GIB"] = "16"
        with tempfile.TemporaryDirectory() as slots:
            env["SINGULARITY_GRADLE_SLOTS_DIR"] = slots
            if content is None:
                env["SINGULARITY_MEMINFO_FILE"] = str(
                    pathlib.Path(slots) / "there-is-no-meminfo-here"
                )
            else:
                path = pathlib.Path(slots) / "meminfo"
                path.write_text(content, encoding="utf-8")
                env["SINGULARITY_MEMINFO_FILE"] = str(path)
            env.update(env_extra)
            return subprocess.run(
                [sys.executable, str(SCRIPT), "true"],
                env=env,
                capture_output=True,
                text=True,
                check=False,
            )

    def test_an_unknown_memory_does_not_block_the_build(self):
        """A reading the machine does not give is not a reading of zero.

        The first version turned every failure into `0`, and `0` is below every
        threshold: the pool then blocked every build on such a machine and
        exited 97 — a gate that cannot see the constraint must not enforce it.
        """
        result = self._run(None)
        self.assertEqual(
            result.returncode,
            0,
            "a machine whose memory cannot be read must not have its builds "
            f"blocked; stderr was: {result.stderr}",
        )

    def test_too_little_memory_blocks_the_build(self):
        """The guard still guards: a machine with 3 GiB free does not get a
        build that needs 16."""
        result = self._run(meminfo(total_gib=64, available_gib=3))
        self.assertEqual(result.returncode, 97)

    def test_the_timeout_names_the_memory_when_the_memory_blocked(self):
        """The message has to name the reason, or the reader goes looking for
        a busy lock that is not there."""
        result = self._run(meminfo(total_gib=64, available_gib=3))
        self.assertIn("memory", result.stderr)
        self.assertNotIn("slots were busy", result.stderr)

    def test_the_threshold_is_capped_by_what_the_machine_has(self):
        """A machine with 8 GiB cannot have 16 GiB free, and asking it to is
        a wait for memory that can never be free."""
        result = self._run(meminfo(total_gib=8, available_gib=4))
        self.assertEqual(
            result.returncode,
            0,
            "the threshold must be capped by what the machine can give; "
            f"stderr was: {result.stderr}",
        )

    def test_a_machine_with_room_keeps_the_recorded_threshold(self):
        """The cap is for the machine that cannot give the threshold — not for
        every machine.

        A cap of a quarter of the machine's memory would have let a 32 GiB box
        start a build with 9 GiB free, although the recorded threshold is
        16 GiB — and a build that dies halfway for want of memory is what this
        gate exists to prevent.
        """
        result = self._run(meminfo(total_gib=32, available_gib=9))
        self.assertEqual(
            result.returncode,
            97,
            "a machine with 32 GiB in total must still be asked for the "
            f"recorded 16 GiB; stderr was: {result.stderr}",
        )

    def test_enough_memory_starts_the_build(self):
        result = self._run(meminfo(total_gib=64, available_gib=40))
        self.assertEqual(result.returncode, 0)


class SlotPoolTest(unittest.TestCase):
    """The pool itself: the slots, the wait, and the exit code."""

    def _env(self, slots: pathlib.Path) -> dict[str, str]:
        env = pool_env()
        env["SINGULARITY_GRADLE_SLOTS_DIR"] = str(slots)
        env["SINGULARITY_GRADLE_SLOT_WAIT_SECS"] = "0"
        env["SINGULARITY_GRADLE_MIN_FREE_GIB"] = "16"
        env["SINGULARITY_MEMINFO_FILE"] = str(slots / "meminfo")
        (slots / "meminfo").write_text(meminfo(total_gib=64, available_gib=40),
                                       encoding="utf-8")
        return env

    def test_a_busy_pool_names_the_slots(self):
        """The timeout names the slots when the SLOTS are what blocked the build."""
        with tempfile.TemporaryDirectory() as directory:
            slots = pathlib.Path(directory)
            env = self._env(slots)
            env["SINGULARITY_GRADLE_SLOT_COUNT"] = "2"
            held = []
            try:
                for index in (1, 2):
                    handle = (slots / f"slot-{index}.lock").open("w")
                    fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
                    held.append(handle)
                result = subprocess.run(
                    [sys.executable, str(SCRIPT), "true"],
                    env=env,
                    capture_output=True,
                    text=True,
                    check=False,
                )
            finally:
                for handle in held:
                    fcntl.flock(handle, fcntl.LOCK_UN)
                    handle.close()
        self.assertEqual(result.returncode, 97)
        self.assertIn("slots were busy", result.stderr)
        self.assertNotIn("memory", result.stderr)

    def test_the_exit_code_of_the_command_is_the_result(self):
        """The slot is not part of the verdict: the command's own code is."""
        with tempfile.TemporaryDirectory() as directory:
            env = self._env(pathlib.Path(directory))
            result = subprocess.run(
                [sys.executable, str(SCRIPT), "sh", "-c", "exit 42"],
                env=env,
                capture_output=True,
                text=True,
                check=False,
            )
        self.assertEqual(result.returncode, 42)

    def test_a_nested_call_takes_no_slot(self):
        """An outer process already holds a slot: taking a second one would
        let the pool deadlock on itself."""
        with tempfile.TemporaryDirectory() as directory:
            slots = pathlib.Path(directory)
            env = self._env(slots)
            env["SINGULARITY_GRADLE_SLOT_HELD"] = "1"
            held = []
            try:
                for index in (1, 2, 3):
                    handle = (slots / f"slot-{index}.lock").open("w")
                    fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
                    held.append(handle)
                result = subprocess.run(
                    [sys.executable, str(SCRIPT), "true"],
                    env=env,
                    capture_output=True,
                    text=True,
                    check=False,
                )
            finally:
                for handle in held:
                    fcntl.flock(handle, fcntl.LOCK_UN)
                    handle.close()
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_the_pool_can_be_switched_off(self):
        """`SINGULARITY_GRADLE_SLOTS_DIR=0` is the explicit opt-out."""
        with tempfile.TemporaryDirectory() as directory:
            env = pool_env()
            env["SINGULARITY_GRADLE_SLOTS_DIR"] = "0"
            env["SINGULARITY_MEMINFO_FILE"] = str(pathlib.Path(directory) / "meminfo")
            result = subprocess.run(
                [sys.executable, str(SCRIPT), "true"],
                env=env,
                capture_output=True,
                text=True,
                check=False,
            )
        self.assertEqual(result.returncode, 0, result.stderr)


class WaitingTest(unittest.TestCase):
    """The wait itself, with a clock that only the test controls."""

    def _run_pool(self, content: str, wait_secs: int = 2,
                    hold: bool = True) -> tuple[int, str]:
        with tempfile.TemporaryDirectory() as directory:
            slots = pathlib.Path(directory)
            meminfo_path = slots / "meminfo"
            meminfo_path.write_text(content, encoding="utf-8")
            env = pool_env()
            env["SINGULARITY_GRADLE_SLOT_COUNT"] = "2"
            env["SINGULARITY_GRADLE_MIN_FREE_GIB"] = "16"
            held = []
            try:
                for index in (1, 2):
                    handle = (slots / f"slot-{index}.lock").open("w")
                    if hold:
                        fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
                    held.append(handle)
                stderr = io.StringIO()
                with redirect_stderr(stderr):
                    code = gradle_slot.run_in_pool(
                        ["true"],
                        env,
                        str(slots),
                        2,
                        wait_secs,
                        meminfo_path,
                        ROOT,
                        clock=FakeClock(),
                        sleep=lambda seconds: None,
                    )
            finally:
                for handle in held:
                    fcntl.flock(handle, fcntl.LOCK_UN)
                    handle.close()
            return code, stderr.getvalue()

    def test_the_wait_is_announced_once(self):
        """One message, not one every five seconds: a per-iteration notice
        turns a two-minute wait into a wall of identical lines."""
        code, stderr = self._run_pool(meminfo(total_gib=64, available_gib=40))
        self.assertEqual(code, 97)
        self.assertEqual(stderr.count("waiting for a free one"), 1)
        self.assertIn("slots were busy", stderr)

    def test_a_wait_for_memory_is_announced_as_a_wait_for_memory(self):
        """A wait for memory and a wait for a slot are different problems."""
        code, stderr = self._run_pool(meminfo(total_gib=64, available_gib=3), hold=False)
        self.assertEqual(code, 97)
        self.assertIn("memory", stderr)
        self.assertNotIn("slots were busy", stderr)


class MixedPoolTest(unittest.TestCase):
    """One slot busy, one free — and the free one unusable for want of memory.

    A pool that waits has two possible reasons: a slot another build holds,
    and a slot that is free but that the machine has no room for. When both
    hold at once, the message has to name both — a reader sent after the
    busy lock alone never learns that the machine was the problem.

    And the wait is a wait: when the memory comes back, the free slot
    becomes usable and the build runs.
    """

    def _mixed(self, wait_secs: int, free_memory: bool) -> tuple[int, str]:
        """Run the pool with slot-1 held by the test and slot-2 free.

        @param wait_secs: how long the pool waits for a slot.
        @param free_memory: whether the memory comes back while the pool waits.
        @return: the exit code and what the pool said.
        """
        with tempfile.TemporaryDirectory() as directory:
            slots = pathlib.Path(directory)
            meminfo_path = slots / "meminfo"
            meminfo_path.write_text(meminfo(total_gib=64, available_gib=3),
                                    encoding="utf-8")
            env = pool_env()
            env["SINGULARITY_GRADLE_MIN_FREE_GIB"] = "16"
            handle = (slots / "slot-1.lock").open("w")
            fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
            stderr = io.StringIO()

            def sleep(seconds: float) -> None:
                """The memory comes back while the pool waits."""
                if free_memory:
                    meminfo_path.write_text(meminfo(total_gib=64, available_gib=40),
                                            encoding="utf-8")

            try:
                with redirect_stderr(stderr):
                    code = gradle_slot.run_in_pool(
                        ["true"],
                        env,
                        str(slots),
                        2,
                        wait_secs,
                        meminfo_path,
                        ROOT,
                        clock=FakeClock(),
                        sleep=sleep,
                    )
            finally:
                fcntl.flock(handle, fcntl.LOCK_UN)
                handle.close()
            return code, stderr.getvalue()

    def test_the_message_names_the_busy_slot_and_the_memory(self):
        """Both facts, or the reader is sent looking for the wrong one."""
        code, stderr = self._mixed(wait_secs=2, free_memory=False)
        self.assertEqual(code, 97, stderr)
        self.assertIn("other builds held 1 of the 2 slots", stderr)
        self.assertIn("memory", stderr)

    def test_the_build_starts_when_the_memory_comes_back(self):
        """The pool waits for memory the way it waits for a slot — and runs
        the build as soon as the machine has the room."""
        code, stderr = self._mixed(wait_secs=60, free_memory=True)
        self.assertEqual(code, 0, stderr)
        self.assertIn("other builds hold 1 of the 2 slots", stderr)


class StatusTest(unittest.TestCase):
    """What the status says about the pool."""

    def _status(self) -> subprocess.CompletedProcess:
        env = pool_env()
        with tempfile.TemporaryDirectory() as directory:
            slots = pathlib.Path(directory)
            env["SINGULARITY_GRADLE_SLOTS_DIR"] = str(slots)
            env["SINGULARITY_GRADLE_SLOT_COUNT"] = "3"
            env["SINGULARITY_MEMINFO_FILE"] = str(slots / "meminfo")
            (slots / "meminfo").write_text(meminfo(total_gib=64, available_gib=40),
                                           encoding="utf-8")
            return subprocess.run(
                [sys.executable, str(SCRIPT), "--status"],
                env=env,
                capture_output=True,
                text=True,
                check=False,
            )

    def test_the_status_names_every_slot(self):
        result = self._status()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("LEGACY pool", result.stderr)
        for index in (1, 2, 3):
            self.assertIn(f"slot-{index}: free", result.stdout)
        self.assertIn("gradle-slot: 0 of 3 slots held", result.stdout)

    def test_the_status_reports_the_memory_and_the_daemons(self):
        result = self._status()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("free memory:    40 GiB (a build needs 16 GiB)", result.stdout)
        self.assertIn("Gradle daemons:", result.stdout)
        self.assertIn("Kotlin daemons:", result.stdout)
        self.assertIn("JVM RSS:", result.stdout)

    def test_jvm_status_does_not_open_the_legacy_pool(self):
        with tempfile.TemporaryDirectory() as tmp:
            slots = pathlib.Path(tmp) / "unused-pool"
            env = pool_env()
            env["SINGULARITY_GRADLE_SLOTS_DIR"] = str(slots)
            result = subprocess.run(
                [sys.executable, str(SCRIPT), "--jvm-status"], env=env,
                capture_output=True, text=True, check=False,
            )
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn("JVM RSS:", result.stdout)
            self.assertNotIn("slots held", result.stdout)
            self.assertFalse(slots.exists())


class ThresholdTest(unittest.TestCase):
    """The arithmetic of the threshold, read from the budget record."""

    def test_an_unknown_meminfo_is_not_zero(self):
        """A gate that cannot see the constraint must not enforce it."""
        missing = pathlib.Path(tempfile.gettempdir()) / "there-is-no-meminfo-here"
        self.assertIsNone(gradle_slot.read_meminfo_gib(missing, "MemAvailable"))

    def test_the_recorded_threshold_is_read_from_the_budget_record(self):
        """The number lives beside the heaps it is derived from."""
        self.assertEqual(gradle_slot.recorded_min_free_gib(ROOT), "16")

    def test_a_threshold_that_is_not_a_number_falls_back_to_the_default(self):
        """A threshold that is not a number would make the arithmetic fail."""
        with tempfile.TemporaryDirectory() as directory:
            root = pathlib.Path(directory)
            (root / "config" / "docs").mkdir(parents=True)
            (root / "config" / "docs" / "gradle-memory-budget.properties").write_text(
                "gradle.slot.min.free.gib=lots\n", encoding="utf-8"
            )
            meminfo_path = root / "meminfo"
            meminfo_path.write_text(meminfo(total_gib=64, available_gib=40),
                                    encoding="utf-8")
            self.assertEqual(gradle_slot.min_free_gib({}, root, meminfo_path), 16)

    def test_the_threshold_is_capped_at_half_of_the_machine(self):
        """An 8 GiB machine asked for 16 GiB free would wait for memory that
        can never be free."""
        with tempfile.TemporaryDirectory() as directory:
            root = pathlib.Path(directory)
            meminfo_path = pathlib.Path(directory) / "meminfo"
            meminfo_path.write_text(meminfo(total_gib=8, available_gib=4),
                                    encoding="utf-8")
            self.assertEqual(gradle_slot.min_free_gib({}, root, meminfo_path), 4)

    def test_the_environment_overrides_the_recorded_threshold(self):
        with tempfile.TemporaryDirectory() as directory:
            root = pathlib.Path(directory)
            meminfo_path = pathlib.Path(directory) / "meminfo"
            meminfo_path.write_text(meminfo(total_gib=64, available_gib=40),
                                    encoding="utf-8")
            env = {"SINGULARITY_GRADLE_MIN_FREE_GIB": "24"}
            self.assertEqual(gradle_slot.min_free_gib(env, root, meminfo_path), 24)


class PoolLocationTest(unittest.TestCase):
    """Where the slot files live."""

    def test_the_pool_is_off_when_the_directory_is_zero(self):
        self.assertEqual(gradle_slot.slots_dir_of({"SINGULARITY_GRADLE_SLOTS_DIR": "0"}),
                         "0")

    def test_the_pool_lives_in_the_runtime_directory(self):
        env = {"XDG_RUNTIME_DIR": "/run/user/1000"}
        self.assertEqual(
            gradle_slot.slots_dir_of(env), "/run/user/1000/singularity-gradle-slots"
        )

    def test_the_pool_falls_back_to_tmp(self):
        self.assertEqual(gradle_slot.slots_dir_of({}), "/tmp/singularity-gradle-slots")


if __name__ == "__main__":
    unittest.main()
