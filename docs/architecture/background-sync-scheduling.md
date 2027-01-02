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
- `SyncCycleJob` — the sync cycle itself, in common code: it runs the cycle and reports
  the outcome; it does not decide what a failure means.
- `SyncPushJob` (`sync-push`) and `SyncPeriodicJob` (`sync-periodic`) — the two names the
  cycle is scheduled under. Same cycle, two schedules, two independent resources.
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

The registration the desktop arms carries **no retry budget of its own**: the backend
of v4.2.1 reads the budget of the registration when the answer of the worker names no
attempt cap, and that budget is the only way that backend has to say *terminal*. A
failure that may pass names its own cap (four attempts), and the backend prefers that
cap over the budget — so a failure that cannot be fixed ends its registration with its
first attempt, as it does on Android. The decision and its evidence are in the ADR
`docs/decisions/2027-01-02-a-failure-that-cannot-be-fixed-ends-the-desktop-work-item.md`.

Cancellation is not a failure. A cancelled cycle is a cancelled cycle, and the
scheduler is told so by the cancellation itself rather than by an outcome — a
cancellation is propagated, never converted into an ordinary retry.

## Duplicate triggers

The scheduler guarantees one *armed schedule* per job identity: a second `schedule` of the
same schedule keeps the armed timer rather than adding a second one. That is a
scheduler-level guarantee about *the schedule*, not about the *work*: two immediate runs
may still be requested, and the engine's own claim is what keeps one scope from being
synced twice at once.

The desktop's immediate run is a registration of its own under the *keep* policy, and
the port's promise is what decides: a request that arrives while the immediate run is
still pending is coalesced into it, and a request that arrives while the work is
running is satisfied by that work — it does not become a second execution. The adapter
passes `ExistingPolicy.KEEP` and **not** the library's *one follow-up* policy: that one
keeps a second execution for the request that came while the first one was running, and
that is a run the caller did not ask for and the port does not promise. Android and the
desktop coalesce the same way, and the port's promise is the source of truth for both.

## What the desktop adapter decides, and what it refuses to decide

The desktop adapter (`KmpWorkManagerBackgroundWorkScheduler`) is the only place that
knows how a schedule becomes registrations, so it is also the only place where a wrong
decision can leave two chains running the same job. Four decisions are worth writing
down, because each of them has a failure mode that is invisible from the outside.

**An unknown state is not an empty state.** Before the adapter changes anything it asks
the backend what is armed. A query that *fails* is not the answer "nothing is armed" —
it is the answer "unknown", and a decision made on an unknown answer is how two chains end
up running the same job. So a failed query arms nothing, cancels nothing and reports
`background_job.query_failed`; the schedule is left exactly as it was. The same holds
for the arming itself: a registration that was refused is reported
(`background_job.arm_failed`) and the chain it was to replace stays armed — a failed
replacement is not a replacement. The same answer governs the *work*: a registration whose
current chain the backend cannot name does not do the work either, and is retried so that
the question is asked again with a backend that answers. A registration that may be stale
is not run on the chance that it is not.

**One chain at a time, even under a race.** Every path that changes the armed chain —
the `schedule` command, the `cancel` command, the immediate run, and the successor the
worker arms before it does the work — runs under one lock. The worker runs on the
backend's own coroutine, not on the command processor's, so a sequential processor alone
would not be enough: the old worker could check the current tag and the replacement could
arrive in between the check and the arming. The lock covers the check *and* the
arming — and the check that decides whether the *work* may run, and the registration of
the running worker, so that a cancellation cannot slip between the check and the work:
it either finds the worker registered and cancels it, or it disarms the job and the
worker never starts.

**A replaced chain cannot come back.** The tag a job is armed with is remembered per
process, and the successor of a generation is armed only under the tag that is still
current. A generation whose schedule was replaced while the job ran arms nothing.

**A replaced chain does not do the work either.** The successor was not the only thing a
stale generation could do: the *work* is the side effect of a schedule the user has
already changed, and that is what a replacement exists to prevent. So the worker asks the
adapter before it does anything, and the answer is the same check that decides whether the
chain may arm its successor — the registration is the current chain of its job, or it is
not. A registration that was replaced, or whose chain the backend cannot name, ends
without doing the work: a replaced one as a success, an unknown one as a retry.

**A work runs only behind an armed successor.** Each generation of a chain arms its
successor *before* it does the work, and the answer of that arming decides whether the
work runs at all. A refusal that may pass — a backend that is busy, a storage that is
momentally unavailable — is retried, and the attempt arms the *same* successor under the
same id, so the retry does not add a second one. A refusal that will not pass ends the
registration. Either way the work does not run, and either way the refusal is reported
(`background_job.arm_failed`): a work that runs without a successor ends the schedule
silently, and a schedule that cannot be armed has to be heard about.

