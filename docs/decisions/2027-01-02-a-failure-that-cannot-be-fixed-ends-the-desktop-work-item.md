---
title: "A failure that cannot be fixed ends the desktop work item"
date: 2027-01-02
status: accepted
tags: [work, desktop, sync]
---

## Context

`JobOutcome` splits a failure into two kinds, and the split is the application's:
`Failed` is a failure a retry may fix, `FailedPermanently` is a failure no retry can
fix, and the second one is **terminal** — "the work item ends here", says the port.
`docs/architecture/background-sync-scheduling.md` says the same of the desktop in a
table: `FailedPermanently` becomes a `WorkerResult.Failure`, and that is *terminal*.
Android agrees: the worker answers `Result.failure()`, and WorkManager ends the work
item.

The published backend of v4.2.1
(`com.github.gazon1.kmpworkmanager:kmpworkmanager-jvm-durable:v4.2.1`, commit
`f39076a8365212e6f0b8c790d7eb9efdbad73e5f`) did not keep that promise. In
`RoomDurableBackend.applyFailure` the retry decision of a **single-worker**
registration is

```kotlin
val retryResult = outcome.result as? WorkerResult.Retry
val canRetry = executor?.canRetry(constraints, attempt, retryResult?.attemptCap) ?: false
```

and `canRetry` is

```kotlin
val maxAttempts = attemptCap ?: if (constraints.maxRetries >= 0) {
    constraints.maxRetries + 1
} else {
    defaultMaxRetries + 1
}
return attempt + 1 < maxAttempts
```

A `WorkerResult.Failure` carries no attempt cap, so the decision falls back to the
**budget of the registration** — and the adapter handed the backend a budget of three
retries (`Constraints(maxRetries = MAX_ATTEMPTS - 1)`). A failure that no retry can
fix was therefore run four times on the desktop, against one time on Android. The
`shouldRetry` flag of `WorkerResult.Failure` is read only by the executor of a
*chain*; for a single-worker registration it is not read at all.

Two things followed from it, and the second was the one that hurt.

1. The work of a job that failed for good was done again and again, which the
   application never asked for and the user pays for.
2. The registration of such a failure was **not** over: the backend armed the next
   attempt and the registration stayed alive between the attempts. The immediate run
   of a job always carries the same id (`bg-<jobId>@ondemand@0@first`) and is armed
   with the *keep* policy, so every `runNow` that arrived in that window was
   coalesced into the registration of the failure — the request was swallowed, and
   the job stayed silent until the budget of the failure was spent.

The reference implementation of the library agrees with the port and not with the
durable backend: `WorkerResult.Failure` is documented as *"work failed permanently.
By default no retry happens"*, `Constraints.maxRetries` is documented as the ceiling
that *"caps both the legacy `WorkerResult.Failure(shouldRetry = true)` path and a
`WorkerResult.Retry` that carries no explicit `attemptCap` (a per-result `attemptCap`
always takes precedence)"*, and the in-process JVM backend has a test named
`a keep after a failed task arms the task again` — a failed task is over, and the next
request for the same id arms it again and runs it.

## Idea

Make the desktop keep the promise the port makes, without a new scheduler and
without a new registration scheme.

The options were:

- **Give the registration no budget of its own.** The budget of the registration is
  the only thing the backend of v4.2.1 has to say *"this failure ends the work
  item"*: a `WorkerResult.Failure` carries no attempt cap, so the fallback is the
  budget. A budget of zero makes the failure terminal with its first attempt, while
  the failures that may pass keep their own cap — the backend prefers a per-result
  cap over the budget, so the four attempts of a retryable failure do not change.
- **Change the policy of the immediate run** to *replace* or to *one follow-up*.
  *Replace* re-arms a pending registration and refuses a running one; *one follow-up*
  queues a second execution. Both contradict the port: the request that arrives while
  the work is running is to be satisfied by that work, with no second execution.
- **Give every request its own registration id.** Then two requests are two
  executions, and the coalescing the port promises is gone.

## Decision

**The registrations of the desktop carry no implicit retry budget.**
`Constraints(maxRetries = 0)` is what the adapter hands the backend, and the
retryable failures carry their own cap (`WorkerResult.Retry(attemptCap =
MAX_ATTEMPTS)`), which the backend prefers over the budget.

A failure that no retry can fix therefore ends its registration with its first
attempt: the backend deletes the registration, the id is free, and the request that
comes after it is a new request that runs the job again — the same thing the
in-process JVM backend does, and the same thing Android does.

The cost is named, because it is a cost: **an execution that was interrupted by the
death of the process is not replayed.** The budget of the registration is what the
backend asks when it recovers an expired claim, so a registration with no budget is
recovered as *interrupted* and dropped. A chain survives it — the successor of a
generation is armed before the work of that generation, so the schedule continues —
and an immediate run does not: the push that was in flight when the process died is
not repeated. The port answers this the way it answers every other work that must
not be missed: the job re-arms itself on start.

## Rationale

The change is a bug fix, not a redesign: the contract it restores is the one the
port, the architecture document and the library itself already state. What made it
necessary is that v4.2.1 has no other way to say *"terminal"* — the answer of the
worker (`WorkerResult.Failure`) is not read by the backend of a single-worker
registration, and the budget of the registration is the only lever that is left.

The alternative — changing the policy of the immediate run — was rejected because it
buys the symptom and not the cause: the work of a job that failed for good would
still be run four times, and the port's promise that a request which arrives while
the work is running is satisfied by that work would have to be given up to get it.

## Consequences

- A job that fails for good is run **once** on the desktop, as on Android. The
  registration of the failure is over, and the id it carried is free.
- A `runNow` that arrives after such a failure is a new request and runs the job
  again. It is not swallowed by the registration of the failure.
- The four attempts of a *retryable* failure are unchanged: they are the cap the
  worker result carries, and the backend prefers that cap over the budget of the
  registration.
- An execution interrupted by the death of the process is not replayed. The chain
  continues through its successor; an immediate run is not repeated.
- The budget of the registration is now a statement about the *failure*, not about
  the schedule: the schedule of a chain lives in the chain itself, one registration
  per generation, and the attempt cap of a failure lives in the answer of the
  worker.

## Links

- `docs/architecture/background-sync-scheduling.md` — the outcome mapping, which
  says that a `FailedPermanently` is terminal on the desktop
- `shared/src/commonMain/kotlin/com/singularity/todo/core/work/BackgroundWorkScheduler.kt`
  — the port, and the two kinds of failure
- `shared/src/jvmMain/kotlin/com/singularity/todo/core/work/KmpWorkManagerBackgroundWorkScheduler.kt`
  — the budget of the registration
- `docs/decisions/2026-12-27-the-desktop-scheduler-state-is-disposable.md` — the
  cutover of the desktop scheduler
- gazon1/kmpworkmanager **v4.2.1** (`f39076a`) — `RoomDurableBackend.applyFailure`
  and `DurableWorkExecutor.canRetry`
