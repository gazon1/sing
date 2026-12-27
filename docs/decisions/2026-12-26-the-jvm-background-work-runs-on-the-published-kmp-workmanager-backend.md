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
engine that measured a retry back-off, no way to answer "what is the state of this
job" from outside the process, and no durable state at all: a schedule died with the
process. The published KMP WorkManager JVM backend has all of that, so #4013 makes it
the execution substrate behind the existing `BackgroundWorkScheduler` port. The port,
the catalogue, the jobs and the sync entry point stay exactly where they are: the
library owns the execution, Sing owns the policy.

The first version of this decision was written against **v4.1.0**, the in-memory JVM
backend. The requirements have since moved on, and this ADR now names the release the
desktop integrates against:

| What | Value |
|---|---|
| Release | `gazon1/kmpworkmanager` **v4.2.1** |
| Coordinate | `com.github.gazon1.kmpworkmanager:kmpworkmanager-jvm-durable:v4.2.1` |
| Declared in | `shared`'s `jvmMain` source set only |
| Storage | the application's own Room database; seven scheduler tables the backend creates itself |

The audit that had to precede the cutover (#4028) is a separate decision, and it is
recorded in
[`2026-12-27-the-desktop-scheduler-state-is-disposable.md`](2026-12-27-the-desktop-scheduler-state-is-disposable.md):
the legacy scheduler's state was never persisted, so there is nothing to migrate
(Strategy A).

Three properties of the published artifact are not visible from its API and decide the
shape of the adapter. All three were read out of the shipped bytecode, not out of the
documentation:

1. **`ExistingPolicy.QUEUE_ONE_FOLLOW_UP` drops the delay.** The engine rewrites the
   follow-up plan to a one-shot with delay `0` (`JvmTaskEngine.asFollowUpPlan`). A
   successor asked for "tomorrow at 04:20" therefore runs *immediately* after the
   current run ends, and a worker that re-arms itself produces a chain of immediate
   executions. The policy means "run once more as soon as the current run is over"; it
   is not a wall-clock schedule.
2. **The core is compiled against `kotlinx-datetime` 0.6.1 and still calls
   `kotlinx.datetime.Instant`**, the class 0.8.0 removed. On a plain 0.8.0 classpath the
   time arithmetic dies with a `NoClassDefFoundError` the moment it computes its first
   boundary, and the daily and weekly schedules never fire - silently.
3. **The backend declares no `NETWORK_CONSTRAINTS` capability** and refuses a request
   that asks for one with `BackendResult.Unsupported(NETWORK_CONSTRAINTS)`. There is no
   way to express `BackgroundJob.requiresNetwork` on the JVM backend, and no connectivity
   monitoring behind it (kmpworkmanager #61 is still open).

The durable backend of v4.2.1 adds a fourth property, and it is the one that shapes the
whole adapter: **it has no recurrence API**. A repeating schedule cannot be one row
that the engine re-arms, because the engine deletes the row of a work item that failed
for good - and a schedule that lives in that one row dies with the first terminal
failure. A schedule therefore has to be a *chain of one-shot registrations*, each of
which arms its successor before it does the work.

The third one is the blocking one: Sing has no network-eligibility gate of its own on
the Desktop path (`SyncPushJob` enters `SyncRepository.syncOnce`, and the only
connectivity probe in the tree is a UI probe), so `requiresNetwork` would become a
promise nobody keeps.

## Idea

1. **Express the wall-clock schedules with `QUEUE_ONE_FOLLOW_UP`**, as the first version
   of the adapter did. It is the policy the library documents for "one more run" - and it
   cannot express "tomorrow at 04:20" at all.
2. **Let the backend's own calendar recurrence own the wall-clock schedules**, and use
   the policy only where it means what it says. The engine derives the next boundary
   from the clock after every run, which is the arithmetic Sing's own
   `JobScheduleMath` performs.
3. **Align `kotlinx-datetime` to the `0.8.0-0.6.x-compat` build**, the artifact JetBrains
   publishes for consumers compiled against 0.6.x: the 0.8.0 code with the 0.6.x API
   restored. The alignment belongs to the JVM variant only, because the library that
   needs it is a JVM-only dependency.
4. **Delete `JvmBackgroundWorkScheduler` now that the graph binds the new backend.** The
   two implementations are not equivalent: the old one had no network gate either, but
   it also had no promise it could not keep.

## Decision

**The published durable backend is the JVM execution substrate; a schedule is a chain of
one-shot registrations that the worker re-arms before it does the work; the JVM variant
of the shared module aligns `kotlinx-datetime`; and the previous implementation stays
until the network invariant has an answer.**

- `KmpWorkManagerBackgroundWorkScheduler` implements the port and owns nothing but the
  backend commands. Every schedule - `Daily`, `Weekly`, `Periodic` and `OnDemand` - is a
  one-shot registration (`TaskTrigger.Exact`) that carries the schedule and its boundary
  in its payload.
- The successor of a generation is armed **by the worker, before the work runs**. The
  registration of a generation names the generation that armed it
  (`bg-<jobId>@<tag>@<parentDue>`), so a retry of the same generation arms the same
  successor under the same id and the *keep* policy leaves the armed timer alone instead
  of adding a second one.
- `OnDemand` is a registration of its own under the *one follow-up* policy, so a manual
  run never takes the periodic chain of the same job away, and two manual requests
  collapse into one.
- A replacement - a different schedule for the same job - cancels the chain it replaces,
  and a cancelled job arms nothing: the running generation is disarmed, so the successor
  it is about to arm does not come back.
- `kotlinx-datetime` resolves to `0.8.0-0.6.x-compat` on the JVM variant only. The
  Android artifact keeps plain `0.8.0`.
- `JvmBackgroundWorkScheduler` stays in the tree, unwired, and says why in its KDoc: the
  network contract is the one invariant the new backend cannot honour yet, and deleting
  the old implementation would trade a documented gap for an undocumented one. Its
  removal is the separate cleanup gate (#4029).

## Rationale

The port is the contract, and the library is the substrate. Everything Sing owns - the
catalogue, the schedule shape, the job body, the retry policy, the sync entry point -
stays in Sing; the library only decides *when* a run happens and *how long* it waits
before the next one.

Idea 1 is the only one of the four that the published engine contradicts: the follow-up
plan loses its delay, so a daily job armed that way runs again immediately and forever.
The failure is silent - the task stays `Enqueued` and fires in a tight loop - which is the
kind of defect that survives a green build. Idea 2 is the shape the v4.1.0 engine
implemented. With v4.2.1 the question is gone: the durable backend has no recurrence at
all, so the chain of one-shot registrations is the only shape available - and it is the
shape that survives a terminal failure, because the successor is a registration of its
own.

Idea 3 is not a preference: the 0.6.x API the library calls is gone from 0.8.0, and the
compat build is the artifact that carries both. Scoping it to the JVM variant keeps the
Android dependency graph untouched.

Idea 4 is the one the pull request cannot decide alone. `requiresNetwork` is honoured on
Android and cannot be honoured on the JVM backend, and Sing has no gate of its own to
fall back on. Deleting the old implementation would make the gap invisible; keeping it,
with the reason written down, keeps the gap reviewable.

## Consequences

- The Desktop background work has a single-flight slot, a retry back-off, a queryable
  task state, and **durability it never had**: a schedule survives the exit of the
  application, and the next start finds the chain armed.
- The scheduler state lives in the application's own database, in tables the backend
  creates itself. The application owns that database and its lifecycle: closing the
  scheduler releases the backend's ownership lease and never closes the database.
- The JVM variant of the shared module resolves `kotlinx-datetime` to
  `0.8.0-0.6.x-compat`. The Android variant is unchanged.
- `BackgroundJob.requiresNetwork` is **not** honoured on the JVM. A network-dependent job
  runs whether the host has a connection or not; the job itself has to cope with a failed
  cycle, and the failure is a retry, never a false success. This is a known, documented
  gap against the Android contract (`NetworkType.CONNECTED`), not a solved problem.
- `JvmBackgroundWorkScheduler` is unwired until that gap is closed. It is recorded in
  `scripts/find-unwired-surfaces-baseline.txt` with this ADR as its reference.
- The adapter depends on four properties of the published engine that are not part of
  its API: the follow-up plan drops its delay, the durable backend has no recurrence,
  the time arithmetic needs the 0.6.x datetime API, and the engine refuses network
  constraints. A future version of the library has to be checked against all four.

## Links

- `shared/src/jvmMain/kotlin/com/singularity/todo/core/work/KmpWorkManagerBackgroundWorkScheduler.kt`
  - the adapter and the four properties it is written against.
- `shared/src/jvmMain/kotlin/com/singularity/todo/core/work/SchedulerPlan.kt` - the
  arithmetic of the boundaries and the naming of the generations.
- `shared/src/jvmMain/kotlin/com/singularity/todo/core/work/JvmBackgroundWorkScheduler.kt`
  - the implementation that stays until the network invariant has an answer.
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/work/KmpWorkManagerBackgroundWorkSchedulerTest.kt`
  - the behaviour of the adapter over the published durable backend.
- `docs/decisions/2026-12-27-the-desktop-scheduler-state-is-disposable.md` - the storage
  audit (#4028) the cutover rests on.
- `gradle/libs.versions.toml` - the `kotlinx-datetime` versions and why they differ per
  variant.
- Issue gazon1/sing#3930, gazon1/sing#4010 - the background work on the JVM.
- Issue gazon1/kmpworkmanager#61 - the open network-constraint question in the library.
