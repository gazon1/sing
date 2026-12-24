#!/usr/bin/env python3
"""Run Maestro E2E flows on a device acquired via ensure-emulator.

Usage:
    run-maestro-e2e.py --apk <path> [--suite smoke|full] --shard N --shards N

Workflow integration:
    1. Build APK (build-apk job) produces artifact
    2. This script downloads artifact, installs APK, acquires device, runs flows
    3. JUnit XML goes to build/maestro-results/

Environment (set by e2e.yml workflow):
    SERIAL           — optional device serial to pin
    AVD             — AVD name (default: Medium_Phone)
    EMULATOR_EXTRA_FLAGS  — extra emulator flags (e.g. -gpu swiftshader_indirect)
    EMULATOR_TIMEOUT     — boot timeout per attempt (default: 300)
    SUITE           — "smoke" or "full"
    SHARD           — 1-based shard index
    SHARDS          — total number of shards
    MAESTRO_VERSION — Maestro CLI version (for --version check)
"""
from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import tempfile
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SCRIPTS_SRC = ROOT / "scripts" / "src"
GRADLEW = ROOT / "gradlew"

# `scripts/src` on sys.path so `emulator.maestro._flow` resolves. The suite
# selection lives there rather than here, so the runner and the CLI cannot
# disagree about what "smoke" means. When this file is loaded by a test
# harness (importlib.util.spec_from_file_location), sys.path[0] is
# `scripts/tests` and the sibling package is invisible; the real file's
# location is authoritative.
_added = str(SCRIPTS_SRC) not in sys.path
if _added:
    sys.path.insert(0, str(SCRIPTS_SRC))
from emulator._startup import prepare_device  # noqa: E402
from emulator.maestro._device import resumed_activity_line  # noqa: E402
from emulator.maestro._flow import suite_selection  # noqa: E402
from emulator.maestro._types import APP_ID  # noqa: E402

if _added:
    sys.path.remove(str(SCRIPTS_SRC))

# Exit codes matching emulator module
EXIT_PASS = 0
EXIT_FAIL = 1
EXIT_DEVICE_UNAVAILABLE = 3

_is_tty = sys.stderr.isatty()


def _col(code: str, s: str) -> str:
    return f"\033[{code}m{s}\033[0m" if _is_tty else s


RED = lambda s: _col("0;31", s)
GREEN = lambda s: _col("0;32", s)
YELLOW = lambda s: _col("0;33", s)


# ── subprocess helpers ──────────────────────────────────────────────────────────

def try_run(args: list[str], **kwargs) -> subprocess.CompletedProcess | None:
    """Run a command, or return None on failure.

    Delegates to the shared emulator primitive. Returns CompletedProcess even on
    non-zero exit (caller decides meaning); returns None only on OSError/timeout.
    """
    from emulator._device import run_captured

    return run_captured(args, **kwargs)


# ── Device acquisition (delegates to scripts/src/emulator) ────────────────────

def ensure_device(serial: str | None = None) -> str | None:
    """Return serial of a ready device via `python3 -m emulator`.

    Matches the approach of run-android-ui-tests.py: PYTHONPATH must include
    scripts/src so the emulator module is importable.
    """
    from emulator._device import ensure_device_via_cli

    return ensure_device_via_cli(
        serial=serial,
        root=ROOT,
        scripts_src=SCRIPTS_SRC,
        python=sys.executable,
    )


def device_alive(serial: str) -> bool:
    """Check device is responsive via adb (get-state + echo ping)."""
    # Preserve legacy behaviour: substring match, no explicit timeout (try_run default).
    from emulator._device import run_captured

    state = run_captured(["adb", "-s", serial, "get-state"])
    ping = run_captured(["adb", "-s", serial, "shell", "echo", "ping"])
    return (
        state is not None
        and state.returncode == 0
        and "device" in (state.stdout or "")
        and ping is not None
        and ping.returncode == 0
        and "ping" in (ping.stdout or "")
    )


# ── APK installation ───────────────────────────────────────────────────────────