**A registration nobody can read does not run.** The payload of a registration is
persisted state — it was written days ago, by a build that may have been a different
one — so it may be damaged. Damage is not a schedule: an unreadable payload does not
become an on-demand run, it does not do the work, it arms no successor, and it is
reported (`background_job.payload_invalid`). Reading it as an on-demand run would run
the job outside the schedule it was armed for, and would lose the chain that was to
replace it.

An immediate run is not a chain and is not fenced by the generation: it runs once, arms
nothing, and is governed by the cancellation alone. What says that an immediate run is
stale is the *count* of the cancellations of the job it was armed at — a count that is
larger than the one it carries means the user cancelled in between, and the run is work
the user cancelled.

**A replacement survives a crash.** Replacing a schedule is two operations — arming the
new chain and cancelling the old one — and the backend has no transaction that spans
them. A process that dies in between leaves *both* chains armed, and the process that
comes back remembers neither: the tag above is process memory, and it is gone. The
adapter therefore tells the chains apart by a **generation**, which is part of the
registration's own id (`bg-<job>@<tag>@<generation>@<parentDue>`) and therefore in the
backend's own tables. The current chain of a job is the one with the highest generation
among its registrations, and a chain that is not the current one may not arm a
successor — whatever any process remembers about the schedule.

The order is the other half of it: the new chain is armed **first** and the old one is
cancelled **afterwards**. A crash in between leaves a stale chain behind, which the next
start cancels; the opposite order would leave the job with no schedule at all. A
registration that carries no generation — an immediate run, or a registration of a build
that predates the generation — is never a chain and arms nothing.

**The history of the generations is the backend's contract.** "The highest generation
among its registrations" is only the newest generation the job *ever* had if the
backend keeps a registration after it ran and after it was cancelled: the generations of
the chains that are already over are what tells the adapter that a chain it finds armed
is a stale one. That is a property of the published
`kmpworkmanager-jvm-durable` backend and not of the adapter, and it is locked by a
contract test against the real backend over a file-backed database
(`KmpWorkManagerGenerationHistoryContractTest`): a backend that dropped the finished
registrations would make the adapter arm a generation that is already in use, and the
test fails before that can reach a user's database.

**A cancelled job arms nothing either.** A cancellation *disarms* the job: the successor
of the generation that is running finds the job armed with nothing and arms nothing. A
cancelled chain does not come back, and it does not come back because of a check that
could race, but because the check and the arming are one indivisible step.

**A cancelled job stops the work that is running.** The backend does not stop a running
work item — it answers `WORK_ITEM_CURRENTLY_EXECUTING` — so the adapter does not leave
the running work to that answer: the worker registers the coroutine it runs in, and a
cancellation of the job cancels the coroutines registered for it. The cancellation reaches
the work itself, so a job that was cancelled does not go on doing network calls and
writes. What the work item ends as is the adapter's own doing too: a cancelled work item
is a success and not a failure, so it is neither retried nor replayed, and the
cancellation is not reported as a crash. A replacement stops the generation it replaces
the same way: the work of a schedule the user has already changed does not go on.

What the adapter deliberately does **not** do: it does not treat a refused cancellation
of a *running* registration as a failed cancellation. The backend says so explicitly
(`WORK_ITEM_CURRENTLY_EXECUTING`), and the adapter has stopped that work itself; the job
is disarmed anyway, so the running generation cannot restore the chain. Every other
refusal or failure *is* reported (`background_job.cancel_failed`).

## The push and the periodic schedule are two jobs

The immediate push and the periodic schedule answer two different questions — *something
changed locally, deliver it now* and *nothing changed, ask the server anyway* — and they
are two pieces of background work with two names:

| Application-level identity | What it is | Android registration | Desktop registration |
|---|---|---|---|
| `sync-push` | the immediate push | `SyncOutboxWorker.WORK_NAME` (one-shot) | an immediate run under `sync-push` |
| `sync-periodic` | the polling | `SyncOutboxWorker.PERIODIC_WORK_NAME` (periodic) | a chain of one-shot registrations under `sync-periodic` |

The names are the same on both platforms; the mechanisms are not. What a caller observes
is the same on both: the two are independent resources, and each cancellation reaches
exactly one of them.

- `enqueuePush` is an immediate run under a registration of its own, so it does not take
  the periodic chain away — a sign-in does not cancel the polling.
- `cancelPush` cancels the push and nothing else.
- `cancelPeriodic` cancels the polling and leaves a pending push alone.

