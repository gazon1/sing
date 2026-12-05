"""maestro._cli — Click CLI entry point with loguru structured logging."""
from __future__ import annotations

import json
import os
import re
import sys
import time
import xml.etree.ElementTree as ET
from pathlib import Path

import click
from loguru import logger as _logger

from emulator._loguru import setup_logger
from emulator.maestro._bridge import Bridge
from emulator.maestro._engine import (
    ENGINES,
    ENGINE_MAESTRO,
    ENGINE_MAESTRO_RUNNER,
    MAESTRO_RUNNER_VERSION,
    runner_version,
)
from emulator.maestro._fixtures import reset_orientation, reset_session, restore_orientation
from emulator.maestro._flow import collect_flows, filter_flows_by_tag, filter_flows_excluding_tags
from emulator.maestro._lock import DeviceLock, DeviceLocked
from emulator.maestro._policy import PolicyError, load_policy
from emulator.maestro._types import (
    EXIT_FAIL,
    EXIT_PASS,
    GW,
    ROOT,
    DeviceDeps,
    _default_device_deps,
)

# ── loguru setup ───────────────────────────────────────────────────────────────
_is_ci = bool(getattr(sys, "_called_from_test", False) or os.environ.get("CI"))
setup_logger(is_ci=_is_ci)
logger = _logger


def _col(code: str, s: str) -> str:
    is_tty = sys.stderr.isatty()
    return f"\033[{code}m{s}\033[0m" if is_tty else s


RED    = lambda s: _col("0;31", s)
GREEN  = lambda s: _col("0;32", s)
YELLOW = lambda s: _col("0;33", s)


def _sleep_screen(serial: str, deps: DeviceDeps) -> None:
    """Turn the device's screen off when the run is over.

    ``KEYCODE_SLEEP`` is the non-toggling counterpart of the ``KEYCODE_WAKEUP``
    in :func:`_wake_device`: ``KEYCODE_POWER`` toggles, so it would turn a
    sleeping phone on. The device is asked whether it is still there first —
    a dead device answers nothing, and a run that ends because the device
    vanished should not add a failing command to its own teardown.
    """
    if not deps.device_alive(serial):
        return
    deps.adb_on(serial, "shell", "input", "keyevent", "KEYCODE_SLEEP")
    logger.info("Screen off.")


def _wake_device(serial: str, deps: DeviceDeps) -> None:
    """Wake the device and dismiss the lock screen before a run.

    The previous run sleeps the screen (:func:`_sleep_screen`), so this run has
    to wake it again. The two keys are the project's standard unlock — the same
    pair ``prepare_device`` sends to an emulator — and on an already-awake,
    already-unlocked phone they do nothing.
    """
    deps.adb_on(serial, "shell", "input", "keyevent", "KEYCODE_WAKEUP")
    deps.adb_on(serial, "shell", "input", "keyevent", "82")


def _install_debug(serial: str, deps: DeviceDeps) -> str | None:
    """Install the debug APK, and survive a device that dies under the install.

    The install is the one step where a dying device ends the whole run: the
    per-flow recovery has not started yet, and a device that vanished mid
    install takes the whole suite with it. On this host the emulator is
    restarted by the system often enough that this is a real occurrence, not a
    hypothetical one.

    So a failed install is read the way a failed flow is read: the device is
    asked whether it is there. A device that answers means the *build* failed
    and retrying will not help; a device that does not answer means the AVD
    is rebooted and the install is tried again.

    Returns:
        The serial the APK was installed on, or None when the install could not
        be completed.
    """
    for attempt in range(2):
        cp = deps.gradle_install_debug(serial)
        if cp.returncode == 0:
            return serial
        health = deps.probe_device_health(serial)
        if health.state == "alive":
            logger.error(
                f"installDebug failed (rc={cp.returncode}) and the device "
                f"answers ({health.detail}) — the build failed, not the device"
            )
            return None
        logger.warning(
            f"installDebug failed (rc={cp.returncode}): {health.detail} — "
            f"rebooting the AVD (attempt {attempt + 1})..."
        )
        acquired = deps.acquire_device(serial)
        if not acquired:
            logger.error(
                f"could not recover {serial}: "
                f"{_EXIT_REASON.get(acquired.exit_code, 'unknown')}"
            )
            return None
        serial = acquired.serial
    logger.error("installDebug failed twice; the device is not usable")
    return None


