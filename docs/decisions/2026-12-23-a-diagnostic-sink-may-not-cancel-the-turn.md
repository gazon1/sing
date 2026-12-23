---
title: "A diagnostic sink may not cancel the turn it observes"
date: 2026-12-23
status: accepted
tags: [ai, adk, diagnostics, coroutines]
---

# Context

The agent error diagnostic is best-effort observability: it records why a turn
failed, and it is not part of what the turn produces. The record is delivered
from two places — ADK's own error callback and the turn's catch path — and
both of them call the sink that the app injected.

A sink is application code, and application code fails. When it failed with an
ordinary exception, the record was swallowed and the turn kept its outcome.
When it failed with a `CancellationException`, the exception was re-thrown:
the turn's `LlmFailure` was replaced by a cancellation that nobody asked
for, and a failed turn turned into a cancelled one.

# Idea

The sink does not own the turn. Only the turn's own coroutine may cancel it.
A cancellation that comes from the sink is therefore a sink failure like any
other, and the only authority that can tell a sink failure apart from the
turn's own cancellation is the state of the coroutine that carries the turn.

# Decision

**The delivery of a diagnostic record is a suspend operation, and the sink's
exception is judged against the state of the turn's coroutine.**

- A `CancellationException` thrown by the sink is answered with
  `currentCoroutineContext().ensureActive()`. If the coroutine is still
  active, the sink's cancellation is dropped — the turn keeps the outcome it
  had. If the coroutine really is cancelled, `ensureActive()` throws the
  cancellation of the coroutine, and the turn ends as a cancellation.
- Ordinary exceptions thrown by the sink are dropped, and JVM `Error`s are
  not caught at all.
- The record is claimed before the sink is called, so a sink that fails does
  not produce a second attempt and does not duplicate the record.

# Rationale

- The exception type alone cannot tell the two cases apart: a
  `CancellationException` thrown by the sink and a `CancellationException`
  thrown by the coroutine are the same type. Only the coroutine's state says
  whether the turn was cancelled.
- The guarantee the diagnostics make is that they cannot change what the
  caller of the turn sees. A sink that throws a cancellation broke that
  guarantee in the most visible way: the turn stopped being a failure.
- A real cancellation must stay a cancellation. Swallowing it would turn a
  cancelled turn into a failed one, which is the mirror image of the defect.
- The coroutine is asked rather than inspected: no flag, no global state, no
  second source of truth about whether the turn was cancelled.

# Consequences

- `AgentTurnDiagnostics.noteAgentError()` and `reportFailure()` are
  suspend functions. Their callers are unchanged: the ADK plugin callback and
  the turn's catch path are both suspend already.
- A sink that throws a cancellation on a turn that was not cancelled no
  longer takes the turn's outcome with it; the caller still receives the
  original `LlmFailure`.
- A sink that cancels the turn's coroutine while it runs does cancel the
  turn: the cancellation reaches the caller and no diagnostic record is
  produced for it.

# Links

- `specs/017-ai-agent-architecture/spec.md` — the architecture the
  diagnostics belong to.
- `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AgentErrorDiagnostics.kt`
  — the owner of the record.
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/adk/AdkRuntimeTest.kt`
  — the behaviour both directions are tested in.
