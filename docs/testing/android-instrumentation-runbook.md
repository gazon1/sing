# Android instrumentation runbook — the device tier

The device tier is `:androidApp:connectedDebugAndroidTest`: the only verification
surface in this repository that runs the app on a real Android runtime. It is also
the slowest and the flakiest, which is why it does not gate a pull request.

This page is the work order for that tier. The Maestro side of the Android story
is a different file — `android-tier-runbook.md` — because it answers a different
question: not "does the app run" but "did the scenario matrix record a result".

## The two tiers

| Tier | What runs | When | Blocks a merge? |
|---|---|---|---|
| **smoke** | one class (`AppStartupTest`) | every push to a pull request | **no** — advisory |
| **full** | the whole instrumented suite | nightly (03:00 UTC), push to `main`, tag `v*`, manual dispatch, and any pull request labelled `run-device-tests` | it fails the job, but the job is not a required check |

The smoke tier exists because "the tier only runs at night" is a defect wearing the
costume of a decision: between two nightlies, a pull request that breaks the app on
startup is indistinguishable from one that does not. The smoke tier answers that
question on every push, in the time it takes to boot an emulator, and it is
advisory because the emulator is the flakiest thing in this CI — a flaky gate is
worse than no gate, because people learn to ignore it.

The full tier is the one a human asks for. It is the one whose report the floor
(`config/docs/instrumented-test-floor.txt`) is measured against.

## The `run-device-tests` label

The full tier on a pull request is requested by adding a label. It is a label
rather than a `/run` comment because GitHub Actions can trigger on a label
(`pull_request: types: [labeled]`) and cannot trigger on a comment.

**Apply it:**

```bash
gh pr edit <number> --repo gazon1/sing --add-label "run-device-tests"
```

**Remove it when you are done** — a pull request that keeps the label starts the
full suite on every push to it.

### The label is repository metadata, and metadata can go missing

A label is not a file in this repository. It lives in the repository's settings, it
is not in any commit, and it can be deleted by anyone with write access — or by
an export/import of the repository settings, or by a fresh clone of the same
project into a different account. When it is gone, the workflow does not fail: the
`plan` job computes the tier from the labels it can see, finds none, and runs the
smoke tier. A pull request can therefore be waiting for a full run that will never
start, and the only symptom is that the full tier never appears.

**Check that it exists:**

```bash
gh label list --repo gazon1/sing --search "run-device-tests"
```

**Recreate it if it does not:**

```bash
gh label create "run-device-tests" --repo gazon1/sing \
  --description "Run the full Android instrumented suite on this pull request" \
  --color "0E8A16"
```

The colour is the one the label was created with; it is not meaningful, but a
recreated label with a different colour looks like a different label in the
pull request's sidebar, and a person deciding whether to add it will notice that
before they notice that it is missing.

## Running the tier locally

The device tier is a hook of its own in `hk.pkl`, not a step of the local loop:

```bash
hk run device            # or: just tests::check-device
```

It runs three steps, one after another: `scripts/android-instrumentation.py`
(the instrumented suite on the attached device), the floor check against the
report that step leaves, and `scripts/maestro-flows.py` (the Maestro flows on
the same device).

The hook is not part of `hk check`, so no profile runs it and CI does not run
it: the tier needs hardware, and its verdict is not the loop's verdict.

The switches inside the steps are the caller's:

- `SKIP_ADB=1` — the instrumentation step does not touch adb at all. This is
  how the wiring is exercised on a machine with no device attached.
- `RUN_MAESTRO=1` — the flows run. Without it the step says so and passes.
- `MAESTRO_TAGS` (default `smoke`) and `SKIP_INSTALL=1` — which flows, and
  whether the debug build is installed first.

A run that does not happen leaves nothing behind. The instrumentation step
clears the report and the recorded device *before* it starts, so the floor
step after it has no report of an earlier run to price — the floor is a
two-sided ratchet, and a stale report fails it for a coverage drop that never
happened. The flows are pinned to the recorded device only while that device
is attached; when it is gone, the Maestro runner picks one, as it did before
the lane was split. `SERIAL` in the environment overrides both and is used as
it is.