Both directions are read off the published backend over a file-backed database, and not
off the calls a fake scheduler received (`SyncLifecycleAgainstTheDurableBackendTest`):
cancelling the polling leaves the push running to the end, and cancelling the push stops
the work it carries and leaves the polling armed under the very same registration.

That last one is what the two identities bought. While the desktop addressed one job id
for all four verbs, the runner's cancellation of the polling — the scope went away, or the
user turned auto-sync off — also removed the pending sign-in push, and the sync cycle the
sign-in asked for never ran. It was measured against the real backend, over a file-backed
database (`SyncLifecycleAgainstTheDurableBackendTest`), and Android never had it: its
push and its polling are two different unique work names, so the sign-in with auto-sync
off synced on Android and did not on the desktop. The two identities make the desktop
match the contract the port always promised.

The cycle itself did not change: both jobs run the same cycle, through the same
coordinator, with the same outbox, cursor and idempotency rules. `SyncCycleJob` holds
that shared logic, and the two jobs differ only in the name they are registered under.

## The scheduler is closed when the application is

The scheduler holds the backend's single-owner lease on the application's database, and
the lease is released when the scheduler is closed. The close is therefore part of the
production shutdown, not only of the tests: the desktop entry point installs a shutdown
hook that closes the scheduler on the way out of the process, whatever ended it. A
process that is killed outright leaves the lease to expire (eight seconds) — the next
start waits for it, and the desktop schedules nothing in that window.

The close does not close the database: the database belongs to the application, and the
scheduler's own close needs it — the lease is released *in* it.

## Platform differences that are deliberate

- **Android** uses WorkManager. Periodic work is a periodic request; a wall-clock
  schedule (`Daily`, `Weekly`) is a one-shot that re-enqueues its own successor,
  because a 24-hour period means "every 24 hours from enqueue" and drifts with Doze.
- **Desktop** uses the published Room-backed KMP WorkManager backend
  (`kmpworkmanager-jvm-durable`). Every schedule is a chain of one-shot registrations:
  each generation arms its successor *before* it does the work, so a crash, a terminal
  failure or a restart of the application leaves the schedule armed. The schedule lives
  in the application's own Room database, so it survives a restart of the application —
  which the delay loop that used to drive the desktop's periodic sync never did. A
  generation that is not the current one does not do the work either: the fence is taken
  before the work, and not only before the next generation.
- **Network eligibility** is a platform concern, and the desktop does not have one yet.
  Android asks WorkManager for a connected network. The desktop backend has no
  operating system behind it and refuses a network constraint outright —
  `NETWORK_CONSTRAINTS` is not among the capabilities of
  `kmpworkmanager-jvm-durable:v4.2.1` — and the application has no JVM port that says
  whether the machine is online: the only probe it has is an HTTP call to the sync
  endpoint, and a request that fails is not a statement about the network. So the
  desktop adapter does **not** gate a network job on connectivity. A job that needs the
  network and cannot reach it fails with that error, and the failure is retried —
  failing after the attempt is not the same as refusing to start, and the difference is
  an open gap that [#4074](https://github.com/gazon1/sing/issues/4074) carries: it owns
  the decision about the port that would close it. The cutover to the durable backend
  does not wait for that decision — the storage, the schedule and the ownership of the
  scheduler are settled — but the network contract of `BackgroundJob.requiresNetwork`
  is **not** met on the desktop, and nothing here claims that it is.
- **Durability** differs in the other direction too: the desktop's guarantee is that
  the *schedule* survives a restart; the work itself still runs in the application
  process, so a cycle missed because the application was closed is caught up by
  **one** late run when it comes back — not at the moment it was missed, and not
  once per missed boundary: the successor of the cycle that ran is the next boundary
  after that moment.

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
  nothing, rather than claiming work it does not own. The lease is released when the
  owner closes its scheduler, so a restart of the application does not have to wait for
  it to expire.
- **A downgrade leaves rows behind.** The old build ignores them; the pending work
  does not run on it, and a later roll-forward finds it again.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/core/work/BackgroundWorkScheduler.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/work/SyncCycleJob.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/work/SyncPushJob.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/work/SyncPeriodicJob.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/work/SyncJobOutcome.kt`
- `shared/src/jvmMain/kotlin/com/singularity/todo/core/work/KmpWorkManagerBackgroundWorkScheduler.kt`
- `shared/src/androidMain/kotlin/com/singularity/todo/core/work/AndroidBackgroundWorkScheduler.kt`
- `docs/decisions/2026-12-27-the-desktop-scheduler-state-is-disposable.md`
