---
title: "The immediate push and the periodic sync are two jobs"
date: 2026-12-28
status: accepted
tags: [work, sync, desktop, scheduling]
epic: "#4034"
issue: "#4113"
---

# The immediate push and the periodic sync are two jobs

## Context

The application schedules background sync work through one port,
`SyncWorkScheduler`, with four verbs: `enqueuePush`, `cancelPush`, `enqueuePeriodic`,
`cancelPeriodic`. The first pair answers *"something changed locally, deliver it now"*;
the second pair answers *"nothing changed, ask the server anyway"*.

On Android the two were already independent: `AndroidSyncWorkScheduler` registers the
one-shot under `SyncOutboxWorker.WORK_NAME` and the polling under
`SyncOutboxWorker.PERIODIC_WORK_NAME`, so a cancellation of one leaves the other alone.

On the desktop they were not. `JvmSyncWorkScheduler` addressed one job id —
`SyncPushJob.ID`, `"sync-push"` — for all four verbs, so the push and the polling were one
resource. The consequence was not theoretical. `SyncAuthBridge` enqueues the push on
sign-in, and `SyncRunner` cancels the polling when the scope goes away or when the user
turns auto-sync off; with one identity, that cancellation also removed the pending sign-in
push. A sign-in with automatic sync switched off therefore never ran its sync cycle on
the desktop, while Android ran it. The desktop adapter documented the coupling instead
of hiding it, and `SyncLifecycleAgainstTheDurableBackendTest` measured it against the
real backend: the sign-in push ended in `CANCELLED` and the cycle never ran.

The desktop cutover to the durable backend (#3930, #4028, #4029) surfaced the coupling and
deliberately did not fix it: the worker identity is a decision of the cutover, and the
identity of an existing worker is not something an adapter may change on its own. The
decision was pushed out to its own issue, #4113, which asks for two stable
application-level identities.

## Idea

Give the reactive push and the polling a name each.

The tempting cheap fix is to leave one job and give the port a finer cancellation —
`cancelPush` and `cancelPeriodic` are already separate verbs, so the port could grow a
second parameter instead of the job growing a second id. That is a change to a public
contract that every platform implements, and it asks every caller to name a *kind* of
work rather than a job. The other cheap fix is to rename `SyncPushJob.ID` and call the
day done — that changes the identity of the work without saying what the two identities
*mean*, and it leaves the platform mapping undefined.

## Decision

**The cycle stays one job; the two schedules become two identities.**

1. **Two catalogue entries.** `SyncPushJob` (identity `sync-push`) is the immediate push;
   `SyncPeriodicJob` (identity `sync-periodic`) is the polling. Both are in
   `BackgroundJobCatalog` on both platforms, and both resolve to the same cycle: the
   shared logic lives in `SyncCycleJob`, which runs `SyncRepository.syncOnce()` and maps
   the outcome with `toJobOutcome()`. No sync logic is duplicated, and the cycle still
   goes through `SyncCoordinator`.

2. **Each verb addresses exactly one identity.** `enqueuePush`/`cancelPush` address
   `sync-push`; `enqueuePeriodic`/`cancelPeriodic` address `sync-periodic`. Cancelling the
   polling leaves a pending push alone, and cancelling the push leaves the armed polling
   alone.

   Both directions are measured against the published backend over a file-backed database
   (`SyncLifecycleAgainstTheDurableBackendTest`), and not against the calls a fake
   scheduler received: cancelling the polling leaves the push running to the end, and
   cancelling the push stops the work it carries and leaves the polling armed under the
   very same registration.

3. **The identity is the same on both platforms; the mechanism is not.** Android
   registers the one-shot under `SyncOutboxWorker.WORK_NAME` and the polling under
   `SyncOutboxWorker.PERIODIC_WORK_NAME`; the desktop registers the push under
   `sync-push` and the polling under `sync-periodic`. What a caller observes is the same
   contract on both: two independent resources, each cancellable on its own.

4. **The coalescing of the immediate run does not change.** Repeated requests for the push
   are still satisfied by the run that is in flight (the desktop's *keep* policy, Android's
   `ExistingWorkPolicy.KEEP`): splitting the identities does not add a second execution of
   the cycle for one request.

5. **The periodic cadence does not change.** Re-arming the polling keeps the armed timer
   when the interval is the same and takes effect when it is not — the desktop replaces
   the chain of the identity, Android updates the periodic request.

## Rationale

A name is what a cancellation addresses. The port's four verbs were two questions, and
the application had one name for both, so the two questions shared one lifetime. That is
the whole defect: not a race, not a retry budget, not a policy — one resource used for two
purposes. Two names make the two resources independent, and the difference is visible in
the behaviour a user can see: the sign-in with auto-sync off syncs on the desktop, as it
already did on Android.

The alternative of splitting the *port* was rejected because the port is not what is
wrong. The four verbs were always separate; what was wrong was that the adapter mapped
two of them onto one name. A finer cancellation in the port would push the distinction
into every implementation and every caller for a difference the application already owns.

The alternative of renaming `SyncPushJob.ID` alone was rejected because a rename without a
second identity changes nothing: the two verbs still address the same work. The identity
that matters is the one the *polling* gets, and it is a new name for a thing that did not
have one.

## Consequences

- The desktop and Android now behave the same way at the sign-in with auto-sync off: the
  push runs, and the polling is not armed.
- The catalogue has one more entry, and the catalogue is the only registry of worker
  identities — there is no second list anywhere.
- The immediate push keeps the identity `sync-push`, so a push that was pending in the
  desktop's own database across an upgrade stays pending. The polling's identity is new:
  the desktop's scheduler rows are disposable (the ADR of 2026-12-27), and the durable
  backend has not shipped yet, so no released build ever wrote a polling chain under the
  old shared identity. A build of this branch that ran *before* the split leaves a
  polling chain under `sync-push`; it is disposed of when the session is signed out,
  because `cancelPush` cancels that identity — and it is the only state the split
  touches.
- The `BackgroundJobCatalog` grew, so the desktop's scheduler resolves two jobs where it
  resolved one. The generation bookkeeping is per identity, so the two chains cannot
  fence each other.
- Nothing about the cycle changed: the same coordinator, the same claim, the same outbox,
  the same cursor, the same idempotency rules, the same retry budget.

## Links

- [gazon1/sing#4113](https://github.com/gazon1/sing/issues/4113) — the issue this decision
  answers
- `shared/src/commonMain/kotlin/com/singularity/todo/core/work/SyncCycleJob.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/work/SyncPushJob.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/work/SyncPeriodicJob.kt`
- `shared/src/jvmMain/kotlin/com/singularity/todo/core/sync/work/JvmSyncWorkScheduler.kt`
- `shared/src/androidMain/kotlin/com/singularity/todo/core/sync/work/AndroidSyncWorkScheduler.kt`
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncLifecycleAgainstTheDurableBackendTest.kt`
  — the measurement against the real backend
- `docs/architecture/background-sync-scheduling.md` — the scheduling policy the decision
  belongs to
- `docs/decisions/2026-12-27-the-desktop-scheduler-state-is-disposable.md` — the storage
  decision the desktop scheduler is written against