## Reading a failure

A red device run leaves three artifacts, and they are uploaded unconditionally —
not only when something broke. A report that exists only after a failure cannot
answer "did `NavigationSmokeTest` pass on `abc1234`", which is exactly the
question a nightly run gets asked the next morning.

| Artifact | What it holds |
|---|---|
| `android-instrumentation-reports-<run_id>` | the JUnit XML and the HTML report of the run |
| `android-failure-diagnostics-<run_id>` | the failure bundle: screenshot, screen tree, step log, environment |
| `android-failure-logcat-<run_id>` | logcat, written when the run failed or executed zero tests |

The failure bundle is the one that answers "what was on the screen". It is
written by the test that failed, travels through the shell's directory on the
device (AGP uninstalls the app under test when the run ends, and an app's private
directory is deleted with it), and is pulled into `androidApp/build/diagnostics/`
by `scripts/run-android-ui-tests.py`.

The step log inside it is the record of what the test *did*, not only of what it
waited for: every click, every text entry and every back press is written before
the action is taken, so a failure names the last thing the test did rather than
leaving it to be guessed from the screenshot.

### "exited 0 having run 0 tests"

`connectedDebugAndroidTest` exits 0 when the app under test dies before the first
assertion: no test ran, nothing failed, and the report is a green line. The
script `run-android-ui-tests.py` treats that as a failure and says so, and it is
the reason the step refuses to call a run a pass on the strength of an exit code
alone.

### "the app shell was never on screen"

`AssertionError: Expected the app shell (bottom navigation) to be on screen
within 30000ms, and it never was` is not necessarily about the shell. Open the
failure bundle's `tree.txt` and read it: on 2026-12-11 it carried
`com.android.systemui:id/notification_panel` and
`com.android.systemui:id/keyguard_long_press` — the emulator's own lock screen,
drawn over the app (run 48683044620: twenty-two of the seventy tests, in twelve
of the twenty-four suites).

