---
title: 'Desktop test timeouts are named hang detectors, and load-only failures are visible'
date: 2026-12-14
status: accepted
tags: ['testing', 'desktop-compose', 'gradle', 'junit']
issue: '#3540'
---

# Desktop test timeouts are named hang detectors, and load-only failures are visible

## Context

The slow desktop population failed on one to four tests per run, with a
different set each time. The same tests pass alone. Two budgets were being
spent under parallel load: `runTest`'s hidden one-minute default and a
ten-second Compose condition wait in `SyncSettings01ScenarioTest`.

The sync failure also exposed a readiness race under the timeout: the test
clicked the interval row in the ViewModel's initial frame, when automatic sync
is still shown as off. The interval was persisted, but the production code
correctly did not re-arm sync from that frame. An adopted per-scope row can also
inherit the legacy "off" preference, so the isolated run had depended on whether
that row existed yet. The scenario now seeds auto-sync as its explicit
precondition and waits for the state to reach the UI.

`runDesktopComposeUiTest` creates an outer `runTest` before it constructs the
desktop test. Passing `testTimeout` to that function changes the inner Compose
test, not the outer test body, so an explicit desktop budget has to construct
`DesktopComposeUiTest` and call `runTest` directly.

## Idea

A desktop test owes the reader a verdict on its behavior, not a number from a
quiet machine. Its wall-clock timeout is a hang detector: long enough to let a
loaded runner mount the app and cross a real persistence boundary, short enough
that a deadlock still has a bounded failure. The same test can also be marked
as load-sensitive so a red slow population is distinguishable from a red
behavioral test.

## Decision

- `DESKTOP_TEST_TIMEOUT` is five minutes and is passed to the real `runTest` by
  the shared desktop harness. It matches the shared JVM suite's existing
  five-minute hang detector.
- `DESKTOP_CONDITION_TIMEOUT_MS` is thirty seconds. It is used for an
  asynchronous condition that must become true in the full app; the previous
  ten seconds expired under the loaded slow population.
- `SyncSettings01ScenarioTest` seeds automatic sync on and waits for that loaded
  state before tapping the interval row. The timeout is a hang bound; it does not
  stand in for the readiness condition.
- Desktop classes whose result can depend on host load carry
  `@Tag("slow:load")` in addition to `@Tag("slow")`.

The timeouts are not latency assertions. They are chosen as the point where a
test that should have finished is treated as broken, while leaving enough time
for a cold composition and a real persistence write on a loaded host.

## Rationale

The one-minute default belonged to the library, not to the desktop harness, and
the ten-second wait was a local magic number. Both failures looked like test
bugs because neither budget stated what the test was waiting for. Naming both
puts the measurement in one place and makes a future change reviewable instead
of appearing as an unrelated timeout bump.

## Consequences

- A hung desktop test fails after five minutes with the harness's diagnostics,
  not after one minute with an `UncompletedCoroutinesError` that hides which
  body was still running.
- The sync settings test waits long enough for its synchronous re-arm and
  asynchronous persistence under load, while still failing when the producer
  never answers.
- A load-only failure can be selected deliberately with
  `-Ptest.tags=slow:load` and no longer disappears into the generic slow half.
- The closed slow-subtag vocabulary gains one entry, so a typo still fails
  `TestTagCoverageTest` rather than silently selecting nothing.

## Links

- `desktopApp/src/jvmTest/kotlin/com/singularity/todo/test/helpers/DesktopTestTimeouts.kt`
- `desktopApp/src/jvmTest/kotlin/com/singularity/todo/test/helpers/DesktopAppHarness.kt`
- `shared/src/jvmTest/kotlin/com/singularity/todo/arch/TestTagCoverageTest.kt`
- `docs/architecture/tests.md`
