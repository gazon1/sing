---
created: 2026-12-11
tags: [ci, testing, emulator, android]
status: accepted
---

# The emulator keeps its screen on for as long as the run lasts

## Context

The `Android device tests` job was red on `main` on 2026-12-11 (run
48683044620): twenty-two of the seventy instrumented tests failed, in twelve
of the twenty-four suites, with

```
AssertionError: Expected the app shell (bottom navigation) to be on screen
within 30000ms, and it never was.
```

The message names the shell, and the shell was not the problem. The failure
bundle each suite leaves behind carries the answer: the dumped hierarchy is
`com.android.systemui:id/notification_panel` and `com.android.systemui:id/keyguard_long_press`
— the emulator's own notification shade and lock screen, drawn over the app,
and *not one node of the app*. The screenshot of the same moment still shows
the app: a screen that has gone off keeps the last frame, and the hierarchy
belongs to the lock screen that came up over it.

The logcat of the same run shows `UiDevice: Executing shell command: wm
dismiss-keyguard` roughly every thirty seconds: the platform's own answer to a
keyguard it cannot get rid of, asked over and over. It cannot get rid of it,
because a keyguard under an open notification shade is not a keyguard that
`dismiss-keyguard` clears.

The failures also have a time. The last application activity in that logcat
is at 00:46:50 and the first bundle with a shade in it is at 00:47:49: the
lock screen came up *in the middle of the run*, minutes after the device had
been prepared and while the assertions were being made. The preparation that
wakes the device (`scripts/src/emulator/_startup.py::prepare_device`) runs
*before* the multi-minute Gradle build — so whatever it does is undone while
the build runs, and it is undone again the next time the screen goes off.

The Maestro runs were measured on the same kind of device and carry the same
shape: their failure dumps show the same shade and the same keyguard.

## Idea

The preparation that already exists — the one that wakes the device, unlocks
it, hides the AVD's error dialogs and takes the soft keyboard out of the way —
also tells the device to keep its screen on for the length of the run.

## Decision

`prepare_device` sets the screen-off timeout to the platform's own "never"
(`2147483647` ms), dismisses the keyguard and collapses the notification
shade, on the emulator only. The instrumentation runner asks the emulator
module for the preparation twice: once before the build, and once more after
it, because the build takes minutes and an emulator that rebooted in the
meantime comes back with the default timeout.

And it asks for it again every ten seconds while the suite runs. A preparation
that happens once is a preparation that can be undone, and the logcat says it
was undone: the shade was in front of the app at 00:47:49, long after the
preparation at the start of the run. Ten seconds is shorter than the
thirty seconds the shell probe gives an assertion, so a screen that goes off
is recovered inside the window of the assertion it would otherwise have
failed.

The setting is the screen-off timeout, and not `svc power stayon true`: an AVD
reports `USB powered: false`, so the platform answers the request with
`mStayOn=false` and the screen sleeps anyway. Measured on an API 36 image on
2026-12-11: with the default timeout the device reports `mWakefulness=Asleep`
after thirty seconds; with the timeout set to "never" it reports
`mWakefulness=Awake` and the app keeps the focus.

## Rationale

- **One owner for the meaning.** The repository already has a single place
  that says what a prepared device is — `prepare_device` — and three callers
  (the acquisition, the Maestro runner, the e2e script). A second copy of the
  preparation in the instrumentation runner would be the copy that drifts.
- **The setting that decides.** Two settings look like they would do the job
  and only one of them does; the one that does not (`stayon`) is the one a
  reader would reach for first, and it fails silently — the device sleeps and
  the failure is reported as an assertion about the app.
- **A phone is still left alone.** The preparation touches an emulator only.
  A phone belongs to a person, and the runner keeps the wake it always had.
- **A number of minutes would be a guess.** The build alone can take ten
  minutes before the first test starts, and a timeout that is merely long
  enough is a timeout that eventually fires in the middle of a suite.
- **The recovery has two halves.** `wm dismiss-keyguard` clears a keyguard;
  `cmd statusbar collapse` clears the shade that is drawn over it. Only the
  first half was there, and the CI logcat shows it being run every
  thirty-one seconds against a screen it could not clear.
- **A preparation is a moment, not a state.** The device is prepared again
  and again for as long as the suite runs, because the thing that undoes the
  preparation is the passage of time, and the suite is measured in minutes.

## Consequences

- The instrumented suite measures the app and not the lock screen. The
  failures of 2026-12-11 have a cause that can be taken away, and the runbook
  says so.
- A device that is prepared stays awake until the runner asks it to sleep (the
  Maestro runner does that at the end of its run); the instrumentation runner
  leaves the device as it found it, awake.
- The screen-off timeout is a runtime setting of the AVD: an emulator that
  reboots loses it, which is why the runner prepares the device again after
  the build.
- The keeper asks for the preparation every ten seconds, and the preparation
  is seven adb calls: the suite pays a rounding error for it. A device that
  stopped answering is not the keeper's problem — the runner reports a lost
  device on its own, and the keeper never takes the suite's diagnostics with
  it.

## Links

- `scripts/src/emulator/_startup.py`, `scripts/run-android-ui-tests.py`,
  `docs/testing/android-instrumentation-runbook.md`
- [2026-10-16-android-instrumentation-runs-through-the-emulator-module.md](2026-10-16-android-instrumentation-runs-through-the-emulator-module.md)
- [2026-10-13-ensure-device-acquires.md](2026-10-13-ensure-device-acquires.md)
- gazon1/sing#3439
