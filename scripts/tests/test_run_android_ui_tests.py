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
        for owned in ("screen_off_timeout", "hide_error_dialogs", "show_ime_with_hard_keyboard"):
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
        keeper = self.text[self.text.find("def keep_prepared") :]
        keeper = keeper[: keeper.find("\n\ndef ")]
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


class TheDeviceLivenessTest(unittest.TestCase):
    """The runner's liveness probe is a public behavior contract."""

    def _completed(self, stdout: str = "", returncode: int = 0, stderr: str = ""):
        return subprocess.CompletedProcess(
            args=[], returncode=returncode, stdout=stdout, stderr=stderr
        )

    def test_a_device_is_alive_only_when_get_state_and_ping_match_exactly(self):
        calls: list[dict] = []

        def fake_run(args, **kwargs):
            calls.append({"args": list(args), "timeout": kwargs.get("timeout")})
            if args[:4] == ["adb", "-s", "emulator-5554", "get-state"]:
                return self._completed("device\n")
            if args[:6] == ["adb", "-s", "emulator-5554", "shell", "echo", "ping"]:
                return self._completed("ping\n")
            raise AssertionError(args)

        with unittest.mock.patch("emulator._device.subprocess.run", side_effect=fake_run):
            self.assertTrue(runner.device_alive("emulator-5554"))

        self.assertEqual(
            [c["args"] for c in calls],
            [
                ["adb", "-s", "emulator-5554", "get-state"],
                ["adb", "-s", "emulator-5554", "shell", "echo", "ping"],
            ],
        )
        # Android contract: each probe is bounded by an explicit 5s timeout.
        self.assertEqual([c["timeout"] for c in calls], [5, 5])

    def test_a_non_device_state_is_not_ready(self):
        def fake_run(args, **kwargs):
            if "get-state" in args:
                return self._completed("offline\n")
            return self._completed("ping\n")

        with unittest.mock.patch("emulator._device.subprocess.run", side_effect=fake_run):
            self.assertFalse(runner.device_alive("emulator-5554"))

    def test_a_substring_device_state_is_not_ready(self):
        # Android runner requires exact match, unlike the Maestro runner.
        def fake_run(args, **kwargs):
            if "get-state" in args:
                return self._completed("some wrapper says: device ok\n")
            return self._completed("noise ping noise\n")

        with unittest.mock.patch("emulator._device.subprocess.run", side_effect=fake_run):
            self.assertFalse(runner.device_alive("emulator-5554"))

    def test_a_failed_ping_is_not_ready(self):
        def fake_run(args, **kwargs):
            if "get-state" in args:
                return self._completed("device\n")
            return self._completed("", returncode=1, stderr="error: closed")

        with unittest.mock.patch("emulator._device.subprocess.run", side_effect=fake_run):
            self.assertFalse(runner.device_alive("emulator-5554"))

    def test_a_ping_with_wrong_output_is_not_ready(self):
        def fake_run(args, **kwargs):
            if "get-state" in args:
                return self._completed("device\n")
            return self._completed("pong\n")

        with unittest.mock.patch("emulator._device.subprocess.run", side_effect=fake_run):
            self.assertFalse(runner.device_alive("emulator-5554"))

    def test_a_timeout_does_not_make_the_device_look_alive(self):
        with unittest.mock.patch(
            "emulator._device.subprocess.run",
            side_effect=subprocess.TimeoutExpired(cmd=["adb"], timeout=5),
        ):
            self.assertFalse(runner.device_alive("emulator-5554"))

    def test_an_oserror_does_not_make_the_device_look_alive(self):
        with unittest.mock.patch(
            "emulator._device.subprocess.run", side_effect=OSError("adb missing")
        ):
            self.assertFalse(runner.device_alive("emulator-5554"))


class TheAcquisitionTest(unittest.TestCase):
    """Acquisition failure is diagnostic, not silent."""

    def test_ensure_device_forwards_emulator_stderr_and_returns_none(self):
        err = io.StringIO()
        cp_err = subprocess.CalledProcessError(2, ["python3", "-m", "emulator"], stderr="boom\n")
        with (
            contextlib.redirect_stderr(err),
            unittest.mock.patch("emulator._device.subprocess.run", side_effect=cp_err),
        ):
            serial = runner.ensure_device("emulator-5554")
        self.assertIsNone(serial)
        self.assertIn("boom", err.getvalue())

    def test_ensure_device_returns_none_when_the_cli_cannot_be_started(self):
        err = io.StringIO()
        with (
            contextlib.redirect_stderr(err),
            unittest.mock.patch(
                "emulator._device.subprocess.run", side_effect=OSError("no python")
            ),
        ):
            serial = runner.ensure_device("emulator-5554")
        self.assertIsNone(serial)

    def test_ensure_device_returns_serial_on_success(self):
        def fake_run(args, **kwargs):
            # The acquisition CLI prints the serial as the last stdout line.
            return subprocess.CompletedProcess(
                args=args, returncode=0, stdout="noise\nemulator-5554\n", stderr=""
            )

        with unittest.mock.patch("emulator._device.subprocess.run", side_effect=fake_run):
            serial = runner.ensure_device("emulator-5554")
        self.assertEqual(serial, "emulator-5554")


class TheKeeperTest(unittest.TestCase):
    """The preparation is asked for again and again while the suite runs."""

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