def resolve_apk(path: Path) -> Path | None:
    """The APK to install: the file itself, or the one inside a directory.

    The workflow downloads the `e2e-apk` artifact into a *directory* (`apk/`),
    because `actions/download-artifact` with a `path:` extracts the archive
    there and the archive's own layout is not ours to predict. So the argument
    is a directory in practice and a file only when a caller passes one.

    A directory that holds no APK is a failure, not a reason to install
    something else; a directory that holds several is ambiguous, and picking
    one of them is how a test suite ends up testing the wrong build.
    """
    path = path.expanduser()
    if path.is_file():
        return path.resolve()
    if path.is_dir():
        candidates = sorted(path.rglob("*.apk"))
        if len(candidates) == 1:
            return candidates[0].resolve()
        if len(candidates) > 1:
            names = ", ".join(str(c) for c in candidates)
            print(f"{RED}Several APKs in {path}: {names}{_col('0', '')}", flush=True)
            return None
    return None


def adb_install(serial: str, apk_path: Path) -> bool:
    """Install APK via adb install -r -t. Returns True on success."""
    cp = try_run(["adb", "-s", serial, "install", "-r", "-t", str(apk_path)], timeout=120)
    if cp is None or cp.returncode != 0:
        sys.stderr.write(cp.stderr if cp else "adb install failed")
        return False
    return True


def launch_app(serial: str) -> bool:
    """Bring the app to the front, so that "is it ready?" has an answer.

    Nothing in this script has launched the app before the readiness check:
    the flows launch it themselves (`launch-clean.yaml`), and they run *after*
    the check. A wait for a resumed activity that asks whether the app is
    running cannot pass while the app is not running — it can only time out,
    which is what it did, once a minute, on every shard.

    Starting the app here is cheap and it is what the check was reaching for:
    the installed APK either comes up or it does not, and the shard learns
    which before it spends minutes driving flows against a dead app.
    """
    cp = try_run(
        ["adb", "-s", serial, "shell", "am", "start", "-W", "-n", f"{APP_ID}/.MainActivity"],
        timeout=60,
    )
    return cp is not None and cp.returncode == 0


def wait_for_app_ready(serial: str, timeout: int = 90) -> bool:
    """Poll dumpsys until MainActivity is the resumed activity.

    Returns what it found. The previous version returned True on timeout and
    the caller printed "App ready." either way, so a run in which the app never
    came up said the very same thing as a run in which it did.

    The line is read by the runner's own matcher
    (`emulator.maestro._device.resumed_activity_line`): a second copy of that
    rule is how the check came to be a 90-second sleep that always ended in
    "not ready" — the copy only knew the `topResumedActivity=` shape, and a
    modern device prints `ResumedActivity:` instead.
    """
    deadline = time.monotonic() + timeout
    last_line = ""
    while time.monotonic() < deadline:
        out = try_run(
            ["adb", "-s", serial, "shell", "dumpsys", "activity", "activities"],
            timeout=5,
        )
        last_line = resumed_activity_line(out.stdout if out else None)
        if last_line and f"{APP_ID}/.MainActivity" in last_line:
            return True
        time.sleep(1)
    sys.stderr.write(
        f"WARNING: app readiness timed out after {timeout}s; "
        f"last resumed activity: {last_line or '(unknown)'}\n"
    )
    return False


def ensure_app_ready(serial: str, timeout: int = 90) -> bool:
    """Start the app and wait until it is in front. True when it came up.

    The start comes first, and that order is the whole point: nothing before
    this call has launched the app, and the flows launch it themselves *after*
    this check. A wait that asks whether the app is running cannot pass while
    the app is not running, so it can only time out.
    """
    if not launch_app(serial):
        sys.stderr.write(
            "WARNING: the app did not start; the readiness check cannot pass\n"
        )
    return wait_for_app_ready(serial, timeout=timeout)


# ── Maestro run ───────────────────────────────────────────────────────────────