The cause was the device, not the app: the screen of an AVD goes off on its
own, and the lock screen and the notification shade that come up over the app
are real windows. The preparation asks the device to keep its screen on (the
screen-off timeout is set to the platform's "never"), dismisses the keyguard
and collapses the shade; the runner asks for the preparation again after the
build, because an emulator that rebooted in the meantime comes back with the
default timeout, and again every ten seconds while the suite runs, because the
shade came up *during* the run (the last application activity in that logcat
is at 00:46:50 and the first bundle with a shade in it is at 00:47:49) and a
preparation that happens once is a preparation that can be undone. ADR
`docs/decisions/2026-12-11-the-emulator-keeps-its-screen-on-for-the-run.md`.

### Verifying that a failure keeps its evidence

The three artifacts above are only worth what a failed run can show. To prove the
retention end to end, inject a failure — add a temporary test that records a step
and then fails, run only that class, and check that every artifact landed:

```bash
cat > androidApp/src/androidTest/kotlin/com/singularity/todo/ui/FailureInjectionProbeTest.kt <<'EOF'
package com.singularity.todo.ui

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.singularity.todo.testing.InstrumentedTestBase
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FailureInjectionProbeTest : InstrumentedTestBase() {
    @Test
    fun a_deliberate_failure_leaves_its_evidence() {
        step("first step — passes") { }
        step("second step — raises the failure") {
            fail("injected failure")
        }
    }
}
EOF

SERIAL=<device-serial> \
  GRADLE_ARGS="-Pandroid.testInstrumentationRunnerArguments.class=com.singularity.todo.ui.FailureInjectionProbeTest" \
  python3 scripts/run-android-ui-tests.py
rm androidApp/src/androidTest/kotlin/com/singularity/todo/ui/FailureInjectionProbeTest.kt
```

Measured on 2026-11-09 on the phone (`RMX3938`, API 35), all four held:

- `androidApp/build/outputs/androidTest-results/connected/debug/*.xml` — the
  testcase with `failures="1"` and its message, not an empty suite;
- `build/android-ui-results/logcat.txt` — the device log from the failing run;
- `androidApp/build/diagnostics/FailureInjectionProbeTest/attempt-1/` —
  `screenshot.png` (a real 720×1600 PNG), `tree.txt`, `steps.txt` naming both
  steps and the failed one, and `environment.txt` with the auth bypass, the
  session, the device and the build's `versionName`;
- `scripts/instrumented-run-summary.py` verdict `failed`, naming the test.

The same run with a class name that does not exist reported `did not run`, and a
report file that is not XML reported `could not read` — the two states a green
line must not be mistaken for.

## Reproducing a run locally

```bash
ensure-emulator                                  # the repo's single recovery primitive
ANDROID_SERIAL=emulator-5554 python3 scripts/run-android-ui-tests.py
```

The auth bypass is not optional. Without it the app opens on the sign-in
screen, and every assertion about the shell is made against a screen in front
of the one it describes. A debug build carries it by default now — ADR
`2026-10-27-the-debug-build-starts-signed-in` — so the local run needs nothing
extra:

```bash
python3 scripts/run-android-ui-tests.py
```

The property still has to reach the *build* as well as the test when it is
passed, which is why the script appends `GRADLE_ARGS` to both halves of the
run instead of letting the caller pass them separately.

To run one class — the smoke tier, locally:

```bash
GRADLE_ARGS="-Pandroid.testInstrumentationRunnerArguments.class=com.singularity.todo.ui.AppStartupTest" \
  python3 scripts/run-android-ui-tests.py
```

## The floor

The full tier's size is gated: `scripts/check-instrumented-test-floor.py` reads
the run's report and fails when the suite is smaller than the floor records. A
suite that runs on a schedule is a suite whose size nobody watches — a deleted
test class leaves the run green, because the report lists the tests that are left.

The floor is a floor, not a target. It is raised in the same commit that adds
tests, and it is never lowered to make a run pass.

The smoke tier is not measured against it: the smoke ran one class on purpose,
so its report is below the floor by construction.

## What this tier does not prove

- **Nothing about the scenario matrix.** The device tier produces instrumentation
  reports, not Maestro scenario results. The android column of the matrix stays
  `not-run` until the flows carry a `scenario:` tag — see
  `docs/testing/android-tier-runbook.md`.
- **Nothing about the product on a real device.** The tier runs on an emulator.
  A real device has a real screen, real sensors and a real Play Store, and none
  of that is covered here.
- **Nothing about a run that did not happen.** A skipped workflow, a runner that
  never got a machine, a job that was cancelled — the artifacts say what ran.
  An empty artifact set is a measurement of "nothing ran", not of "everything
  passed".

## Real-device Maestro run

One command, on the phone:

```bash
SERIAL=<device-serial> just tm Maestro/flows/<flow>.yaml
```

The runner installs the debug APK — and a debug build carries the auth bypass
by default now (ADR `2026-10-27-the-debug-build-starts-signed-in`), so the app
opens on the agenda and not on the sign-in screen. It restarts the app between
the flows and wipes the content the previous flow left. Nothing is built or
installed by hand, and the binary cannot be the wrong one by accident.

The phone must be unlocked: the runner wakes and unlocks emulators, and a
physical device belongs to a person.

Gotcha: `launch-clean.yaml` uses `clearState: false` (for real-auth runs). On a bypass
build the persisted session is unnecessary and can mask the bypass, hence the session
reset the runner does between flows.

## Links

- `docs/decisions/2026-10-07-the-instrumentation-tier-ran-in-no-ci-job.md` — why
  the tier is a separate workflow rather than a registry gate
- `docs/decisions/2026-10-20-android-instrumented-smoke-on-every-pr.md` — why
  the smoke tier is advisory and what it buys
- `docs/decisions/2026-10-20-android-failure-bundle-travels-through-the-shell.md`
  — why the bundle travels through the shell
- `.github/workflows/android-device-tests.yml` — the tier decision itself
