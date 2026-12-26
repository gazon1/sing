---
title: "The JVM background work runs on the published KMP WorkManager backend"
date: 2026-12-26
status: accepted
tags: ['background-work', 'jvm', 'library']
---

# The JVM background work runs on the published KMP WorkManager backend

## Context

The Desktop background executor was an in-process coroutine loop
(`JvmBackgroundWorkScheduler`). It had no single-flight slot the library could own, no
engine that measured a retry back-off, and no way to answer "what is the state of this
job" from outside the process. The published KMP WorkManager JVM backend (v4.1.0) has
all three, so #4013 makes it the execution substrate behind the existing
`BackgroundWorkScheduler` port. The port, the catalogue, the jobs and the sync entry point
stay exactly where they are: the library owns the execution, Sing owns the policy.

Three properties of the published artifact are not visible from its API and decide the
shape of the adapter. All three were read out of the shipped bytecode, not out of the
documentation:

1. **`ExistingPolicy.QUEUE_ONE_FOLLOW_UP` drops the delay.** The engine rewrites the
   follow-up plan to a one-shot with delay `0` (`JvmTaskEngine.asFollowUpPlan`). A
   successor asked for "tomorrow at 04:20" therefore runs *immediately* after the current
   run ends, and a worker that re-arms itself produces a chain of immediate executions.
   The policy means "run once more as soon as the current run is over"; it is not a
   wall-clock schedule.
2. **The core is compiled against `kotlinx-datetime` 0.6.1 and still calls
   `kotlinx.datetime.Instant`**, the class 0.8.0 removed. On a plain 0.8.0 classpath the
   recurrence arithmetic dies with a `NoClassDefFoundError` the moment it computes its
   first boundary, and the daily and weekly schedules never fire - silently.
3. **The backend declares no `NETWORK_CONSTRAINTS` capability** and refuses a request
   that asks for one with `BackendResult.Unsupported(NETWORK_CONSTRAINTS)`. There is no
   way to express `BackgroundJob.requiresNetwork` on the JVM backend, and no connectivity
   monitoring behind it.

The third one is the blocking one: Sing has no network-eligibility gate of its own on the
Desktop path (`SyncPushJob` enters `SyncRepository.syncOnce`, and the only connectivity
probe in the tree is a UI probe), so `requiresNetwork` would become a promise nobody
keeps.

## Idea

1. **Express the wall-clock schedules with `QUEUE_ONE_FOLLOW_UP`**, as the first version of
   the adapter did. It is the policy the library documents for "one more run" - and it
   cannot express "tomorrow at 04:20" at all.
2. **Let the backend's own calendar recurrence own the wall-clock schedules**
   (`BackendRecurrenceRequest` with a `RecurrenceRule` and the zone), and use the policy
   only where it means what it says. The engine derives the next boundary from the clock
   after every run, which is the arithmetic Sing's own `JobScheduleMath` performs.
3. **Align `kotlinx-datetime` to the `0.8.0-0.6.x-compat` build**, the artifact JetBrains
   publishes for consumers compiled against 0.6.x: the 0.8.0 code with the 0.6.x API
   restored. The alignment belongs to the JVM variant only, because the library that
   needs it is a JVM-only dependency.
4. **Delete `JvmBackgroundWorkScheduler` now that the graph binds the new backend.** The
   two implementations are not equivalent: the old one had no network gate either, but it
   also had no promise it could not keep.

## Decision

**The published backend is the JVM execution substrate; the wall-clock schedules use its
calendar recurrence; the JVM variant of the shared module aligns `kotlinx-datetime`; and
the previous implementation stays until the network invariant has an answer.**

- `KmpWorkManagerBackgroundWorkScheduler` implements the port and owns nothing but the
  backend commands. `Daily` and `Weekly` are armed as a recurrence of the backend;
  `Periodic` is a periodic trigger of the backend; `OnDemand` is `operations.runNow`.
- The successor of a daily or weekly job is the backend's own recurrence. The worker still
  *awaits* the re-arm and does not report success when the backend refused it - the
  registration that owns the successor is confirmed while the worker runs, and a refused
  re-arm becomes a retry with the existing attempt cap.
- `kotlinx-datetime` resolves to `0.8.0-0.6.x-compat` on the JVM variant only. The
  Android artifact keeps plain `0.8.0`.
- `JvmBackgroundWorkScheduler` stays in the tree, unwired, and says why in its KDoc: the
  network contract is the one invariant the new backend cannot honour yet, and deleting
  the old implementation would trade a documented gap for an undocumented one.

## Rationale

The port is the contract, and the library is the substrate. Everything Sing owns - the
catalogue, the schedule shape, the job body, the retry policy, the sync entry point -
stays in Sing; the library only decides *when* a run happens and *how long* it waits
before the next one.

Idea 1 is the only one of the four that the published engine contradicts: the follow-up
plan loses its delay, so a daily job armed that way runs again immediately and forever.
The failure is silent - the task stays `Enqueued` and fires in a tight loop - which is the
kind of defect that survives a green build. Idea 2 uses the shape the engine actually
implements, so the boundary is derived where it is meant to be derived, by the clock the
adapter injects.

Idea 3 is not a preference: the 0.6.x API the library calls is gone from 0.8.0, and the
compat build is the artifact that carries both. Scoping it to the JVM variant keeps the
Android dependency graph untouched.

Idea 4 is the one the pull request cannot decide alone. `requiresNetwork` is honoured on
Android and cannot be honoured on the JVM backend, and Sing has no gate of its own to fall
back on. Deleting the old implementation would make the gap invisible; keeping it, with
the reason written down, keeps the gap reviewable.

## Consequences

- The Desktop background work has a single-flight slot, a retry back-off and a queryable
  task state, and its daily and weekly boundaries are computed by the engine instead of by
  a hand-rolled loop.
- The JVM variant of the shared module resolves `kotlinx-datetime` to
  `0.8.0-0.6.x-compat`. The Android variant is unchanged.
- `BackgroundJob.requiresNetwork` is **not** honoured on the JVM. A network-dependent job
  runs whether the host has a connection or not; the adapter logs the gap once and the job
  itself has to cope with a failed cycle. This is a known, documented gap against the
  Android contract (`NetworkType.CONNECTED`), not a solved problem.
- `JvmBackgroundWorkScheduler` is unwired until that gap is closed. It is recorded in
  `scripts/find-unwired-surfaces-baseline.txt` with this ADR as its reference.
- The adapter depends on three properties of the published engine that are not part of its
  API: the follow-up plan drops its delay, the recurrence arithmetic needs the 0.6.x
  datetime API, and the engine refuses network constraints. A future version of the
  library has to be checked against all three.

## Links

- `shared/src/jvmMain/kotlin/com/singularity/todo/core/work/KmpWorkManagerBackgroundWorkScheduler.kt`
  - the adapter and the three properties it is written against.
- `shared/src/jvmMain/kotlin/com/singularity/todo/core/work/JvmBackgroundWorkScheduler.kt`
  - the implementation that stays until the network invariant has an answer.
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/work/KmpWorkManagerBackgroundWorkSchedulerTest.kt`
  - the behaviour of the adapter over the published backend.
- `gradle/libs.versions.toml` - the `kotlinx-datetime` versions and why they differ per
  variant.
- Issue gazon1/sing#3930, gazon1/sing#4010 - the background work on the JVM.
- Issue gazon1/kmpworkmanager#61 - the open network-constraint question in the library.
