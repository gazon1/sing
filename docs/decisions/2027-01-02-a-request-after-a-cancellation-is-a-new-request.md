---
title: "A request after a cancellation is a new request"
date: 2027-01-02
status: accepted
tags: [work, desktop, sync]
---

## Context

The immediate run of a job always carries the same registration id
(`bg-<jobId>@ondemand@0@first`) and is armed with the *keep* policy. That is what
promises the port's contract: a request that arrives while the work is pending or
running is satisfied by that work, and no second execution is created.

The cancellation of a job is not the same thing, and the backend treats the two
differently. A registration that is *pending* is cancelled by the backend: the row is
deleted, and the id it held is free. A registration that is *running* is not: the
backend answers `WORK_ITEM_CURRENTLY_EXECUTING`, and the adapter stops the work itself
— the worker runs the job in a coroutine of its own, and cancelling that coroutine is
what reaches the work.

The running registration is deleted by the backend when the worker answers, and the
worker answers *after* the cancellation has been carried out. So there is a window —
short, but a window — in which the registration of the cancelled run still holds the id
of the immediate run. A request that arrived in that window was coalesced into a
registration that was dying: the *keep* policy kept the registration that was there,
and the request was lost. The job stayed silent until the next request came.

The window is the whole of the difference between the two cancellations, and it is
where the promise of the port broke: a request that comes *after* a cancellation is a
new request, and the adapter says so in the payload it writes — the immediate run
carries the count of the cancellations of its job, and a run that was armed before a
cancellation is work the user cancelled. The id, however, was the same, so the request
that came after the cancellation was swallowed by the registration of the request that
came before it.

## Idea

The options were:

- **The cancellation waits for the registration it cancelled to be over.** The
  commands of the port are processed one after another, so the request that comes after
  the cancellation is armed after the wait — and the id is free by then.
- **Give the immediate run an id of its own after every cancellation.** The count of
  the cancellations is already in the payload, so the id could carry it too. It was
  rejected: the generation in the id is the generation of the *chain*, and the immediate
  row would then count towards the generation of the chain — the id of the next chain
  would depend on whether the job had ever been cancelled.
- **Let the caller ask again.** The port's contract is not "the caller retries", and a
  request that was lost is a request that never ran.

## Decision

**A cancellation is not over before the registration it cancelled is over.** The cancel
command waits — bounded — until the registration of the immediate run of the job is not
armed any more: the backend has deleted its row, and the id it held is free.

The wait is bounded, because a work that does not stop must not hold the scheduler: when
the wait is over, the request that follows the cancellation is coalesced into the
registration that is still there, which is the lesser evil. The wait is also *only* a
wait: it changes no id, no policy and no contract, and the commands of the port are
serialized among themselves anyway.

## Rationale

The defect was not in the contract but in the moment the contract was kept: the request
that came after the cancellation was coalesced into a registration that was already
dead. The cancellation is the only place where the adapter knows that the registration
it is about is dying, so the cancellation is the place where the wait belongs.

The alternative — a new id for the immediate run after every cancellation — was
rejected because the generation in the id means one thing only: the generation of the
chain. The immediate run is not a chain, and its row must not take part in the
generation of the chain of the same job.

## Consequences

- A request that comes after a cancellation is a new request, and it runs: the
  cancellation waited for the registration it cancelled to be over, so the id was free.
- A cancellation takes as long as the answer of the worker — milliseconds — and at most
  the bound of the wait.
- A work that ignores the cancellation leaves the request that follows it coalesced
  into the registration that is still there. That is the lesser evil, and it is named
  rather than hidden.
- The commands of the port are processed one after another, so the ordering of a
  cancellation and the request that follows it is the ordering of the caller.

## Links

- `shared/src/jvmMain/kotlin/com/singularity/todo/core/work/KmpWorkManagerBackgroundWorkScheduler.kt`
  — the cancellation and the wait
- `shared/src/jvmMain/kotlin/com/singularity/todo/core/work/KmpWorkManagerJobWorker.kt`
  — the worker that answers a cancellation with a success
- `shared/src/commonMain/kotlin/com/singularity/todo/core/work/BackgroundWorkScheduler.kt`
  — the port and the promise of the immediate run
- `docs/architecture/background-sync-scheduling.md` — the schedule of the desktop