def maestro_argv(
    *,
    serial: str,
    shard: int | None,
    shards: int | None,
    suite: str,
    junit_dir: Path,
    engine: str | None = None,
) -> list[str]:
    """The argv for ``python3 -m emulator.maestro``.

    Split out from :func:`run_maestro` so that what the CI run asks for is
    something a test can read.
    """
    argv = [
        sys.executable, "-m", "emulator.maestro",
        "--serial", serial,
        "--skip-install",          # APK already installed via adb
        "--allow-stale-apk",      # provenance N/A for artifact APK
        "--junit-dir", str(junit_dir),
        # The cleanup scope is deliberately *not* passed here. The default is
        # the one the local runner uses, and the two have to measure the same
        # thing: a CI run that swept its fixtures differently from the local
        # run would report a different failure count for the same tree. See
        # `2026-10-20-the-local-e2e-run-measures-the-binary-ci-measures.md`.
    ]
    if shard is not None and shards is not None:
        argv.extend(["--shard", str(shard), "--shards", str(shards)])
    if engine:
        # The executor is named in the argv, not left to an environment
        # variable: a CI job that says which engine it asked for is a job whose
        # report can be read.
        argv.extend(["--engine", engine])

    # Flow selection by suite. The smoke suite is selected by *tag*: every flow
    # that declares `smoke` is part of it, wherever the flow lives. The
    # automated full suite excludes flows that are not automatable in CI
    # (tagged `manual` or `auth-live`), so the default CI run never executes
    # flows that need a build/environment it does not have.
    flow_target, tags, exclude_tags = suite_selection(ROOT / "Maestro/flows", suite)
    argv.extend(["--flow", str(flow_target)])
    if tags:
        argv.extend(["--tags", ",".join(tags)])
    if exclude_tags:
        argv.extend(["--exclude-tags", ",".join(exclude_tags)])
    return argv


def crash_evidence_in(text: str) -> list[str]:
    """This app's crash and ANR lines in a logcat capture.

    Pure: the caller decides where the text came from, which is what lets the
    streaming collector below be tested without a device.

    `prepare_device` sets `hide_error_dialogs 1`, which is what stops the
    emulator's own ANR windows from covering the screen. The setting is
    deliberately broad — Android hides *every* system error dialog under it —
    so it also hides the dialog an app-level crash or ANR would raise. That is
    the one signal the flows lose, and it is the signal that matters: a flow
    whose assertion happens to still pass would no longer be told that the app
    under test crashed on the way there.

    So the signal is read back from the log instead of from a dialog. The
    activity manager records a crash or an ANR whether or not a window is
    shown, and these are the two lines it records. Only this app is reported:
    the launcher and system_server ANRs are what the setting exists to hide,
    and reporting them would turn a slow emulator into a red shard for the
    wrong reason.
    """
    lines = text.splitlines()
    findings: list[str] = []
    for index, line in enumerate(lines):
        if f"ANR in {APP_ID}" in line:
            findings.append(line.strip())
            continue
        if "FATAL EXCEPTION" not in line:
            continue
        # The block that follows a `FATAL EXCEPTION` marker names the process
        # on a `Process: <package>, PID <n>` line within the next handful of
        # lines. A crash somewhere else in the log is not this app's crash.
        block = lines[index : index + 12]
        if any(f"Process: {APP_ID}" in entry for entry in block):
            findings.extend(entry.strip() for entry in block if entry.strip())
    return findings