def _report_is_fresh(report: Path, started_at: float) -> bool:
    """True when `report` exists and was written after the run started.

    A JUnit file from an earlier run is not evidence about this run, and a file
    that does not exist at all means the flow never reported.
    """
    try:
        return report.is_file() and report.stat().st_mtime >= started_at
    except OSError:
        return False


def _report_is_clean(report: pathlib.Path) -> bool:
    """Whether a flow's report says the flow passed.

    A report that carries a failure is not a finished flow: the flow ran and it
    did not pass, and running it again is the whole point of a resume. A report
    that says the flow passed is a finished flow, and the reason a resume
    exists at all is that ninety-four flows take about two hours — a device
    that loses the app in the middle of a run must not cost the whole run.
    """
    try:
        root = ET.parse(report).getroot()
    except (OSError, ET.ParseError):
        return False
    cases = list(root.iter("testcase"))
    if not cases:
        return False
    return all(case.find("failure") is None for case in cases)


def _write_environment(
    results_dir: Path,
    serial: str,
    deps: DeviceDeps,
    shard: int | None = None,
    shards: int | None = None,
) -> None:
    """Write down the environment the run happened in.

    A floor belongs to an environment. The number of flows that may fail on an
    emulator and the number that may fail on a phone are two different
    quantities, and a gate that compares a phone's number with an emulator's
    floor is not measuring anything. The gate reads this file and refuses to
    judge a run it cannot compare.

    The shard and the commit belong here for the same reason. A suite runs as
    several shards, and "the flows of shard 2 failed" is not a fact about the
    suite — it is a fact about one of four pieces of it, and a reader who
    cannot tell which piece is looking at a part and calling it the whole.
    The commit is the same: the file says which build produced the reports
    next to it, so a report and a checkout can be put back together.
    """
    payload = {
        "kind": "emulator" if serial.startswith("emulator-") else "device",
        "api": deps.device_api_level(serial),
        "device": deps.device_model(serial),
        "serial": serial,
        "apk_commit_sha": deps.apk_sha_from_device(serial),
        "commit": deps.git_sha(deps),
        "shard": shard,
        "shards": shards,
    }
    try:
        results_dir.mkdir(parents=True, exist_ok=True)
        (results_dir / "environment.json").write_text(
            json.dumps(payload, indent=2, ensure_ascii=False) + "\n", encoding="utf-8"
        )
    except OSError as exc:
        logger.warning(f"could not write the run's environment: {exc}")


def _write_run_summary(
    results_dir: Path,
    passed: list[str],
    failed: list[str],
    not_measured: list[str],
    retried: list[str],
) -> None:
    """Write the run's own account of itself, next to the reports.

    The gate reads the reports; a reader of the run needs the three numbers a
    report cannot carry: how many flows passed, how many failed, and how many
    were never measured at all.
    """
    try:
        results_dir.mkdir(parents=True, exist_ok=True)
        (results_dir / "run-summary.json").write_text(
            json.dumps(
                {
                    "passed": passed,
                    "failed": failed,
                    "not_measured": not_measured,
                    "retried": retried,
                },
                indent=2,
                ensure_ascii=False,
            )
            + "\n",
            encoding="utf-8",
        )
    except OSError as exc:
        logger.warning(f"could not write the run summary: {exc}")


def _reinstall_app(serial: str, deps: DeviceDeps, skip_install: bool) -> bool:
    """Put the app back on the device, and say whether it worked.

    Unlike a lost device, a missing app is recoverable: the APK can be
    installed again and the run can carry on. The flow that found the app
    missing was not measured, and stays unmeasured — reinstalling afterwards
    does not turn it into a verdict.
    """
    if skip_install:
        logger.error(
            "the app is not installed on the device, and --skip-install says "
            "not to install it — the run cannot continue"
        )
        return False
    logger.warning("the app is not on the device — installing it again")
    cp = deps.gradle_install_debug(serial)
    if cp.returncode != 0:
        logger.error(
            f"installDebug failed (rc={cp.returncode}); the app could not be put back"
        )
        return False
    if not deps.app_installed(serial):
        logger.error("the app was installed but is still not on the device")
        return False
    logger.info("the app is back on the device")
    return True


