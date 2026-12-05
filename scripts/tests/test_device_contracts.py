#!/usr/bin/env python3
"""Contract tests for the DeviceDeps seam.

Run with: python3 -m unittest discover -s scripts/tests

Why this file exists
--------------------
``DeviceDeps`` was introduced so tests could substitute fakes. But nothing checked
the contracts crossing it, and the fakes were permissive enough to accept whatever
they were handed. Three bugs shipped green through that hole:

1. ``maestro/_cli.py`` called ``ensure_device(serial) if serial else None``, so an
   unset ``SERIAL`` failed acquisition before adb was ever called.
2. ``_artifacts.py`` and ``_fixtures.py`` called ``deps.adb(serial, "shell", …)``,
   building ``adb <serial> shell …`` — an unknown command to adb. Failure artifacts
   and fixture cleanup silently never ran.
3. The test fakes declared 3 parameters for callables whose real signatures take 4,
   so the mismatch stayed invisible until a flow failed inside a unit test.

A fake that accepts anything cannot catch a caller that violates a contract. These
tests assert the contracts directly, against the real implementations.

See ADR 2026-10-13-ensure-device-acquires.
"""
from __future__ import annotations

import collections.abc
import inspect
import pathlib
import re
import tempfile
import typing
import unittest
import unittest.mock

from emulator import _device, _startup
from emulator.maestro import _artifacts, _engine, _fixtures, _provenance, _subprocess
from emulator.maestro import _device as maestro_device
from emulator.maestro._types import DeviceDeps, _default_device_deps

#: The real implementation behind each field. ``_default_device_deps`` wraps a few
#: of these in lambdas that forward ``deps``; the contract is the module function,
#: so that is what is checked.
_REAL_IMPLS = {
    "try_run": _subprocess.try_run,
    "device_alive": _device.device_alive,
    "device_model": maestro_device.device_model,
    "maestro_saw_device_failure": maestro_device.maestro_saw_device_failure,
    "junit_reports_device_failure": maestro_device.junit_reports_device_failure,
    "apk_sha_from_device": _provenance.apk_sha_from_device,
    "gradle_install_debug": maestro_device.gradle_install_debug,
    "acquire_device": _startup.acquire_device,
    "prepare_device": _startup.prepare_device,
    "adb": _device.adb,
    "adb_on": _device.adb_on,
    "reset_adb_server": maestro_device.reset_adb_server,
    "wait_for_app_resumed": maestro_device.wait_for_app_resumed,
    "wait_for_main_activity_resumed": maestro_device.wait_for_main_activity_resumed,
    "cleanup_run_fixtures": _fixtures.cleanup_run_fixtures,
    "capture_artifacts": _artifacts.capture_artifacts,
    "git_sha": _provenance.git_sha,
    "probe_device_health": _device.probe_device_health,
    "emulator_process_alive": _device.emulator_process_alive,
    "app_installed": maestro_device.app_installed,
    "engine_ready": _engine.engine_available,
    "device_api_level": maestro_device.device_api_level,
}


def _annotated_arity(hint) -> int | None:
    """Positional-arity declared by a ``Callable[[A, B], R]`` annotation.

    ``None`` for ``Callable[..., R]``, where the annotation makes no promise.
    """
    if typing.get_origin(hint) is not collections.abc.Callable:
        return None
    args = typing.get_args(hint)[0]
    if args is Ellipsis:
        return None
    return len(args)


class FieldSurfaceTest(unittest.TestCase):
    """The bundle and the reference table must not drift apart."""

    def test_every_field_has_a_real_impl(self):
        self.assertEqual(
            set(DeviceDeps.__dataclass_fields__), set(_REAL_IMPLS),
            "a DeviceDeps field has no entry in _REAL_IMPLS, so its contract is unchecked",
        )

    def test_default_bundle_builds(self):
        deps = _default_device_deps()
        for field in DeviceDeps.__dataclass_fields__:
            self.assertTrue(
                callable(getattr(deps, field)),
                f"DeviceDeps.{field} was not bound by _default_device_deps()",
            )


