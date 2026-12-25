---
title: "A failed enqueue is reported in one place: one helper, four overloads"
date: 2026-12-24
status: accepted
tags: [sync, error-reporting, refactoring]
---

# Context

`SyncEngine` has four enqueue overloads — `enqueue(entity)`, `enqueue(entity, scope)`,
`enqueueAll(entities)` and `enqueueAll(entities, scope)`. Each of them repeated the
same five steps: run the `OutboxService` operation through `runCatchingResult`, return
on success, convert the failure to an `AppError`, report the *original* cause to
Kermit and to the `CrashReportingPort` under `sync.enqueue_failed`, and return the
original `Result` to the caller. Only the message differed.

The reporting is not optional and was not to be weakened (#1354): the local write of
an entity may already have succeeded when the enqueue fails, and the result is a
local edit that will never reach the server. Silence there is a silent data loss.

But the duplication was four copies of a contract. A future change to the report —
a new payload, a different severity, a different event name — would have had to be
made in four places, and the four copies could drift.

# Idea

One private function owns the conversion and the reporting. The four public overloads
stay explicit — each still calls the `OutboxService` method it means to call, with
the same entity list and the same scope — and each keeps its own message.

# Decision

**`SyncEngine.reportEnqueueFailure(result, message)` is the single reporting path; the four overloads delegate to it.**

- The helper takes the `Result` and a message *producer* (`() -> String`), so the
  message is built only when there is a failure to describe. A successful enqueue
  therefore produces no log line and no crash report.
- The helper reports the **original cause** — `error.original()` — not only the
  `AppError` wrapper, so the crash report carries the underlying exception.
- The event name stays `sync.enqueue_failed`; the severity, the payload and the
  crash-reporting policy are unchanged.
- `CancellationException` still propagates: `runCatchingResult` rethrows it before
  the helper ever sees the result, so a cancellation produces no report and no
  cancellation-specific report is added.
- The helper is a plain private function on the engine, not a new class and not a
  generic reporting framework.

The `DroppedResultIsReportedTest` architecture guard had to learn this shape: it
now follows a call to a **private** helper **of the same type**, **without a
receiver**, which reports the captured failure. It deliberately does not follow a
public reporter of another type — a helper that reports something else is not a
report of this result.

# Rationale

- One copy of a contract is one thing that can be wrong. Four copies are four.
- The message producer keeps the four messages where they belong (next to the
  overload that knows which operation failed) while the *reporting* — the part that
  must be uniform — lives in one place.
- A small private function is the right size for this: the reporting needs the
  logger, the crash reporter and the result, and it needs nothing else. A class
  would be a framework for one caller.
- Following a private helper of the same type in the architecture guard is the
  honest reading of the rule: the rule is about a captured result not being
  reported, not about where the report is written.

# Consequences

- Changing what a failed enqueue reports is a one-place change.
- The four overloads are shorter and read as what they are: an operation plus a
  message.
- The guard now accepts one more legitimate shape of report, and has two control
  tests that pin the boundary: a public reporter of another type is still not
  followed.

# Links

- `docs/decisions/2026-12-24-the-sync-engine-is-assembled-in-one-place.md` — the
  same engine, shrunk to the dependencies it actually uses.
- `docs/architecture/sync.md` — how the engine, the outbox and the phases relate.
- Issue #1354 — the reporting contract this change preserves.