@click.command(
    help="Run Maestro UI flows against a connected Android device or emulator.",
    epilog=(
        "SERIAL, FLOW and TAGS env vars are also accepted for device, flow and "
        "tag selection — the `just` recipes pass them that way."
    ),
)
@click.option("--flow", "-f", "flow", default=None,
              help="Flow directory, file, or glob (default: Maestro/flows)")
@click.option("--tags", "-t", "tags", default=None,
              help="Comma-separated tags to filter; flow must declare one of them")
@click.option("--exclude-tags", "exclude_tags", default=None,
              help="Comma-separated tags to exclude; a flow declaring any of them is skipped")
@click.option("--serial", "-s", "serial", default=None,
              help="Pin a specific device serial (also set via SERIAL env var)")
@click.option("--skip-install", is_flag=True,
              help="Skip APK install (reuse whatever is on the device)")
@click.option("--allow-stale-apk", is_flag=True,
              help="Do not verify that the installed APK matches this checkout")
@click.option("--maestro-max-retries", type=int, default=2,
              help="Max device-recovery retries per flow (default: 2)")
@click.option("--maestro-cleanup", type=click.Choice(["all", "off"]),
              default="all", help="Fixture cleanup scope (default: all)")
@click.option("--junit-dir", "junit_dir", default=None,
              help="Directory for JUnit XML results (default: <repo>/build/maestro-results)")
@click.option("--dry-run", is_flag=True,
              help="Show which flows would run and exit; no device or APK needed")
@click.option("--shard", type=int, default=None,
              help="Run only flows for this shard (1-based, use with --shards)")
@click.option("--shards", type=int, default=None,
              help="Total number of shards (use with --shard)")
@click.option("--resume", is_flag=True,
              help="Skip the flows that already have a clean report from an earlier run")
@click.option("--keep-screen-on", is_flag=True,
              help="Leave the device's screen on when the run ends")
@click.option("--engine", type=click.Choice(list(ENGINES)), default=None,
              help=(
                  "Which executor runs the flows: 'maestro' (the Maestro CLI, the "
                  "default) or 'maestro-runner' (a Go binary that reads the same "
                  "flows without a JVM)"
              ))