class SignatureConformanceTest(unittest.TestCase):
    """Every real implementation must accept the arguments the annotation declares.

    Bug 3 was a fake with three parameters standing in for a four-parameter
    callable. Checking the annotation against ``inspect.signature`` makes that
    shape of drift fail here rather than during a real run.
    """

    def test_real_impls_match_declared_arity(self):
        hints = typing.get_type_hints(DeviceDeps)
        problems = []
        for field, declared in hints.items():
            want = _annotated_arity(declared)
            if want is None:
                continue
            impl = _REAL_IMPLS[field]
            params = inspect.signature(impl).parameters.values()
            has_varargs = any(p.kind is p.VAR_POSITIONAL for p in params)
            positional = [p for p in params
                          if p.kind in (p.POSITIONAL_ONLY, p.POSITIONAL_OR_KEYWORD)]
            if has_varargs or len(positional) >= want:
                continue
            problems.append(
                f"{field}: annotation declares {want} positional arg(s), "
                f"{impl.__module__}.{impl.__name__} accepts {len(positional)}"
            )
        self.assertEqual(problems, [], "\n".join(problems))

    def test_callables_that_take_deps_say_so(self):
        """The four fields that delegate must declare a `deps` parameter.

        Forwarding through the bundle is how these call each other; dropping the
        parameter turns the indirection into a circular import at best.
        """
        for field in ("apk_sha_from_device", "cleanup_run_fixtures",
                      "capture_artifacts", "git_sha"):
            impl = _REAL_IMPLS[field]
            self.assertIn(
                "deps", inspect.signature(impl).parameters,
                f"{field} lost its `deps` parameter",
            )


class _RecordingDeps:
    """A DeviceDeps stand-in that records which adb entry point was used."""

    def __init__(self, serial: str = "emulator-5554"):
        self.serial = serial
        self.scoped: list[tuple[str, tuple[str, ...]]] = []
        self.unscoped: list[tuple[str, ...]] = []
        #: When true, `pull` answers None the way a failed adb pull does.
        self.fail_pull = False
        #: What `logcat -d` answers. A test that needs a seed failure in it
        #: says so here.
        self.logcat = "logcat output"

    def adb(self, *args, **kw):
        self.unscoped.append(args)
        return ""

    def adb_on(self, serial, *args, **kw):
        self.scoped.append((serial, args))
        if args[:2] == ("shell", "dumpsys") and "package" in args:
            return "  versionName=1.0.0+gabc123def456"
        if args[:3] == ("shell", "logcat", "-d"):
            return self.logcat
        # A faithful adb: `screencap -p <file>` and `pull` print nothing to
        # stdout, so success must not be judged by a truthy return.
        if args[:2] == ("shell", "screencap"):
            return ""
        if args[0] == "pull":
            if self.fail_pull:
                return None
            pathlib.Path(args[2]).write_bytes(b"\x89PNG")  # the host copy adb writes
            return ""
        return "package:/system/x"

    def device_alive(self, serial):
        return True

    def wait_for_main_activity_resumed(self, serial, timeout=30):
        """The reset is done: the main activity is in front."""
        return True


