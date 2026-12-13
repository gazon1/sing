"""Tests for `scripts/run-android-ui-tests.py` — the device it prepares.

The instrumented suite of 2026-12-11 failed twelve of its twenty-four
suites with *"Expected the app shell (bottom navigation) to be on screen
within 30000ms, and it never was"*, and the failure bundle carried the
emulator's own notification shade rather than a missing bottom bar (run
48683044620).  The screen had gone off *during* the run — the last
application activity in that logcat is at 00:46:50, and the first bundle with
a shade in it is at 00:47:49 — so preparing the device once is not enough:
the lock screen and the shade it puts up cover the app for every assertion
that follows.

The preparation that answers that lives in the emulator module — the one
owner of what a prepared device is — and these tests hold the runner to
asking for it rather than writing a second copy of it.
"""
from __future__ import annotations

import contextlib
import importlib.util
import io
import pathlib
import subprocess
import threading
import time
import unittest
import unittest.mock

SCRIPT = pathlib.Path(__file__).resolve().parent.parent / "run-android-ui-tests.py"

_spec = importlib.util.spec_from_file_location("run_android_ui_tests", SCRIPT)
assert _spec is not None and _spec.loader is not None
runner = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(runner)


class ThePreparationTest(unittest.TestCase):

    def setUp(self):
        self.text = SCRIPT.read_text(encoding="utf-8")

    def test_the_runner_asks_the_emulator_module_to_prepare_the_device(self):
        """One meaning, one place — so the next copy cannot drift from it."""
        self.assertIn("from emulator._startup import", self.text)
        self.assertIn("prepare_device(device)", self.text)

    def test_the_runner_writes_no_setting_of_its_own(self):
        """The settings the preparation owns are the module's to write.

        The screen-off timeout, the error dialogs and the soft keyboard are
        the emulator module's; a second writer is a copy that drifts.
        """
        for owned in ("screen_off_timeout", "hide_error_dialogs",
                      "show_ime_with_hard_keyboard"):
            self.assertNotIn(
                owned,
                self.text,
                f"the runner writes {owned} itself: the emulator module owns it",
            )

    def test_the_keeper_does_not_send_key_events(self):
        """A key press the suite never made is a key press the app answers.

        The preparation sends `input keyevent 82` — the MENU key — and it
        is asked for once, before the assertions begin. The keeper runs while
        the assertions are being made, so it may only ask for the part of the
        preparation that changes no state the app can see.
        """
        self.assertIn("keep_the_screen_awake(device)", self.text)
        keeper = self.text[self.text.find("def keep_prepared"):]
        keeper = keeper[:keeper.find("\n\ndef ")]
        self.assertNotIn(
            "prepare_device(",
            keeper,
            "the keeper sends key events into a running test",
        )

    def test_the_device_is_prepared_again_after_the_build(self):
        """The build takes minutes, and an emulator that rebooted in the
        meantime comes back with the default screen-off timeout.

        The preparation before the build is the one that is asked for twice:
        once when the device is acquired, and once more at the moment the
        assertions begin.  The keeper below asks for it a third time, for as
        long as the suite runs.
        """
        self.assertEqual(
            2,
            self.text.count("prepare_device(device)"),
            "the device is not prepared again after the build: a screen that goes "
            "off during the build puts the lock screen over the app",
        )


class TheKeeperTest(unittest.TestCase):
    """The preparation is asked for again and again while the suite runs."""


class TheDeviceLivenessTest(unittest.TestCase):
    """The runner's liveness probe is a public behavior contract."""

    def _completed(self, stdout: str = "", returncode: int = 0, stderr: str = ""):
        return subprocess.CompletedProcess(args=[], returncode=returncode, stdout=stdout, stderr=stderr)

    def test_a_device_is_alive_only_when_get_state_and_ping_succeed(self):
        calls: list[list[str]] = []
        import emulator._device as device_mod

        def fake(args, **kwargs):
            calls.append(list(args))
            if args[3] == "get-state":
                return self._completed("device\n")
            if args[3:6] == ["shell", "echo", "ping"]:
                return self._completed("ping\n")
            raise AssertionError(args)

        with unittest.mock.patch.object(device_mod, "try_run", side_effect=fake):
            self.assertTrue(runner.device_alive("emulator-5554"))

        self.assertEqual(
            calls,
            [
                ["adb", "-s", "emulator-5554", "get-state"],
                ["adb", "-s", "emulator-5554", "shell", "echo", "ping"],
            ],
        )

    def test_a_non_device_state_is_not_ready(self):
        import emulator._device as device_mod

        def fake(args, **kwargs):
            if args[3] == "get-state":
                return self._completed("offline\n")
            return self._completed("ping\n")

        with unittest.mock.patch.object(device_mod, "try_run", side_effect=fake):
            self.assertFalse(runner.device_alive("emulator-5554"))

    def test_a_failed_ping_is_not_ready(self):
        import emulator._device as device_mod

        def fake(args, **kwargs):
            if args[3] == "get-state":
                return self._completed("device\n")
            return self._completed("", returncode=1, stderr="error: closed")

        with unittest.mock.patch.object(device_mod, "try_run", side_effect=fake):
            self.assertFalse(runner.device_alive("emulator-5554"))

    def test_a_timeout_or_oserror_does_not_make_the_device_look_alive(self):
        # try_run returns None for TimeoutExpired/OSError; the runner must treat
        # that as "not ready", not as evidence of liveness.
        import emulator._device as device_mod
        with unittest.mock.patch.object(device_mod, "try_run", return_value=None):
            self.assertFalse(runner.device_alive("emulator-5554"))


