---
title: "A link-preview flight fails with its own exception when its owner dies"
date: 2026-12-01
status: accepted
---

# A link-preview flight fails with its own exception when its owner dies

## Context

`LinkPreviewRepositoryImpl` fetches one page per address and shares the answer
between everyone asking for it: the first caller for an address *owns* the
flight, the others wait on its `CompletableDeferred`. The owner is a coroutine
of a ViewModel scope, so it can die while the flight is still on the wire — a
screen closed mid-request, a scope torn down.

Before this change the owner's `finally` block cancelled the flight:

    flight.cancel()

The waiters were woken by that cancellation, `runCatchingCancellable` rethrew
it, and every live waiter inherited a cancellation nobody asked for. The card
never appeared, even though the page was fetched and the answer was there.

## Idea

Two ways out, and the difference is what a waiter can tell apart:

- The flight is cancelled → a waiter cannot tell the owner's death from its
  own cancellation, and the two must not be confused: only the second one may
  end the waiter's coroutine.
- The flight fails with an exception that is *not* a cancellation → a waiter
  that is still alive knows the owner is gone and can take the work over,
  while `coroutineContext.ensureActive()` still rethrows the waiter's own
  cancellation.

## Decision

The owner closes the flight with its own exception, `PreviewOwnerGone`, and the
in-flight entry leaves the map **before** the waiters are woken:

    withContext(NonCancellable) { mutex.withLock { inFlight.remove(key, flight) } }
    flight.completeExceptionally(PreviewOwnerGone())

`NonCancellable` is load-bearing: the owner usually runs its `finally` on the
way out of a cancelled coroutine, and a `Mutex.lock()` that has to suspend
there would throw — leaving a flight in the map whose owner is dead, which the
next caller would wait on forever.

`PreviewOwnerGone` is deliberately not a `CancellationException`. It is the
signal that means "the owner is gone, take the work over", and a waiter that
mistook it for its own cancellation would die instead of taking over — which is
the defect this decision fixes.

## Rationale

The repository is the layer that owns the flight, so it is the layer that has
to end it correctly. The alternatives were rejected for concrete reasons:

- `runCatching` around the wait is banned in a suspend function by the
  `NoRunCatchingInSuspend` detekt rule, and swallowing the cancellation it
  catches would break the rule's other half, `NoSwallowedCancellation`.
- Catching `CancellationException` and rethrowing it only when it is *ours*
  cannot be written here: the flight's failure is not the waiter's exception,
  so the check would have to distinguish two cancellations that look alike.
- Letting the waiters inherit the cancellation (the old behaviour) is the
  defect itself.

Removing the entry before waking the waiters is what makes the handoff
possible: a waiter woken by the owner's death must find no flight and start a
new one, not join a dead one and spin on it.

## Consequences

- `LinkPreviewRepositoryImpl.fetchOnce` has three statements left in its
  `finally`, in this order, and the order is the contract.
- A waiter takes the fetch over and the answer reaches the screen. Proven by
  `LinkPreviewRepositoryTest`: *a live waiter takes the fetch over when the
  owner is cancelled* — the test fails against the old code and passes against
  the new one.
- The in-flight map cannot keep a dead flight: *a refresh after every caller
  gave up starts a new fetch* covers it.
- The scope of the change is the repository only. The coordinator, the slot and
  the card are untouched, and the nullable `TaskDetailDeps.linkPreview`
  contract is unchanged.

## Links

- Issues: #3217 (runtime wiring), #3224 (concurrency and cache coverage).
- `shared/src/commonMain/kotlin/com/singularity/todo/core/linkpreview/LinkPreviewRepository.kt`
- `shared/src/commonTest/kotlin/com/singularity/todo/core/linkpreview/LinkPreviewRepositoryTest.kt`