class AdbArgvShapeTest(unittest.TestCase):
    """Every device-scoped adb call must go through `adb_on`.

    This is the assertion ``adb=lambda *a, **kw: ""`` cannot make. `adb` is for
    device-independent commands only; a device-scoped call reaching it would be
    built without ``-s <serial>`` and fail silently against the real adb.
    """

    def _assert_scoped_only(self, deps: _RecordingDeps):
        self.assertEqual(
            deps.unscoped, [],
            "device-scoped adb call went through adb(), so it had no -s <serial>",
        )
        self.assertTrue(deps.scoped, "no device-scoped call was recorded at all")
        for serial, args in deps.scoped:
            self.assertEqual(serial, deps.serial)
            self.assertTrue(args, "adb_on called with no arguments")

    def test_capture_artifacts_is_scoped(self):
        deps = _RecordingDeps()
        with tempfile.TemporaryDirectory() as tmp:
            _artifacts.capture_artifacts(
                "emulator-5554", "flow-a", pathlib.Path(tmp), deps
            )
        self._assert_scoped_only(deps)
        self.assertIn(("shell", "screencap", "-p", "/sdcard/flow-a_screen.png"),
                      [args for _, args in deps.scoped])

    def test_capture_artifacts_pulls_with_adb_not_shell(self):
        """`pull` is an adb command; `adb shell pull` exits 127.

        The screenshot was screencapped on the device and never copied off it,
        so a failed Maestro flow left no image at all.
        """
        deps = _RecordingDeps()
        with tempfile.TemporaryDirectory() as tmp:
            _artifacts.capture_artifacts(
                "emulator-5554", "flow-a", pathlib.Path(tmp), deps
            )
            pulls = [args for _, args in deps.scoped if args[:2] == ("pull", "/sdcard/flow-a_screen.png")]
            self.assertEqual(len(pulls), 1, "the screenshot was not pulled with `adb pull`")
            # The pulled file is kept, and the device copy is removed only once
            # the host has it.
            self.assertTrue(
                (pathlib.Path(tmp) / "flow-a_screen.png").is_file(),
                "the screenshot did not land on the host",
            )
            self.assertIn(("shell", "rm", "-f", "/sdcard/flow-a_screen.png"),
                          [args for _, args in deps.scoped])

    def test_capture_artifacts_keeps_the_device_copy_when_the_pull_fails(self):
        """A pull that did not land must not delete the only copy."""
        deps = _RecordingDeps()
        deps.fail_pull = True
        with tempfile.TemporaryDirectory() as tmp:
            _artifacts.capture_artifacts(
                "emulator-5554", "flow-a", pathlib.Path(tmp), deps
            )
        self.assertNotIn(("shell", "rm", "-f", "/sdcard/flow-a_screen.png"),
                         [args for _, args in deps.scoped])

    def test_cleanup_run_fixtures_is_scoped(self):
        deps = _RecordingDeps()
        _fixtures.cleanup_run_fixtures("emulator-5554", "all", deps)
        self._assert_scoped_only(deps)
        self.assertTrue(any("todo-debug://seed?reset=content" in args[-1]
                            for _, args in deps.scoped))


    def test_apk_sha_from_device_is_scoped(self):
        deps = _RecordingDeps()
        self.assertEqual(_provenance.apk_sha_from_device("emulator-5554", deps),
                         "abc123def456")
        self._assert_scoped_only(deps)

    def test_maestro_device_helpers_are_scoped(self):
        """device_model targets a specific device through the scoped entry point.

        It does not take ``deps`` — it binds ``adb_on`` at import — so the
        assertion is made against that binding instead.
        """
        captured: list[tuple[str, tuple[str, ...]]] = []

        def spy(serial, *args, **kw):
            captured.append((serial, args))
            return "Pixel_8"

        with unittest.mock.patch.object(maestro_device, "adb_on", spy):
            self.assertEqual(maestro_device.device_model("emulator-5554"), "Pixel_8")
        self.assertEqual(captured,
                         [("emulator-5554", ("shell", "getprop",
                                             "ro.product.model"))])


