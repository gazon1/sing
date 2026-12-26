# Background sync scheduling

> **Reference, not a procedure.** This describes the current state of the application's
> background sync scheduling. It goes stale whenever the code changes, so a change to it
> updates this file in the same commit.

## Who owns what

The application owns the *scheduling policy* of background sync. The sync engine owns
the *execution semantics*. Neither owns the other's half.

| Concern | Owner |
|---|---|
| When a sync runs (interval, wall-clock, on demand) | the application — `BackgroundWorkScheduler` |
| Which jobs exist and what they are called | the application — `BackgroundJobCatalog` |
| Which profile/scope a cycle runs under | the sync engine — `SyncCoordinator` |
| Whether two cycles for one scope may overlap | the sync engine — the coordinator's claim |
| Cursors, outbox, retry budget, profile liveness | the sync engine |
| How a failure is retried by the platform | the platform — WorkManager, the durable backend |
| Whether a failure is permanent at all | the application — `JobOutcome` |

The scheduler never calls `SyncEngine` directly. The sync job goes through
`SyncRepository.syncOnce()`, which asks the `SyncCoordinator` for a cycle and waits for
it. That is what keeps a scheduled sync from being a second, unguarded path to the
engine: the job cannot start a cycle of its own, and two scheduled syncs for one scope
collapse into one cycle inside the coordinator rather than two cycles side by side.

## The pieces

- `BackgroundWorkScheduler` — the port. `schedule(jobId, schedule)`,
  `scheduleNext(jobId, schedule)`, `cancel(jobId)`, `runNow(jobId)`. The methods take a
  job id, never a lambda: an id is a name the catalogue can resolve, and a name that
  resolves to nothing is a programming error that is reported at the call site.
- `BackgroundJobCatalog` — the registry of job ids. An unknown id is reported, on both
  platforms.
- `SyncPushJob` — the sync job itself (`sync-push`). It runs the cycle and reports the
  outcome; it does not decide what a failure means.
- `JobOutcome` — the result contract every platform translates into its own retry
  mechanism.

## The outcome mapping

The classification of failures lives in the application, once
(`SyncJobOutcome.kt`), because *which* failures are permanent is a property of the
failure, not of the platform. What each platform does with the two kinds is the
platform's own business.

| `JobOutcome` | Meaning | Android (WorkManager) | Desktop (durable backend) |
|---|---|---|---|
| `Success` | the cycle completed | `Result.success()` | `WorkerResult.Success` |
| `Skipped(reason)` | nothing to do — signed out, no active scope | `Result.success()` | `WorkerResult.Success` |
| `Failed(error)` | retryable: network down, database busy, session not there yet | retry with a capped back-off | `WorkerResult.Retry` (30 s, 4 attempts) |
| `FailedPermanently(error)` | the server refused the work, or the request was malformed | `Result.failure()` — terminal | `WorkerResult.Failure` — terminal |

A *partial* failure is a failure: one half of the cycle (push or pull) did not land,
so reporting success would let the caller stand down.

Cancellation is not a failure. A cancelled cycle is a cancelled cycle, and the
scheduler is told so by the cancellation itself rather than by an outcome — a
cancellation is propagated, never converted into an ordinary retry.

## Duplicate triggers

The scheduler guarantees one *armed schedule* per job: the sync job has one id, and a
second `schedule` of the same schedule keeps the armed timer rather than adding a
second one. That is a scheduler-level guarantee about *the schedule*, not about the
*work*: two immediate runs may still be requested, and the engine's own claim is what
keeps one scope from being synced twice at once.

The desktop's immediate run is a registration of its own under the *one follow-up*
policy, so a second immediate request while one is pending is coalesced into it, and
one that arrives while the work runs is kept as the single follow-up.

## Platform differences that are deliberate

- **Android** uses WorkManager. Periodic work is a periodic request; a wall-clock
  schedule (`Daily`, `Weekly`) is a one-shot that re-enqueues its own successor,
  because a 24-hour period means "every 24 hours from enqueue" and drifts with Doze.
- **Desktop** uses the published Room-backed KMP WorkManager backend
  (`kmpworkmanager-jvm-durable`). Every schedule is a chain of one-shot registrations:
  each generation arms its successor *before* it does the work, so a crash, a terminal
  failure or a restart of the application leaves the schedule armed. The schedule lives
  in the application's own Room database, so it survives a restart of the application —
  which the delay loop that used to drive the desktop's periodic sync never did.
- **Network eligibility** is a platform concern. Android asks WorkManager for a
  connected network. The desktop backend has no operating system behind it and refuses
  a network constraint outright, so the desktop does not claim the network is up: a job
  that needs the network and cannot reach it fails with that error, and the failure is
  retried.
- **Durability** differs in the other direction too: the desktop's guarantee is that
  the *schedule* survives a restart; the work itself still runs in the application
  process, so a cycle missed because the application was closed runs when it comes
  back, not at the moment it was missed.

## What is not claimed

- **Not exactly-once.** Execution is at-least-once. A crash between "the side effect
  happened" and "the result was recorded" repeats the side effect; the sync engine's
  idempotency rules are what make that safe, not the scheduler.
- **Not a scheduler-owned retry budget.** The platform's attempt cap is a platform
  detail. The engine's own retry budget for the *content* of a cycle is separate and
  lives in the engine.
- **Not a scheduler-owned profile liveness check.** The coordinator decides whether a
  scope may be synced at all.
- **Not a second sync path.** Everything the scheduler runs for sync goes through the
  coordinator; nothing calls `SyncEngine` from scheduler infrastructure.

## Where the storage lives

The desktop backend keeps its scheduler tables inside the application's own Room
database. Those tables are created by the backend, are not Room entities, and are not
part of the application's schema — so the application's migrations stay additive and an
older build opens the same database and ignores them. The transition decision and its
evidence are in the ADR
`docs/decisions/2026-12-27-the-desktop-scheduler-state-is-disposable.md`.

The backend is the published release `gazon1/kmpworkmanager` **v4.2.1** (commit
`f39076a`), consumed as
`com.github.gazon1.kmpworkmanager:kmpworkmanager-jvm-durable:v4.2.1` from `jvmMain`
only. Its scheduler schema is version 4, and the tables it owns are
`kmp_scheduler_task`, `kmp_work_meta`, `kmp_work_tag`, `kmp_work_execution`,
`kmp_work_quarantine`, `kmp_work_schema` and `kmp_scheduler_owner`.

Two consequences of that storage belong to the reader of this document:

- **One owner per database.** The backend takes a single-owner lease on the file it
  is given. The desktop runs a second process over the same file (the tool server),
  and that process is refused the ownership: it reports the refusal and schedules
  nothing, rather than claiming work it does not own.
- **A downgrade leaves rows behind.** The old build ignores them; the pending work
  does not run on it, and a later roll-forward finds it again.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/core/work/BackgroundWorkScheduler.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/work/SyncPushJob.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/work/SyncJobOutcome.kt`
- `shared/src/jvmMain/kotlin/com/singularity/todo/core/work/KmpWorkManagerBackgroundWorkScheduler.kt`
- `shared/src/androidMain/kotlin/com/singularity/todo/core/work/AndroidBackgroundWorkScheduler.kt`
- `docs/decisions/2026-12-27-the-desktop-scheduler-state-is-disposable.md`