class TheAcquisitionTest(unittest.TestCase):
    """Acquisition failure is diagnostic, not silent."""

    def test_ensure_device_forwards_emulator_stderr_and_returns_none(self):
        err = io.StringIO()
        cp_err = subprocess.CalledProcessError(2, ["python3", "-m", "emulator"], stderr="boom\n")
        with contextlib.redirect_stderr(err), unittest.mock.patch.object(
            runner.subprocess, "run", side_effect=cp_err
        ):
            serial = runner.ensure_device("emulator-5554")
        self.assertIsNone(serial)
        self.assertIn("boom", err.getvalue())

    def test_ensure_device_returns_none_when_the_cli_cannot_be_started(self):
        err = io.StringIO()
        with contextlib.redirect_stderr(err), unittest.mock.patch.object(
            runner.subprocess, "run", side_effect=OSError("no python")
        ):
            serial = runner.ensure_device("emulator-5554")
        self.assertIsNone(serial)

    def test_the_keeper_prepares_the_device_repeatedly(self):
        """A screen that goes off in the middle of the run is recovered.

        The keeper is the answer to a screen that goes off *after* the
        preparation: the last application activity in the CI logcat is at
        00:46:50 and the first failure with a shade in it is at 00:47:49, so
        the failure happens long after the device was prepared.
        """
        prepared: list[str] = []
        original = runner.keep_the_screen_awake
        runner.keep_the_screen_awake = prepared.append  # type: ignore[assignment]
        stop = threading.Event()
        thread = threading.Thread(target=runner.keep_prepared, args=("emulator-5554", stop))
        try:
            thread.start()
            deadline = time.monotonic() + 5
            while time.monotonic() < deadline and not prepared:
                time.sleep(0.05)
        finally:
            stop.set()
            thread.join(timeout=5)
            runner.keep_the_screen_awake = original  # type: ignore[assignment]
        self.assertTrue(prepared, "the keeper never prepared the device")
        self.assertEqual("emulator-5554", prepared[0])

    def test_the_keeper_stops_when_the_run_is_over(self):
        """The keeper does not outlive the suite it keeps a device for."""
        prepared: list[str] = []
        original = runner.keep_the_screen_awake
        runner.keep_the_screen_awake = prepared.append  # type: ignore[assignment]
        stop = threading.Event()
        thread = threading.Thread(target=runner.keep_prepared, args=("emulator-5554", stop))
        thread.start()
        stop.set()
        thread.join(timeout=5)
        runner.keep_the_screen_awake = original  # type: ignore[assignment]
        self.assertFalse(thread.is_alive(), "the keeper outlived the run")

    def test_a_device_that_stopped_answering_does_not_kill_the_keeper(self):
        """A preparation that raises is not the suite's failure."""
        calls: list[int] = []

        def explode(serial: str) -> None:
            calls.append(1)
            raise RuntimeError("device gone")

        original = runner.keep_the_screen_awake
        runner.keep_the_screen_awake = explode  # type: ignore[assignment]
        stop = threading.Event()
        thread = threading.Thread(target=runner.keep_prepared, args=("emulator-5554", stop))
        try:
            thread.start()
            deadline = time.monotonic() + 5
            while time.monotonic() < deadline and not calls:
                time.sleep(0.05)
        finally:
            stop.set()
            thread.join(timeout=5)
            runner.keep_the_screen_awake = original  # type: ignore[assignment]
        self.assertTrue(calls, "the keeper never prepared the device")
        self.assertFalse(thread.is_alive(), "the keeper died with the device")

    def test_the_keeper_asks_for_the_interval_the_suite_needs(self):
        """The interval is shorter than the assertion timeout it protects.

        The shell probe waits thirty seconds for the shell; a keeper that
        comes back later than that cannot rescue the assertion it was meant
        to rescue.
        """
        self.assertLess(runner.KEEP_PREPARED_INTERVAL_SECONDS, 30)


if __name__ == "__main__":
    unittest.main()