class CrashLogCollector:
    """`logcat` streaming into a file while the flows run.

    Two properties are the point, and a single `logcat -d` at the end has
    neither:

    - **The buffer cannot roll over a crash.** logcat's buffers are circular,
      so a crash early in a long or noisy shard is overwritten before a later
      read reaches it. A live `logcat` process writes each line to the file as
      it arrives, and the file is not circular.
    - **The capture starts at the shard's boundary.** The device's buffers are
      cleared before the reader starts, so the stream holds this shard and
      nothing from an earlier one. A file opened empty is not enough on its own:
      `logcat` replays what is already buffered before it streams, so an
      emulator reused from a shard that crashed would hand that crash to the
      next shard — the failure mode that makes this signal untrustworthy in the
      one direction that matters, blaming code that did not run.

    Best-effort throughout: a device that refuses `logcat` leaves nothing to
    read, and an empty result means "not seen crashing", never "crashed".
    """

    def __init__(self, serial: str, path: Path) -> None:
        self.serial = serial
        self.path = path
        self._process: subprocess.Popen[str] | None = None
        self._handle = None

    def __enter__(self) -> "CrashLogCollector":
        self.path.parent.mkdir(parents=True, exist_ok=True)
        try:
            # The boundary has to be on the *device*, not in this filesystem.
            # A fresh `logcat` reader replays what is already in the buffers
            # before it starts streaming, so an empty file would otherwise
            # still receive the previous shard's crash. Clearing the buffers
            # first is what makes "this shard only" true rather than assumed.
            #
            # Order matters and is the opposite of the obvious one: clear, then
            # start the reader. Starting the reader first and clearing after
            # would drop anything the app logged in between.
            cleared = try_run(
                ["adb", "-s", self.serial, "shell", "logcat", "-b", "all", "-c"],
                timeout=30,
            )
            if cleared is None or cleared.returncode != 0:
                print(
                    f"{YELLOW}Could not clear the device log before the shard; "
                    f"a crash from an earlier shard may be attributed to this one.{_col('0', '')}",
                    flush=True,
                )
            self._handle = self.path.open("w", encoding="utf-8", errors="replace")
            self._process = subprocess.Popen(
                ["adb", "-s", self.serial, "shell", "logcat", "-v", "brief"],
                stdout=self._handle,
                stderr=subprocess.DEVNULL,
                text=True,
            )
        except OSError as exc:
            print(
                f"{YELLOW}Could not start the crash log collector: {exc}{_col('0', '')}",
                flush=True,
            )
            self._process = None
        return self

    def __exit__(self, *exc_info) -> None:
        if self._process is not None:
            self._process.terminate()
            try:
                self._process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                self._process.kill()
            self._process = None
        if self._handle is not None:
            self._handle.close()
            self._handle = None

    def findings(self) -> list[str]:
        """This app's crash and ANR lines captured during the shard."""
        try:
            text = self.path.read_text(encoding="utf-8", errors="replace")
        except OSError:
            return []
        return crash_evidence_in(text)


def shard_verdict(maestro_rc: int, crashes: list[str]) -> int:
    """The shard's exit code, given what Maestro said and what the app did.

    Split out from :func:`main` so the one decision that matters has a
    behavioural test: a shard whose flows all passed while the app crashed did
    not test what it says it tested, and must not exit 0. A failing shard stays
    failing whatever the log says — the crash is reported, not used to override
    a result the flows already produced.
    """
    if maestro_rc == EXIT_PASS and crashes:
        return EXIT_FAIL
    return maestro_rc


def run_maestro(
    *,
    serial: str,
    shard: int | None,
    shards: int | None,
    suite: str,
    junit_dir: Path,
    engine: str | None = None,
) -> int:
    """Run Maestro flows via python3 -m emulator.maestro."""
    argv = maestro_argv(
        serial=serial,
        shard=shard,
        shards=shards,
        suite=suite,
        junit_dir=junit_dir,
        engine=engine,
    )

    # MAESTRO_CONFIG for the config.yaml location
    env = {
        **os.environ,
        "PYTHONPATH": os.pathsep.join(filter(None, [
            str(SCRIPTS_SRC),
            os.environ.get("PYTHONPATH", ""),
        ])),
        "MAESTRO_CONFIG": str(ROOT / "Maestro/config.yaml"),
    }

    result = subprocess.run(argv, cwd=ROOT, env=env)
    return result.returncode


# ── Main ──────────────────────────────────────────────────────────────────────

