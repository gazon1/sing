"""Tests for `scripts/run-android-restart-proof.py` — how it installs the APKs.

The proof never reached the device: both APKs were installed the same way,
and the instrumentation is built as a **test-only** package. The package
manager refuses such a package unless it is told that it may install it —
`INSTALL_ALLOW_TEST`, `-t` for `adb install` — and the install ends in
`INSTALL_FAILED_TEST_ONLY`. The application is an ordinary package and does
not want the flag.

So the tests below hold the install to the two commands it has to be:
the application without the flag, the instrumentation with it, the
application first, and the data of the app kept between the runs (`-r`).
"""

from __future__ import annotations

import importlib.util
import pathlib
import subprocess
import tempfile
import unittest

SCRIPT = pathlib.Path(__file__).resolve().parent.parent / "run-android-restart-proof.py"

_spec = importlib.util.spec_from_file_location("run_android_restart_proof", SCRIPT)
assert _spec is not None and _spec.loader is not None
proof = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(proof)


class TheInstallTest(unittest.TestCase):
    """The two installs: what is asked of adb, and in which order."""

    def setUp(self):
        self._temporary = tempfile.TemporaryDirectory()
        root = pathlib.Path(self._temporary.name)
        self.app_apk = root / "app.apk"
        self.test_apk = root / "test.apk"
        self.app_apk.write_bytes(b"app")
        self.test_apk.write_bytes(b"test")
        self._original_app = proof.APP_APK
        self._original_test = proof.TEST_APK
        proof.APP_APK = self.app_apk
        proof.TEST_APK = self.test_apk
        self.calls: list[tuple[str | None, tuple[str, ...]]] = []
        self._original_adb = proof.adb
        proof.adb = self._record_adb

    def tearDown(self):
        proof.APP_APK = self._original_app
        proof.TEST_APK = self._original_test
        proof.adb = self._original_adb
        self._temporary.cleanup()

    def _record_adb(self, serial, *arguments):
        self.calls.append((serial, arguments))
        return subprocess.CompletedProcess(args=[], returncode=0, stdout="", stderr="")

    def test_the_instrumentation_is_installed_as_a_test_package(self):
        """The test-only package needs the flag; without it the install fails."""
        proof.install("emulator-5554")

        installation = self.calls[1]
        self.assertIn("-t", installation[1], "the instrumentation is a test-only package")
        self.assertIn(str(self.test_apk), installation[1])

    def test_the_application_is_installed_without_the_test_flag(self):
        """The application is an ordinary package: `-t` has no business there."""
        proof.install("emulator-5554")

        installation = self.calls[0]
        self.assertNotIn("-t", installation[1])
        self.assertIn(str(self.app_apk), installation[1])

    def test_the_application_is_installed_before_the_instrumentation(self):
        """The order is the order the proof has always had."""
        proof.install("emulator-5554")

        self.assertEqual(2, len(self.calls))
        self.assertIn(str(self.app_apk), self.calls[0][1])
        self.assertIn(str(self.test_apk), self.calls[1][1])

    def test_both_installs_keep_the_data_of_the_application(self):
        """`-r` keeps the data: the proof reads what the write phase left."""
        proof.install("emulator-5554")

        for _, arguments in self.calls:
            self.assertIn("-r", arguments)

    def test_the_serial_reaches_both_installs(self):
        """The device is the one the caller named."""
        proof.install("emulator-5554")

        for serial, _ in self.calls:
            self.assertEqual("emulator-5554", serial)


if __name__ == "__main__":  # pragma: no cover
    unittest.main()
