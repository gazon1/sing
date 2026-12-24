---
title: "The pull cursor holds at an event this build cannot read"
date: 2026-12-18
status: accepted
tags: [sync, protocol, cursor]
issue: "#3760"
---

# The pull cursor holds at an event this build cannot read

> **Consolidated (2026-12-18).** The decision is written out in full in
> [`specs/017-sync-recovery-and-consistent-snapshots/spec.md`](../../specs/017-sync-recovery-and-consistent-snapshots/spec.md)
> — sections «Курсор и доставка» and «Альтернативы и принятые решения». That
> specification is the source of truth for this part of the protocol; this file is
> the record of the decision and of why it was taken.

## Reconciliation with the diagnostic shelf (#3793, PR #3684)

The cursor hold applies to both Unsupported and Corrupt. Corrupt has its own
outcome for an absent or malformed document in a supported protocol. The
diagnostic shelf transaction retains that event's original payload and
identity and increments the delivery counter on redelivery. Its success
reports sync.unsupported_event and still holds the cursor; a failed write or
trim reports sync.pull_stalled. Unknown types and future protocols remain
Unsupported. In either case later events wait and the successful-sync mark
stays unchanged. The diagnostic row has no role in cursor acknowledgement.
This clarifies the historical decision of 2026-12-17 without changing the
server protocol or shelf schema.

## Context

The pull cursor answers one question: may the client move past an event it has
been offered? An event written by a *newer* client — a protocol version this
build does not speak, or a payload it cannot decode — fits neither of the answers
that existed. It cannot be applied by this build, ever: the bytes on the wire are
identical on every delivery. And it will not be sent again by anybody: the client
that wrote it believes it succeeded, so nothing re-pushes it. It was nevertheless
reported as `Skipped`, so the cursor advanced, the event was consumed, the row was
never written on this device, and the pull reported success. The change was gone,
and the summary said it had arrived (#3760).

The server keeps `sync_events` indefinitely, so an event that is not consumed is
still there — the same event is offered again on the next pull, and a build that
can read it applies it then. That is what makes holding the cursor a recovery
rather than a wedge.

## Decision

`ApplyOutcome` gains an `Unsupported` arm: the event was delivered, this build
cannot read it, and nobody will send it again. The cursor holds at the last event
that was applied; the event stays on the server; the pull fails visibly with the
code `sync.unsupported_event`.

- `Applied` advances the cursor, `Skipped` advances it (the sender will send the
  event again), `Failed` holds it (a transient write failure), `Unsupported` holds
  it.
- The pull stops at that event rather than skipping it and carrying on: the events
  after it are newer than it, and applying them over a hole would leave a state
  that no ordering of the feed could explain.
- The two failures are reported under different codes on purpose.
  `sync.unsupported_event` is a standing condition about the server — this app is
  too old, and an app update is what ends it — while `sync.pull_stalled` is a
  per-event failure that may clear on its own.
- The server's capability filter is unaffected: rows the server filtered out for
  this client still advance `nextLsn`, so a client that never receives a type it
  does not know is not pinned by them.

### The alternative: quarantine

Advancing the cursor, keeping the event in a local quarantine table and reporting
it was rejected: it needs a table, a schema version and a migration for a case the
server already covers; it needs a second delivery path — a second way for the same
event to be applied twice; and it does not remove the wedge, it only moves the
*report* of it from a stalled pull to a stored row. The chosen policy trades a
loud, reversible wedge for a silent loss.

## Rationale

The cursor is the only thing that decides whether an event is ever seen again, so
its answer has to be right about *who else could send the event*. Nothing will
re-send an event whose sender believes it succeeded, and the server keeps the
event, so the only party that can still apply it is a build that can read it — a
later version of this build. Holding the cursor is therefore the only policy under
which the change is recoverable.

## Consequences

- A device that is too old for its account's protocol stops syncing, visibly, with
  `sync.unsupported_event`. It catches up when the app is updated.
- The pull stops at the unreadable event; the events after it are not applied.
  Their delivery is not lost — the server still holds them.
- The pull summary no longer counts a permanently unreadable event as applied: it
  is neither applied nor dropped, it is held.

## Links

- Issue #3760
- Specification: `specs/017-sync-recovery-and-consistent-snapshots/spec.md`
- `docs/decisions/2026-12-18-the-catch-up-strategy-for-a-type-the-client-gained-late.md`
- `docs/decisions/2026-12-17-capabilities-device-registry-and-legacy-clients.md`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncEngine.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/PullEventHandler.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/PullPhase.kt`
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/PullCursorHoldsAtUnreadableEventTest.kt`
- `infra/supabase/tests/2026-12-18-sync-cursor-hold-replay-regression.sql`