def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__,
                                    formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--apk", required=True, type=Path,
                        help="Path to the downloaded APK artifact")
    parser.add_argument("--suite", required=True, choices=["smoke", "full"],
                        help="Test suite to run")
    parser.add_argument("--shard", required=True, type=int,
                        help="Shard index (1-based)")
    parser.add_argument("--shards", required=True, type=int,
                        help="Total number of shards")
    parser.add_argument("--serial", default=None,
                        help="Device serial to pin (also via SERIAL env var)")
    parser.add_argument("--artifact-dir", default=None,
                        help="Directory for JUnit XML (default: build/maestro-results)")
    parser.add_argument("--skip-device-check", action="store_true",
                        help="Skip ensure_device() — device is already running (workflow started it)")
    parser.add_argument("--engine", default=None,
                        choices=["maestro", "maestro-runner"],
                        help=(
                            "Which executor runs the flows (default: the Maestro CLI). "
                            "'maestro-runner' reads the same flows without a JVM and is "
                            "faster; see docs/decisions/2026-11-17-maestro-runner-is-a-second-engine.md"
                        ))
    args = parser.parse_args(argv)

    serial = args.serial or os.environ.get("SERIAL") or ""

    if args.skip_device_check:
        # Workflow started the AVD via `python3 -m emulator`; we just use it.
        if not serial:
            # adb devices returns serial\tdevice\n... — grab the first online device.
            out = try_run(["adb", "devices"], timeout=10)
            if out and out.returncode == 0:
                for line in (out.stdout or "").splitlines():
                    parts = line.strip().split()
                    if len(parts) == 2 and parts[1] == "device":
                        serial = parts[0]
                        break
        if not serial:
            print(f"{RED}No device serial available and --skip-device-check set.{_col('0', '')}",
                  flush=True)
            return EXIT_DEVICE_UNAVAILABLE
        device = serial
        print(f"{YELLOW}Using pre-started device: {device}{_col('0', '')}", flush=True)
    else:
        print(f"{YELLOW}Acquiring device...{_col('0', '')}", flush=True)
        device = ensure_device(serial)
        if not device:
            print(f"{RED}ensure-emulator could not produce a ready device.{_col('0', '')}",
                  flush=True)
            out = try_run(["adb", "devices"])
            print(f"adb devices:\n{out.stdout if out else '(none)'}", flush=True)
            return EXIT_DEVICE_UNAVAILABLE

    if not device_alive(device):
        print(f"{RED}Device {device} is not responsive.{_col('0', '')}", flush=True)
        return EXIT_DEVICE_UNAVAILABLE

    print(f"{GREEN}Device: {device}{_col('0', '')}", flush=True)

    # ── Install APK ──────────────────────────────────────────────────────────
    apk = resolve_apk(args.apk)
    if apk is None:
        target = args.apk.expanduser()
        if target.is_dir():
            print(f"{RED}No APK in {target.resolve()}{_col('0', '')}", flush=True)
        else:
            print(f"{RED}APK not found: {target.resolve()}{_col('0', '')}", flush=True)
        return EXIT_FAIL

    print(f"{YELLOW}Installing {apk.name}...{_col('0', '')}", flush=True)
    if not adb_install(device, apk):
        print(f"{RED}APK installation failed.{_col('0', '')}", flush=True)
        return EXIT_FAIL
    print(f"{GREEN}APK installed.{_col('0', '')}", flush=True)

    # ── Wake + unlock + IME ───────────────────────────────────────────────────
    # One owner for the meaning: emulator._startup.prepare_device. The device
    # may have come from --skip-ensure (already running, never acquired), so
    # the preparation is not implied by the acquisition here.
    prepare_device(device)

    # ── Wait for app ready ──────────────────────────────────────────────────
    # The app is started first: the check asks whether the app is up, and
    # nothing before this point has started it — the flows do that themselves,
    # after this check. See ensure_app_ready.
    print(f"{YELLOW}Waiting for app to be ready...{_col('0', '')}", flush=True)
    if ensure_app_ready(device):
        print(f"{GREEN}App ready.{_col('0', '')}", flush=True)
    else:
        # Not fatal: the flows' own `extendedWaitUntil` on the agenda shell is
        # the guard, and it fails the flow rather than the whole run. But the
        # run must not claim the app was ready when it was not.
        print(
            f"{YELLOW}App not confirmed ready; the flows' own waits are the guard.{_col('0', '')}",
            flush=True,
        )

    # ── Run Maestro ──────────────────────────────────────────────────────────
    junit_dir = Path(args.artifact_dir) if args.artifact_dir else ROOT / "build" / "maestro-results"
    junit_dir.mkdir(parents=True, exist_ok=True)

    print(f"\n{YELLOW}=== Running Maestro E2E (suite={args.suite}, shard {args.shard}/{args.shards}) ==={_col('0', '')}",
          flush=True)

    # The dialogs `prepare_device` hides include the app's own crash and ANR
    # windows, so a flow can pass over a crashed process. The collector starts
    # here — after the app is ready, before the first flow — so it holds the
    # whole shard and nothing from an earlier one, and streams each line to a
    # file the device's circular buffers cannot overwrite.
    crash_log = junit_dir / "shard-logcat.txt"
    with CrashLogCollector(device, crash_log) as collector:
        rc = run_maestro(
            serial=device,
            shard=args.shard,
            shards=args.shards,
            suite=args.suite,
            junit_dir=junit_dir,
            engine=args.engine,
        )

    if rc == EXIT_PASS:
        print(f"{GREEN}=== Maestro E2E passed ==={_col('0', '')}", flush=True)
    else:
        print(f"{RED}=== Maestro E2E failed (exit {rc}) ==={_col('0', '')}", flush=True)

    crashes = collector.findings()
    if crashes:
        print(
            f"{RED}The app crashed or ANR'd during this shard, "
            f"though no dialog was shown ({len(crashes)} line(s)):{_col('0', '')}",
            flush=True,
        )
        for finding in crashes[:20]:
            print(f"  {finding}", flush=True)
        if rc == EXIT_PASS:
            print(
                f"{RED}=== Maestro E2E failed: the app crashed underneath a passing run ==={_col('0', '')}",
                flush=True,
            )

    # The facts of this shard, for the verdict that judges it. The runner
    # produces them; it does not judge them: the judgement belongs to the
    # cause registry, and the registry is read in one place
    # (`scripts/ci/check-maestro-shard.py`), so the runner cannot hold a
    # second, drifting copy of what a failure means.
    #
    # The exit code is Maestro's own, and the crashes are the ones the
    # collector saw. The verdict step reads both, because a shard whose flows
    # failed on debt the repository accepts is a green shard, while a shard
    # whose app crashed underneath a passing run is not.
    facts_path = junit_dir / "shard-facts.json"
    try:
        facts_path.write_text(
            json.dumps(
                {
                    "exit_code": rc,
                    "crashes": list(crashes),
                    "suite": args.suite,
                    "shard": args.shard,
                    "shards": args.shards,
                },
                indent=2,
                sort_keys=True,
            )
            + "\n",
            encoding="utf-8",
        )
    except OSError as exc:
        print(
            f"{RED}The shard's facts could not be written ({exc}); "
            f"the verdict will read them as missing.{_col('0', '')}",
            flush=True,
        )

    return shard_verdict(rc, crashes)
    # back from the activity manager's log, where a crash or an ANR is recorded
    # whether or not a window was shown. A shard whose flows all passed but
    # whose app crashed is still a red shard: the run did not test what it says
    # it tested.
    crashes = app_crash_evidence(device)
    if crashes:
        print(
            f"{RED}The app crashed or ANR'd during this shard, "
            f"though no dialog was shown ({len(crashes)} line(s)):{_col('0', '')}",
            flush=True,
        )
        for finding in crashes[:20]:
            print(f"  {finding}", flush=True)
        if rc == EXIT_PASS:
            print(
                f"{RED}=== Maestro E2E failed: the app crashed underneath a passing run ==={_col('0', '')}",
                flush=True,
            )
            return EXIT_FAIL

    return rc


if __name__ == "__main__":
    sys.exit(main())
