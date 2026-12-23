"""Tests for scripts/ci/provision-avd.py.

The script is the guarantee behind the Maestro shards: the cache that carries
the emulator from the producer job to the consumer jobs is an optimisation, and
this script is what makes a runner that missed that cache able to run the flows
anyway. It runs on a CI runner, where a wrong path or a wrong exit code turns
into a red shard, so its contract is pinned here.

Nothing here touches a real Android SDK. The commands are a fake runner and the
filesystem is a temporary directory, so the tests are about the decision logic:
what is missing, what is skipped, what is created - and what the script says
when it cannot do any of it.
"""
from __future__ import annotations

import contextlib
import importlib.util
import io
import os
import pathlib
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
SCRIPT = ROOT / "scripts" / "ci" / "provision-avd.py"

_spec = importlib.util.spec_from_file_location("provision_avd", SCRIPT)
assert _spec is not None and _spec.loader is not None
provision_avd = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(provision_avd)

SYSTEM_IMAGE = "system-images;android-36;google_apis;x86_64"
AVD_NAME = "singularity-api36"
DEVICE = "pixel_6"


class FakeRunner:
    """A command runner that answers from a script and remembers the calls."""

    def __init__(self, answers=None, stdout=None):
        """Remember the answers.

        @param answers the exit code per command, keyed by the name of the
            command (the last path segment).
        @param stdout what the emulator reports for -list-avds.
        """
        self.answers = answers or {}
        self.stdout = stdout if stdout is not None else AVD_NAME + "\n"
        self.calls = []

    def __call__(self, args, cwd=None, env=None, stdin=None):
        """Answer one command.

        @param args the command and its arguments.
        @param cwd the directory it would run in.
        @param env the environment it would run with.
        @param stdin what it would answer its questions with.
        @return the finished process.
        """
        args = list(args)
        self.calls.append(args)
        name = pathlib.Path(args[0]).name
        code = self.answers.get(name, 0)
        out = self.stdout if name == "emulator" else ""
        return subprocess.CompletedProcess(args, code, out, "")

    def called(self, name):
        """The calls made to one command.

        @param name the name of the command.
        @return the calls, as lists of arguments.
        """
        return [call for call in self.calls if pathlib.Path(call[0]).name == name]