@click.pass_context
def main(
    ctx: click.Context,
    flow: str,
    tags: str,
    exclude_tags: str | None,
    serial: str | None,
    skip_install: bool,
    allow_stale_apk: bool,
    maestro_max_retries: int,
    maestro_cleanup: str,
    junit_dir: str | None,
    dry_run: bool,
    shard: int | None,
    shards: int | None,
    resume: bool,
    keep_screen_on: bool = False,
    engine: str | None = None,
    deps: DeviceDeps | None = None,
) -> int:
    deps = deps or _default_device_deps()

    # The environment is a first-class way to select what runs. The `just`
    # recipes cannot pass a flag through to this script — they set the
    # variables instead — and until these three were read here, `FLOW` and
    # `TAGS` were silently dropped: `just gm agenda` ran the whole suite
    # (94 flows) instead of the agenda-tagged subset, and
    # `just ui-maestro <flow>` ran everything too. A selection that is
    # ignored is worse than no selection: the run looks like it did what was
    # asked and the report says otherwise.
    serial = serial or os.environ.get("SERIAL") or ""
    flow = flow or os.environ.get("FLOW") or "Maestro/flows"
    tags = tags if tags is not None else os.environ.get("TAGS", "")
    tags = tags or ""
    exclude_tags = exclude_tags if exclude_tags is not None else os.environ.get("EXCLUDE_TAGS", "")
    exclude_tags = exclude_tags or ""
    # The engine is a first-class choice, like the device and the flow set: it
    # decides who reads the YAML, and a run that quietly used a different one
    # than the reader expected would be a measurement of something else.
    engine = engine or os.environ.get("MAESTRO_ENGINE") or ENGINE_MAESTRO
    if engine not in ENGINES:
        logger.error(f"Unknown engine {engine!r}; known engines: {', '.join(ENGINES)}")
        return ctx.exit(EXIT_FAIL)
    if dry_run:
        flow_target = (ROOT / flow).resolve()
        all_flows = collect_flows(flow_target)
        tag_list = [t.strip() for t in tags.split(",") if t.strip()]
        exclude_tag_list = [t.strip() for t in exclude_tags.split(",") if t.strip()]
        selected = filter_flows_by_tag(all_flows, tag_list) if tag_list else list(all_flows)
        selected = filter_flows_excluding_tags(selected, exclude_tag_list)
        # An out-of-range shard is refused here as it is in a real run: a dry run
        # that quietly showed every flow under the heading "Shard 9 of 4" would
        # report a shard that cannot exist.
        if shards is not None and shard is not None and not (1 <= shard <= shards):
            logger.error(f"--shard must be between 1 and --shards (got {shard}, {shards})")
            return ctx.exit(EXIT_FAIL)
        if shards is not None and shard is not None:
            flows = [f for i, f in enumerate(selected) if (i % shards) == (shard - 1)]
            logger.info(f"Dry run — shard {shard}/{shards}")
        else:
            flows = selected
        tag_desc = f"tag filter ({tag_list or 'none'})" if tag_list else "no tag filter"
        exclude_desc = f", excluding {exclude_tag_list}" if exclude_tag_list else ""

        logger.info("Dry run — no device or APK required")
        logger.info(f"Flow target  : {flow_target.relative_to(ROOT)}")
        logger.info(f"Total discovered: {len(all_flows)}")
        logger.info(f"After {tag_desc}{exclude_desc}: {len(selected)}")
        if shards is not None and shard is not None:
            logger.info(f"Shard {shard}/{shards}: {len(flows)} of {len(selected)} flows")
        logger.info("\nFlows that would run:")
        for f in flows:
            logger.info(f"  {f.relative_to(ROOT)}")

        seed_variants = {"seed-task", "seed_task", "seedtask"}
        seed_dep_flows = [
            f.relative_to(ROOT) for f in flows
            if any(v in f.read_text() for v in seed_variants)
        ]
        if seed_dep_flows:
            logger.info(f"\nFlows referencing seed-task dependency ({len(seed_dep_flows)}):")
            for f in seed_dep_flows:
                logger.info(f"  {f}")

        return ctx.exit(EXIT_PASS)

    # The engine is checked here, after the dry run, and not before it.
    #
    # A dry run reads the flow files and prints what would run: it drives no
    # device and reads no YAML through an engine, so it needs no engine. The
    # check sat before it, and a dry run on a machine without the engine failed
    # with "the engine is not on PATH" — a selection that was perfectly
    # observable was reported as a broken run.
    #
    # The question asked is the bundle's, not the machine's: the real bundle
    # binds the machine's own PATH and refuses a run it cannot make, while a
    # bundle that fakes the runner runs the flow through the fake and needs no
    # binary. The check sat on the machine's PATH for both, so the tests that
    # drive the CLI through a fake runner failed on a machine without the
    # engine — the CI job that runs the tooling's own tests installs neither
    # engine, and those tests could not run there at all.
    if not deps.engine_ready(engine):
        if engine == ENGINE_MAESTRO_RUNNER:
            logger.error(
                "The maestro-runner engine is not usable here. It needs the "
                "release distribution — the binary plus the drivers/ directory "
                "next to it — on PATH or MAESTRO_RUNNER_HOME pointing at it; "
                "a copy of the binary alone cannot drive a device. "
                f"See Maestro/README.md, or run with --engine {ENGINE_MAESTRO}."
            )
        else:
            logger.error(
                f"The {engine} engine is not on PATH. Install it (mise installs it "
                f"from mise.toml) or run with --engine {ENGINE_MAESTRO}."
            )
        return ctx.exit(EXIT_FAIL)

    # ── Bridge policy ───────────────────────────────────────────────────────────
    #
    # The policy says which device commands the host bridge may run. It is read
    # before the device is even acquired: a run whose policy cannot be read
    # would fail every flow that needs the bridge, one by one, and the report
    # would read as a broken suite rather than as a broken configuration.
    try:
        policy = load_policy()
    except PolicyError as exc:
        logger.error(f"The bridge policy could not be loaded: {exc}")
        return ctx.exit(EXIT_FAIL)

    # ── Acquire device ─────────────────────────────────────────────────────────
    # No `if serial else None` guard: an empty pin means "whatever device is
    # available", not "no device". Guarding on it made every run with an unset
    # SERIAL fail before adb was ever called, which took out `just gm agenda`
    # (gate-maestro passes SERIAL="").
    logger.info("Acquiring device…")
    acq = deps.acquire_device(serial)
    if not acq:
        logger.error(f"Could not obtain a device: {_EXIT_REASON.get(acq.exit_code, 'unknown')}.")
        logger.error(deps.adb("devices") or "")
        return ctx.exit(EXIT_FAIL)
    # From here on the acquired serial is authoritative — using the original
    # (possibly empty) `serial` for install and flows would target nothing.
    serial = acq.serial
    logger.info(f"Device ready: {serial}")

    # ── One run per device ────────────────────────────────────────────────────
    #
    # A run drives the device: it installs an APK, resets the session and starts
    # a device server on the emulator. A second run on the same device does not
    # queue behind the first — the two device servers kill each other and every
    # flow fails within a second with `DeviceServerDiedException`, which reads
    # like a broken suite and is really two runners sharing one emulator.
    #
    # The lock is released when this process exits; a lock whose owner was
    # killed is taken over by the next run, so a crash cannot lock the device
    # out of use.
    lock = DeviceLock(serial)
    try:
        lock.acquire()
    except DeviceLocked as exc:
        logger.error(str(exc))
        return ctx.exit(EXIT_FAIL)
    # Released when the command returns — not when the process exits: the run
    # is what holds the device, and a process that runs one suite after another
    # must not lock itself out of the second one.
    ctx.call_on_close(lock.release)

    # The run is the last thing that touches the phone: an agent that leaves
    # the screen on drains the battery and lights the room. The callback runs
    # even when the run exits early, and `--keep-screen-on` keeps the screen
    # for a failure that has to be looked at. The wake is its counterpart:
    # the previous run may have slept this phone. Both happen under the device
    # lock, so a run that is refused the device does not touch a phone another
    # runner is using.
    if not keep_screen_on:
        ctx.call_on_close(lambda: _sleep_screen(serial, deps))
    # The orientation fixture gets its counterpart here: the run put the
    # device in portrait and switched automatic rotation off, and the person
    # who owns the device gets their own settings back when the run is over.
    # It is registered unconditionally — a fixture gives back what it took,
    # and `--keep-screen-on` is about the screen, not about the settings.
    #
    # It is registered last so that it runs first: the callbacks run in
    # reverse order, and the device is put back the way it was found while
    # its screen is still awake.
    ctx.call_on_close(lambda: restore_orientation(serial, deps))
    _wake_device(serial, deps)

    logger.info(f"=== Maestro on {serial} ({deps.device_model(serial)}) ===")
    logger.info(f"Engine: {engine}")
    if engine == ENGINE_MAESTRO_RUNNER:
        version = runner_version()
        logger.info(f"maestro-runner {version or 'unknown version'}")
        if version and version != MAESTRO_RUNNER_VERSION:
            logger.warning(
                f"this repository measured maestro-runner {MAESTRO_RUNNER_VERSION}; "
                f"the build on PATH is {version} — the numbers will not be comparable"
            )

    # ── Wake + unlock + IME ───────────────────────────────────────────────────
    # `prepare_device` prepares an emulator; a physical phone is left alone by
    # it. The runner still has to wake a phone it slept at the end of the last
    # run, and `_wake_device` is that counterpart.

    # ── Install APK ────────────────────────────────────────────────────────────
    if skip_install:
        logger.info("Skipping install (--skip-install)")
    else:
        logger.info("=== Installing debug APK ===")
        serial = _install_debug(serial, deps)
        if serial is None:
            return ctx.exit(EXIT_FAIL)

    # ── APK provenance ─────────────────────────────────────────────────────────
    if not allow_stale_apk:
        expected_sha = deps.git_sha(deps)
        installed_sha = deps.apk_sha_from_device(serial)
        if not installed_sha:
            logger.error("Cannot read build id from installed APK.")
            logger.error("The installed binary is unidentifiable; results prove nothing about this checkout.")
            return ctx.exit(EXIT_FAIL)
        if installed_sha != expected_sha:
            logger.error("Installed APK is not this checkout's build.")
            logger.error(f"  checkout: g{expected_sha}")
            logger.error(f"  installed: g{installed_sha}")
            return ctx.exit(EXIT_FAIL)
        logger.info(f"APK provenance OK: g{installed_sha}")
    else:
        expected_sha = None

    # ── Clear logcat ───────────────────────────────────────────────────────────
    deps.adb_on(serial, "logcat", "-c")

    # ── Collect flows ─────────────────────────────────────────────────────────
    flow_target = (ROOT / flow).resolve()
    all_flows = collect_flows(flow_target)
    if not all_flows:
        logger.error(f"No flow files matched '{flow_target}'")
        return ctx.exit(EXIT_FAIL)

    # Sharding: apply AFTER the tag filter, so a shard holds an equal share of
    # the flows the suite actually runs.
    #
    # Sharding the whole list first and filtering afterwards gave the smoke
    # suite shards of 7, 9, 4 and 7 flows: the runner that waits for the
    # largest one set the wall clock for every pull request, and the shard that
    # held four finished long before the others. Filtering first gives 7, 7, 7
    # and 6 — the same twenty-seven flows, twenty-two percent off the slowest
    # runner. The full suite selects no tag, so its shards are unchanged.
    if shards is not None and shard is not None and not (1 <= shard <= shards):
        logger.error(f"--shard must be between 1 and --shards (got {shard}, {shards})")
        return ctx.exit(EXIT_FAIL)

    tag_list = [t.strip() for t in tags.split(",") if t.strip()]
    exclude_tag_list = [t.strip() for t in exclude_tags.split(",") if t.strip()]
    flows = all_flows
    if tag_list:
        flows = filter_flows_by_tag(flows, tag_list)
        if not flows:
            logger.error(f"No flow files carry tag(s): {tags}")
            return ctx.exit(EXIT_FAIL)
    flows = filter_flows_excluding_tags(flows, exclude_tag_list)
    if not flows:
        if exclude_tag_list:
            logger.error(f"No flow files remain after excluding tag(s): {exclude_tags}")
        else:
            logger.error("No flows remain after tag filtering")
        return ctx.exit(EXIT_FAIL)

    if shards is not None and shard is not None:
        sharded: list[Path] = [
            f for i, f in enumerate(flows)
            if (i % shards) == (shard - 1)
        ]
        logger.info(f"Shard {shard}/{shards}: {len(sharded)} of {len(flows)} flows")
        flows = sharded

    if not flows:
        logger.error("No flows remain after sharding and tag filtering")
        return ctx.exit(EXIT_FAIL)

    logger.info(f"Running {len(flows)} flow(s):")
    for f in flows:
        logger.info(f"  {f.relative_to(ROOT)}")

    # ── Run each flow ──────────────────────────────────────────────────────────
    junit_path = Path(junit_dir) if junit_dir else ROOT / "build" / "maestro-results"
    passed: list[str] = []
    failed: list[str] = []
    #: Flows that were not measured: the app was not on the device while they
    #: ran. They are neither passed nor failed, and the report has to say so.
    not_measured: list[str] = []
    #: Flows that needed more than one attempt. A flow that passes on the
    #: second try is a passing flow, but it is also a flow that is not
    #: reliable, and merging the two facts loses the second one.
    retried: list[str] = []
    # The moment the run starts: a JUnit report older than this belongs to an
    # earlier run, and counting it as this run's report is how a flow that
    # never executed still looks like it passed.
    run_started_at = time.time()

    if resume:
        # A resume re-runs the flows that are not finished and leaves the ones
        # that are. The reports are the record: there is no second list that
        # could disagree with them.
        already = [
            f for f in flows if _report_is_clean(junit_path / f"{f.stem}.xml")
        ]
        if already:
            flows = [f for f in flows if f not in already]
            logger.info(
                f"Resume: {len(already)} flow(s) already have a clean report and "
                f"are not run again"
            )
        if not flows:
            logger.info("Resume: every selected flow already has a clean report")
            _write_environment(junit_path, serial, deps, shard, shards)
            _write_run_summary(junit_path, [], [], [], [])
            return ctx.exit(EXIT_PASS)

    _write_environment(junit_path, serial, deps, shard, shards)

    # ── Host bridge ────────────────────────────────────────────────────────────
    #
    # A Maestro script cannot reach the host: the engine has no shell, no Java
    # host access, and no `env` object. The flows that need to touch the device's
    # shell — set a system property, damage the app's encrypted store — need a
    # channel, and HTTP is the only one Maestro offers. The bridge is that
    # channel: it runs a *device* command through adb, and only the commands its
    # policy allows. See `maestro._bridge` and `maestro._policy`.
    bridge = Bridge(serial, policy=policy)
    bridge_url = bridge.start()
    logger.info(f"Host bridge: {bridge_url}")

    for index, flow_path in enumerate(flows):
        flow_name = flow_path.stem
        logger.info(f"\n=== {flow_name} ===")

        # The device is wiped before *every* flow, the first one included: the
        # device carries whatever the run before this one left on it, and a flow
        # that asserts an empty list must not be able to see it.
        #
        # This is also what a failing flow's leftovers meet: the artifacts
        # (screenshot, screen tree, logcat) are captured below, and the next
        # flow's wipe takes the rows away afterwards. Leaving them for the rest
        # of the shard makes every later flow that asserts an empty list fail on
        # the previous flow's data, and a suite whose failures cascade is a suite
        # that reports one defect as forty.
        if maestro_cleanup == "all":
            # The wipe is the whole scope: it needs no list of titles, which is
            # why the narrow scope is gone.
            deps.cleanup_run_fixtures(serial, maestro_cleanup, deps)

        # The orientation is a fixture too: a flow that rotates the device and
        # fails leaves it rotated, and the next flow is then measured against a
        # screen Maestro cannot reason about. It is put back before the flow.
        reset_orientation(serial, deps)

        # The session is reset before the flow, not after it: a flow that ends
        # signed out must not decide the session of the flow after it, and the
        # reset is a different kind of fixture from the content wipe above.
        reset_session(serial, deps)

        try:
            ok, _run_id, attempts = run_one_flow(
                flow_path=flow_path,
                serial=serial,
                junit_dir=junit_path,
                skip_install=skip_install,
                allow_stale=allow_stale_apk,
                max_retries=maestro_max_retries,
                expected_sha=expected_sha or "",
                deps=deps,
                bridge_url=bridge_url,
                engine=engine,
            )
        except AppMissingError as exc:
            # The app is not on the device. The flow did not fail — it was not
            # measured, and the report it would have left behind says so in a
            # way the gate would read as a verdict. The runner removes that
            # report; here the flow is recorded as unmeasured and the app is
            # put back, so the flows after it are measured properly.
            logger.error(f"the flow was not measured: {exc}")
            not_measured.append(flow_name)
            if not _reinstall_app(serial, deps, skip_install):
                not_run = [f.stem for f in flows[index + 1:]]
                logger.error(
                    f"the app could not be put back on the device; the run stops "
                    f"here. {len(not_run)} flow(s) did not run: "
                    f"{', '.join(not_run) if not_run else 'none'}"
                )
                bridge.stop()
                _write_run_summary(junit_path, passed, failed, not_measured, retried)
                logger.error(
                    "=== Maestro flows did not finish — the app was gone from the device ==="
                )
                return ctx.exit(EXIT_FAIL)
            continue
        except DeviceLostError as exc:
            # The device is gone. The remaining flows did not run, and they are
            # not failures: they are flows that were never reached, and the
            # report has to say which. Continuing would turn one lost device
            # into ninety failures and hide the cause.
            not_run = [f.stem for f in flows[index + 1:]]
            logger.error(f"the run stopped: {exc}")
            logger.error(
                f"{len(not_run)} flow(s) did not run because the device was lost: "
                f"{', '.join(not_run) if not_run else 'none'}"
            )
            bridge.stop()
            _write_run_summary(junit_path, passed, failed, not_measured, retried)
            logger.error("=== Maestro flows did not finish — the device was lost ===")
            return ctx.exit(EXIT_FAIL)

        if attempts > 1:
            retried.append(flow_name)
            logger.warning(
                f"{flow_name}: passed on attempt {attempts} — the flow is not "
                f"reliable, and this is not the same as a flow that passed first time"
            )
        if ok:
            passed.append(flow_name)
        else:
            failed.append(flow_name)
            deps.capture_artifacts(serial, flow_name, junit_path / flow_name, deps)

    # The bridge has served every flow; nothing may reach the host after this.
    bridge.stop()

    _write_run_summary(junit_path, passed, failed, not_measured, retried)

    # ── Every selected flow must have reported ────────────────────────────────
    #
    # A flow that Maestro never executed leaves no JUnit file. Without this
    # check the flow is simply absent from `passed` and `failed`, the run ends
    # with "flows passed", and the green says nothing about the flow that was
    # supposed to run. The report must also be *this* run's report: a file left
    # over from an earlier run is not evidence.
    unreported = [
        flow.stem
        for flow in flows
        if not _report_is_fresh(junit_path / f"{flow.stem}.xml", run_started_at)
    ]
    # A flow that was not measured is not a flow that produced no report: the
    # first is a statement about the device, the second is a statement about
    # the run. They are reported separately, and the second is the worse one.
    unmeasured = [stem for stem in not_measured if stem in unreported]
    unreported = [stem for stem in unreported if stem not in not_measured]
    if unmeasured:
        logger.error(
            f"{len(unmeasured)} flow(s) were not measured because the app was not "
            f"on the device: {', '.join(unmeasured)}"
        )
        logger.error(
            "A flow that was not measured carries no verdict. It is not a "
            "failure, and it is not a pass — re-run the suite to measure it."
        )
    if unreported:
        logger.error(
            f"{len(unreported)} flow(s) produced no JUnit report and cannot be "
            f"counted as passed: {', '.join(unreported)}"
        )
        logger.error(
            "A green run must mean every selected flow ran. Investigate the "
            "device state and the flow output; do not lower the bar."
        )
    if unmeasured or unreported:
        return ctx.exit(EXIT_FAIL)

    # ── Crash triage ──────────────────────────────────────────────────────────
    if deps.device_alive(serial):
        logcat = deps.adb_on(serial, "shell", "logcat", "-d") or ""
        crashes = re.findall(
            r"FATAL EXCEPTION|AndroidRuntime.*com\.singularity\.todo",
            logcat, re.IGNORECASE
        )
        if crashes:
            logger.error("=== App crashes detected in logcat ===")
            for c in crashes[:20]:
                logger.error(c)
    else:
        logger.warning("=== No device at end of run; crash triage skipped ===")

    # ── Summary ───────────────────────────────────────────────────────────────
    if passed:
        logger.info(f"Passed ({len(passed)}): {', '.join(passed)}")
    if failed:
        logger.error(f"Failed ({len(failed)}): {', '.join(failed)}")
    if not_measured:
        logger.error(
            f"Not measured ({len(not_measured)}): {', '.join(not_measured)} — the "
            f"app was not on the device while they ran"
        )
    if retried:
        logger.warning(
            f"Retried ({len(retried)}): {', '.join(retried)} — these flows passed, "
            f"but not on the first attempt"
        )

    if not failed and not not_measured:
        logger.info("=== Maestro flows passed ===")
    else:
        logger.error("=== Maestro flows failed ===")

    return ctx.exit(EXIT_FAIL if (failed or not_measured) else EXIT_PASS)


# Import at bottom to avoid circular import with _runner → _device → _provenance → …
from emulator.maestro._runner import (  # noqa: E402
    _EXIT_REASON,
    AppMissingError,
    DeviceLostError,
    run_one_flow,
)