class SeedFailureReportTest(unittest.TestCase):
    """The reason a seed failed must reach the log, not only the artifact.

    A seed that failed leaves the debug activity's own screen up with the reason
    on it, and the app never comes up. The flow then fails on "the app is not
    visible" — true, and useless. The reason is in the logcat, and the logcat is
    an artifact file: nobody opens one to find out why the flow failed, and the
    flow's own failure message cannot name a reason it never read.
    """

    _LOGCAT_WITH_FAILURE = (
        "11-13 15:23:45.678  5678  5678 E DebugSeedActivity: "
        "Seed failed: no project named 'nosuchparent'\n"
        "\tat com.singularity.todo.core.seed.SeedWriter.writeProject(SeedWriter.kt:42)\n"
    )

    def _capture(self, deps: _RecordingDeps) -> list[str]:
        with tempfile.TemporaryDirectory() as tmp:
            with unittest.mock.patch.object(_artifacts, "logger") as logger:
                _artifacts.capture_artifacts(
                    "emulator-5554", "flow-a", pathlib.Path(tmp), deps
                )
        return [str(call) for call in logger.error.call_args_list]

    def test_the_reason_a_seed_failed_is_logged(self):
        deps = _RecordingDeps()
        deps.logcat = self._LOGCAT_WITH_FAILURE
        logged = " ".join(self._capture(deps))
        self.assertIn(
            "no project named 'nosuchparent'",
            logged,
            "the reason the seed failed is in the logcat and nowhere else: the "
            "flow's failure message says the app was not visible, which is true "
            "and says nothing about the seed",
        )

    def test_the_flow_the_seed_failed_in_is_named(self):
        deps = _RecordingDeps()
        deps.logcat = self._LOGCAT_WITH_FAILURE
        logged = " ".join(self._capture(deps))
        self.assertIn("flow-a", logged)

    def test_a_run_without_a_failed_seed_says_nothing(self):
        deps = _RecordingDeps()
        self.assertEqual(self._capture(deps), [])

    def test_a_failed_seed_still_leaves_the_logcat_artifact(self):
        """The report is in addition to the artifact, never instead of it."""
        deps = _RecordingDeps()
        deps.logcat = self._LOGCAT_WITH_FAILURE
        with tempfile.TemporaryDirectory() as tmp:
            _artifacts.capture_artifacts(
                "emulator-5554", "flow-a", pathlib.Path(tmp), deps
            )
            self.assertTrue(
                (pathlib.Path(tmp) / "flow-a_logcat.txt").is_file(),
                "the logcat artifact is gone",
            )


class SeedFailurePrefixTest(unittest.TestCase):
    """The prefix the app writes and the prefix the runner greps for are one.

    The reason a seed failed is written by the app (``SeedFailure.PREFIX``) and
    read by the runner's regex. They are two languages, so they cannot share a
    constant — but they can be held to each other: if the app's prefix changes
    and the runner's regex does not, the runner stops reporting the reason and
    the flow's failure message names nothing again. Nothing else would notice.
    """

    _KOTLIN_PREFIX = (
        pathlib.Path(__file__).resolve().parents[2]
        / "shared/src/commonMain/kotlin/com/singularity/todo/core/seed/SeedFailure.kt"
    )

    def test_the_runner_recognises_the_prefix_the_app_writes(self):
        source = self._KOTLIN_PREFIX.read_text()
        match = re.search(r'PREFIX: String = "([^"]+)"', source)
        self.assertIsNotNone(
            match,
            f"{self._KOTLIN_PREFIX} no longer declares a PREFIX constant",
        )
        prefix = match.group(1)
        self.assertIsNotNone(
            _artifacts._SEED_FAILURE.search(
                f"11-13 15:23:45.678  5678  5678 E DebugSeedActivity: {prefix}some reason\n"
            ),
            "the runner's regex does not match the prefix the app writes: the "
            "reason a seed failed would reach the logcat and nothing else",
        )

class AdbOnTest(unittest.TestCase):
    """`adb_on` itself: it must scope, and it must refuse to guess."""

    def test_injects_dash_s(self):
        captured: list[list[str]] = []

        def fake_run(args, **kwargs):
            captured.append(args)
            cp = unittest.mock.Mock()
            cp.returncode = 0
            cp.stdout = "ok\n"
            cp.stderr = ""
            return cp

        # The boundary is `subprocess.run`: `adb_on` reaches it through
        # `adb_outcome`, which is where the retry on a timeout lives.
        with unittest.mock.patch.object(_device.subprocess, "run", fake_run):
            self.assertEqual(_device.adb_on("emulator-5554", "shell", "echo", "hi"),
                             "ok")
        self.assertEqual(captured, [["adb", "-s", "emulator-5554",
                                     "shell", "echo", "hi"]])

    def test_empty_serial_raises_instead_of_running_unscoped(self):
        with self.assertRaises(ValueError):
            _device.adb_on("", "shell", "echo", "hi")

    def test_device_alive_rejects_empty_serial(self):
        self.assertFalse(_device.device_alive(""))


if __name__ == "__main__":
    unittest.main()