class ProvisionAvdTest(unittest.TestCase):
    """The provisioning contract, without an Android SDK."""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.base = pathlib.Path(self._tmp.name)
        self.sdk = self.base / "sdk"
        self.avd_home = self.base / "avd"
        self.sdk.mkdir(parents=True)
        self.avd_home.mkdir(parents=True)

    # -- fixtures ---------------------------------------------------------

    def _write_sdkmanager(self):
        """A file that stands for the sdkmanager under the SDK root."""
        path = self.sdk / "cmdline-tools" / "latest" / "bin" / "sdkmanager"
        path.parent.mkdir(parents=True)
        path.write_text("#!/bin/sh\n")
        path.chmod(0o755)
        return path

    def _write_avdmanager(self):
        """A file that stands for the avdmanager under the SDK root."""
        path = self.sdk / "cmdline-tools" / "latest" / "bin" / "avdmanager"
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("#!/bin/sh\n")
        path.chmod(0o755)
        return path

    def _write_emulator(self):
        """A file that stands for the emulator binary."""
        path = self.sdk / "emulator" / "emulator"
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("#!/bin/sh\n")
        path.chmod(0o755)
        return path

    def _write_system_image(self):
        """The directory the system image unpacks into."""
        path = self.sdk.joinpath(*SYSTEM_IMAGE.split(";"))
        path.mkdir(parents=True, exist_ok=True)
        return path

    def _write_avd(self):
        """The AVD directory with the file that says it exists."""
        path = self.avd_home / (AVD_NAME + ".avd")
        path.mkdir(parents=True, exist_ok=True)
        (path / "userdata.img").write_text("")
        return path

    def _env(self, **overrides):
        """The environment the script is run with.

        @param overrides the values to replace.
        @return the environment.
        """
        env = {
            "AVD_NAME": AVD_NAME,
            "SYSTEM_IMAGE": SYSTEM_IMAGE,
            "DEVICE": DEVICE,
            "SDK_ROOT": str(self.sdk),
            "ANDROID_AVD_HOME": str(self.avd_home),
            "HOME": str(self.base),
        }
        env.update(overrides)
        return env

    def _run(self, runner=None, **overrides):
        """Run the script and collect what it said.

        @param runner the fake command runner.
        @param overrides the environment values to replace.
        @return the exit code, the stdout and the stderr.
        """
        runner = runner or FakeRunner()
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            code = provision_avd.main([], self._env(**overrides), runner)
        return code, out.getvalue(), err.getvalue()

    # -- the script itself ------------------------------------------------

    def test_the_script_is_executable(self):
        self.assertTrue(os.access(SCRIPT, os.X_OK), "provision-avd.py must be executable")

    def test_it_has_a_python_shebang(self):
        self.assertEqual("#!/usr/bin/env python3", SCRIPT.read_text().splitlines()[0])

    # -- the inputs -------------------------------------------------------

    def test_a_missing_avd_name_exits_two(self):
        code, out, err = self._run(AVD_NAME="")
        self.assertEqual(2, code, out + err)
        self.assertIn("AVD_NAME is not set", err)
        self.assertIn("::error::provision-avd: AVD_NAME is not set", out)

    def test_a_missing_system_image_exits_two(self):
        code, out, err = self._run(SYSTEM_IMAGE="")
        self.assertEqual(2, code, out + err)
        self.assertIn("SYSTEM_IMAGE is not set", err)

    def test_a_missing_sdk_root_exits_two(self):
        code, out, err = self._run(SDK_ROOT="", ANDROID_SDK_ROOT="", ANDROID_HOME="")
        self.assertEqual(2, code, out + err)
        self.assertIn("SDK_ROOT is not set", err)

    def test_an_unusable_sdk_root_exits_one(self):
        code, out, err = self._run(SDK_ROOT=str(self.base / "nope"))
        self.assertEqual(1, code, out + err)
        self.assertIn("no Android SDK", err)

    def test_the_sdk_root_falls_back_to_android_sdk_root(self):
        self._write_emulator()
        self._write_system_image()
        self._write_avd()
        code, out, err = self._run(SDK_ROOT="", ANDROID_SDK_ROOT=str(self.sdk))
        self.assertEqual(0, code, out + err)

    def test_the_avd_home_falls_back_to_the_home_directory(self):
        home = self.base / "home"
        (home / ".android" / "avd").mkdir(parents=True)
        code, out, err = self._run(ANDROID_AVD_HOME="", HOME=str(home))
        # The AVD is not there, so the script tries to provision it and finds
        # no sdkmanager - a failure, not a usage error.
        self.assertEqual(1, code, out + err)
        self.assertIn("no sdkmanager", err)

    # -- what is created --------------------------------------------------

    def test_a_missing_system_image_is_installed(self):
        self._write_sdkmanager()
        self._write_avdmanager()
        self._write_emulator()
        runner = FakeRunner()
        code, out, err = self._run(runner)
        self.assertEqual(0, code, out + err)
        sdkmanager_calls = runner.called("sdkmanager")
        self.assertEqual(2, len(sdkmanager_calls), "the licenses and the install")
        self.assertEqual(
            ["emulator", "platform-tools", SYSTEM_IMAGE], sdkmanager_calls[1][1:]
        )

    def test_a_missing_avd_is_created_with_the_right_arguments(self):
        self._write_sdkmanager()
        self._write_avdmanager()
        self._write_emulator()
        runner = FakeRunner()
        code, out, err = self._run(runner)
        self.assertEqual(0, code, out + err)
        avdmanager_calls = runner.called("avdmanager")
        self.assertEqual(1, len(avdmanager_calls))
        call = avdmanager_calls[0]
        self.assertEqual("create", call[1])
        self.assertIn("--force", call)
        self.assertEqual(AVD_NAME, call[call.index("--name") + 1])
        self.assertEqual(SYSTEM_IMAGE, call[call.index("--package") + 1])
        self.assertEqual(DEVICE, call[call.index("--device") + 1])

    def test_the_emulator_and_the_system_image_are_named_explicitly(self):
        """The system image must not pull the emulator in as a side effect.

        Relying on a transitive dependency is a requirement that depends on
        somebody else's side effect: it happened to work, and the only place it
        showed up was a different job with no emulator binary.
        """
        self._write_sdkmanager()
        self._write_avdmanager()
        self._write_emulator()
        runner = FakeRunner()
        self._run(runner)
        install = runner.called("sdkmanager")[1]
        self.assertIn("emulator", install)
        self.assertIn("platform-tools", install)

    # -- what is skipped --------------------------------------------------

    def test_an_already_provisioned_machine_is_left_alone(self):
        """The warm path: a restored cache must not trigger a reinstall."""
        self._write_emulator()
        self._write_system_image()
        self._write_avd()
        runner = FakeRunner()
        code, out, err = self._run(runner)
        self.assertEqual(0, code, out + err)
        self.assertIn("already present", out)
        self.assertEqual([], runner.called("sdkmanager"))
        self.assertEqual([], runner.called("avdmanager"))

    def test_an_existing_avd_is_not_created_again(self):
        """The AVD exists but the payload does not: only the payload is installed."""
        self._write_sdkmanager()
        self._write_avdmanager()
        self._write_emulator()
        self._write_avd()
        runner = FakeRunner()
        code, out, err = self._run(runner)
        self.assertEqual(0, code, out + err)
        self.assertEqual([], runner.called("avdmanager"))
        self.assertIn("already exists", out)

    # -- what fails -------------------------------------------------------

    def test_a_failing_sdkmanager_exits_one(self):
        self._write_sdkmanager()
        self._write_avdmanager()
        self._write_emulator()
        runner = FakeRunner({"sdkmanager": 1})
        code, out, err = self._run(runner)
        self.assertEqual(1, code, out + err)
        self.assertIn("sdkmanager failed", err)
        self.assertIn("::error::provision-avd:", out)

    def test_a_failing_avdmanager_exits_one(self):
        self._write_sdkmanager()
        self._write_avdmanager()
        self._write_emulator()
        runner = FakeRunner({"avdmanager": 1})
        code, out, err = self._run(runner)
        self.assertEqual(1, code, out + err)
        self.assertIn("avdmanager failed", err)

    def test_a_missing_sdkmanager_exits_one(self):
        self._write_emulator()
        runner = FakeRunner()
        code, out, err = self._run(runner)
        self.assertEqual(1, code, out + err)
        self.assertIn("no sdkmanager", err)

    def test_it_fails_when_the_avd_is_not_listed(self):
        """A machine with the binary but the wrong AVD must fail loudly.

        The emulator module boots the AVD named by AVD; a machine that has an
        emulator but not that AVD fails like a boot problem, which is exactly
        the misdirection this check removes.
        """
        self._write_emulator()
        self._write_system_image()
        self._write_avd()
        runner = FakeRunner(stdout="some_other_avd\n")
        code, out, err = self._run(runner)
        self.assertEqual(1, code, out + err)
        self.assertIn("does not list", err)

    def test_a_missing_emulator_binary_exits_one(self):
        """The SDK payload is there but the emulator is not: that must fail loudly."""
        self._write_sdkmanager()
        self._write_avdmanager()
        self._write_system_image()
        self._write_avd()
        runner = FakeRunner()
        code, out, err = self._run(runner)
        self.assertEqual(1, code, out + err)
        self.assertIn("no emulator binary", err)

    # -- the GPU policy ---------------------------------------------------

    def test_a_plain_ci_avd_keeps_its_own_gpu_mode(self):
        """Without GPU_MODE the profile is left exactly as it was.

        The GPU policy of this repository is split on purpose (ADR
        2026-10-18-emulator-gpu-strategy-split): the Maestro surface launches
        with -gpu off and the instrumentation surface with
        -gpu swiftshader_indirect. A script that rewrote every AVD's GPU
        settings would make the file disagree with both.
        """
        self._write_emulator()
        self._write_system_image()
        avd = self._write_avd()
        (avd / "config.ini").write_text("hw.gpu.enabled=no\nhw.gpu.mode=auto\n")
        code, out, err = self._run()
        self.assertEqual(0, code, out + err)
        config = (avd / "config.ini").read_text()
        self.assertIn("hw.gpu.enabled=no", config)
        self.assertIn("hw.gpu.mode=auto", config)

    def test_the_capture_avd_renders_through_the_host_gpu(self):
        """GPU_MODE=host must make the AVD ask for the host GPU.

        Software rendering is a startup crash on this host - the render thread
        dies before the window opens - and the pixel_2 profile the 9:16 capture
        device uses is written with the GPU off, so a capture AVD created by this
        script would not boot.
        """
        self._write_emulator()
        self._write_system_image()
        avd = self._write_avd()
        (avd / "config.ini").write_text("hw.lcd.width=1080\nhw.gpu.enabled=no\n")
        code, out, err = self._run(GPU_MODE="host")
        self.assertEqual(0, code, out + err)
        config = (avd / "config.ini").read_text()
        self.assertIn("hw.gpu.enabled=yes", config)
        self.assertIn("hw.gpu.mode=host", config)
        self.assertIn("hw.lcd.width=1080", config)

    def test_the_gpu_keys_are_added_when_the_profile_has_none(self):
        """A profile without the keys gets them - a substitution alone would not."""
        self._write_emulator()
        self._write_system_image()
        avd = self._write_avd()
        (avd / "config.ini").write_text("hw.lcd.width=1080\n")
        code, out, err = self._run(GPU_MODE="host")
        self.assertEqual(0, code, out + err)
        config = (avd / "config.ini").read_text()
        self.assertIn("hw.gpu.enabled=yes", config)
        self.assertIn("hw.gpu.mode=host", config)

    def test_the_gpu_settings_survive_a_second_run(self):
        """Running it twice must leave one setting, not two."""
        self._write_emulator()
        self._write_system_image()
        avd = self._write_avd()
        (avd / "config.ini").write_text("hw.gpu.enabled=no\nhw.gpu.mode=auto\n")
        code, out, err = self._run(GPU_MODE="host")
        self.assertEqual(0, code, out + err)
        code, out, err = self._run(GPU_MODE="host")
        self.assertEqual(0, code, out + err)
        config = (avd / "config.ini").read_text()
        self.assertEqual(1, config.count("hw.gpu.enabled=yes"))
        self.assertEqual(1, config.count("hw.gpu.mode=host"))

    def test_a_missing_avd_config_fails_loudly(self):
        """Asking for the host GPU without a config to write it must fail."""
        self._write_emulator()
        self._write_system_image()
        self._write_avd()
        code, out, err = self._run(GPU_MODE="host")
        self.assertEqual(1, code, out + err)
        self.assertIn("no AVD config", err)

    def test_an_unknown_gpu_mode_fails_loudly(self):
        """A typo in GPU_MODE must not be read as "no GPU mode"."""
        self._write_emulator()
        self._write_system_image()
        self._write_avd()
        code, out, err = self._run(GPU_MODE="swiftshader")
        self.assertEqual(1, code, out + err)
        self.assertIn("GPU_MODE", err)

    # -- the reports ------------------------------------------------------

    def test_the_cache_payload_is_reported(self):
        self._write_emulator()
        self._write_system_image()
        self._write_avd()
        code, out, err = self._run()
        self.assertEqual(0, code, out + err)
        self.assertIn("cache payload", out)
        self.assertIn("not cached:", out)

    def test_the_step_summary_carries_the_same_report(self):
        self._write_emulator()
        self._write_system_image()
        self._write_avd()
        summary = self.base / "summary.md"
        code, out, err = self._run(GITHUB_STEP_SUMMARY=str(summary))
        self.assertEqual(0, code, out + err)
        self.assertIn("Android SDK cache payload", summary.read_text())

    def test_the_tools_go_on_the_path_for_the_steps_that_follow(self):
        self._write_emulator()
        self._write_system_image()
        self._write_avd()
        github_path = self.base / "github_path"
        code, out, err = self._run(GITHUB_PATH=str(github_path))
        self.assertEqual(0, code, out + err)
        written = github_path.read_text()
        self.assertIn(str(self.sdk / "emulator"), written)
        self.assertIn(str(self.sdk / "platform-tools"), written)

    def test_the_final_line_names_the_emulator_and_the_avd(self):
        self._write_emulator()
        self._write_system_image()
        self._write_avd()
        code, out, err = self._run()
        self.assertEqual(0, code, out + err)
        self.assertIn("emulator " + str(self.sdk / "emulator" / "emulator"), out)
        self.assertIn(AVD_NAME, out)


if __name__ == "__main__":
    unittest.main()
