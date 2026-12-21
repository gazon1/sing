#!/usr/bin/env python3
"""Prove on a device that committed data survives the death of the process that wrote it.

Usage:
    run-android-restart-proof.py                 # the connected device
    run-android-restart-proof.py <serial>        # pin a specific device

What it does, in three steps:

1. The instrumented proof runs in its **write** phase: the production
   repositories write the profile — a task, a sub-task of it, a tag on the
   sub-task, a project, a note of the project — the database is closed (the
   close is the commit), and the process writes down that it was here.
2. The application process is terminated with ``am force-stop``: the process
   ends, the application stays installed, and its data stays where it is.
3. The instrumented proof runs in its **read** phase: a new process finds
   what the first one left behind, checks that the writing process is gone
   and that it is a different process, and reads the profile back through the
   production repositories.

Why two runs and not one: an instrumentation test runs *inside* the
application process, so a test that killed that process would be killed with
it. The death has to happen between two runs, and the test has to be able to
say which run it is — which is what the ``restartProofPhase`` argument says.

The script uses ``am instrument`` rather than the Gradle task on purpose: the
Gradle task installs and removes the application around the run, and a
removed application takes its data with it — there would be nothing left to
read.
"""

from __future__ import annotations

import argparse
import re
import shutil
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent  # works from any cwd
GRADLEW = ROOT / "gw"
if not GRADLEW.exists():
    GRADLEW = ROOT / "gradlew"

APP_ID = "com.singularity.todo"
TEST_ID = f"{APP_ID}.test"
RUNNER = "androidx.test.runner.AndroidJUnitRunner"
PROOF_CLASS = "com.singularity.todo.persistence.CommittedDataSurvivesRestartTest"
PHASE_ARGUMENT = "restartProofPhase"

APP_APK = ROOT / "androidApp" / "build" / "outputs" / "apk" / "debug" / "androidApp-debug.apk"
TEST_APK = (
    ROOT
    / "androidApp"
    / "build"
    / "outputs"
    / "apk"
    / "androidTest"
    / "debug"
    / "androidApp-debug-androidTest.apk"
)


def run(command: list[str]) -> subprocess.CompletedProcess[str]:
    """Runs a command and keeps its output."""
    print(f"=== {' '.join(command)}", flush=True)
    return subprocess.run(command, check=False, text=True, capture_output=True)


def adb(serial: str | None, *arguments: str) -> subprocess.CompletedProcess[str]:
    """Runs adb, pinned to the device when one was named."""
    command = ["adb"]
    if serial:
        command += ["-s", serial]
    return run([*command, *arguments])


def the_connected_device(serial: str | None) -> str | None:
    """The device to talk to, or nothing when there is none."""
    if serial:
        return serial
    devices = subprocess.run(["adb", "devices"], check=False, text=True, capture_output=True).stdout
    for line in devices.splitlines()[1:]:
        if "\tdevice" in line:
            return line.split("\t")[0]
    return None


def build() -> None:
    """Builds both APKs: the application and the instrumentation that drives it."""
    result = run(
        [
            str(GRADLEW),
            ":androidApp:assembleDebug",
            ":androidApp:assembleDebugAndroidTest",
        ]
    )
    if result.returncode != 0:
        sys.exit("the APKs did not build")


def install(serial: str | None) -> None:
    """Puts the application and the instrumentation on the device.

    The two APKs are not the same kind of package. The instrumentation is
    built as a test-only one, and the package manager refuses to install a
    test-only package unless it is told that it may: `-t` is
    `INSTALL_ALLOW_TEST`, and without it the install ends in
    `INSTALL_FAILED_TEST_ONLY` — the proof would never reach the device.

    The application is an ordinary package and is installed without the flag.
    Both keep `-r`, so the data of the app is kept between the runs of the
    proof.
    """
    for apk, options in ((APP_APK, ()), (TEST_APK, ("-t",))):
        if not apk.exists():
            sys.exit(f"the APK is missing: {apk}")
        result = adb(serial, "install", "-r", *options, str(apk))
        if result.returncode != 0:
            sys.exit(result.stdout + result.stderr)


def instrument(serial: str | None, phase: str) -> bool:
    """Runs the proof in one phase; says whether every test in it passed.

    Two things have to hold: the instrumentation has to exit with a zero code,
    and the run has to report that its tests passed. The report alone is not
    enough — a run that died before the tests said anything has no report to
    read either, and the proof would pass on a phase that never happened. The
    exit code alone is not enough either: ``am instrument`` can exit with a
    zero code over a run whose tests failed.
    """
    result = adb(
        serial,
        "shell",
        "am",
        "instrument",
        "-w",
        "-r",
        "-e",
        PHASE_ARGUMENT,
        phase,
        "-e",
        "class",
        PROOF_CLASS,
        f"{TEST_ID}/{RUNNER}",
    )
    output = result.stdout + result.stderr
    print(output, flush=True)
    if result.returncode != 0:
        print(
            f"=== the {phase} phase exited with {result.returncode}",
            flush=True,
        )
        return False
    return bool(re.search(r"^OK \(\d+ tests?\)", output, re.MULTILINE))


def force_stop(serial: str | None) -> None:
    """Terminates the application process; the application and its data stay.

    The death is what the proof is about, so it is checked: a force-stop that
    did not happen leaves the read phase reading the rows in the very process
    that wrote them, and the proof would say the data survived a death that
    never took place.
    """
    result = adb(serial, "shell", "am", "force-stop", APP_ID)
    output = (result.stdout + result.stderr).strip()
    if result.returncode != 0 or "Failed to force-stop" in output:
        sys.exit(
            "the process was not terminated — the read phase would read the rows "
            "in the very process that wrote them, and nothing would be proven"
            + (f"\n{output}" if output else "")
        )


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("serial", nargs="?", help="the device to run the proof on")
    arguments = parser.parse_args()

    if shutil.which("adb") is None:
        sys.exit("adb is not on the path — connect a device and try again")

    serial = the_connected_device(arguments.serial)
    if serial is None:
        sys.exit("no device is connected — connect one and try again")
    print(f"the device is {serial}", flush=True)

    build()
    install(serial)

    print("=== the write phase", flush=True)
    if not instrument(serial, "write"):
        sys.exit("the write phase did not pass — nothing was committed to read back")

    # The death: the process ends, the application stays, the data stays.
    print("=== the process is terminated", flush=True)
    force_stop(serial)

    print("=== the read phase", flush=True)
    if not instrument(serial, "read"):
        sys.exit("the read phase did not pass — the data did not survive the process")

    print("the data survived the process that wrote it", flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
