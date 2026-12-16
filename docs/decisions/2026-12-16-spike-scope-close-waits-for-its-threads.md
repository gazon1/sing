---
title: 'The spike scope waits for its own threads before it says it is closed'
date: 2026-12-16
status: accepted
tags: ['ai', 'architecture', 'desktop']
issue: '#3571'
---

# The spike scope waits for its own threads before it says it is closed

## Context

`:desktop-ai` is a spike module: a JVM-only prototype of Spring AI Agent, kept
because the question it answers ("is Spring AI Agent a better foundation for
advanced JVM-only workflows than the orchestration this application already
owns?") deserves an answer with evidence rather than an announcement. The
findings are in `docs/research/3571-spring-ai-agent-evaluation.md`.

`SpikeScope` owns the executor the spike runs on: a virtual-thread-per-task
executor and a `CoroutineScope` on top of it. Its `close()` cancelled the scope
and called `executor.shutdownNow()`, and returned.

That is not a shutdown. `shutdownNow()` asks the executor to stop: it
interrupts the threads that are running and drops the tasks that are queued,
and it returns before any of them has finished. A caller that saw `close()`
return could not tell whether the scope still owned a running thread — and
the acceptance criteria of #3571 claim a bounded shutdown that the code did
not deliver.

The JDK already has the missing half, and it is three lines:
`awaitTermination(timeout, unit)` blocks until the executor has terminated,
and it answers with a boolean when the bound passes.

## Idea

Let the close wait for the threads it owns, with a bound, and report a
shutdown that did not happen instead of hiding it.

## Decision

- `SpikeScope.close()` cancels the scope, asks the executor to stop, and then
  waits for the executor to terminate, with a five-second bound.
- The wait is bounded, and a bound that passes is a failure, not a success:
  the close throws `SpikeScopeShutdownException`. A close that cannot prove
  the threads are gone must not look like a close that proved they are.
- An interrupt of the calling thread ends the wait at once. The JDK clears the
  interrupt status when it throws `InterruptedException`, so the status is
  restored before the failure is reported: the caller asked to be interrupted
  and still has to learn that the close did not finish.
- Closing twice is safe. The second close finds the shutdown already done and
  reports the same outcome the first one did.
- No lifecycle framework, no extra abstraction and no global executor: the
  JDK primitives are the whole of it.

## Rationale

- The defect was not that the shutdown was unbounded — it was that it was not
  *confirmed*. `close()` has to be the point where the caller learns whether
  the scope is really done.
- Failing loudly beats failing quietly here, because the alternative is a
  spike that measures a shutdown the application would not get. The same
  reasoning the spike itself applies to Spring's cancellation: "cancelled" is
  a fact about the tool, not about the call.
- The interrupt is restored by hand because the JDK does not do it:
  `ThreadPerTaskExecutor.awaitTermination` delegates to
  `CountDownLatch.await`, and the `InterruptedException` it throws arrives
  with the interrupt status already cleared. Losing it would make the next
  blocking call in the caller fail for the wrong reason.
- Five seconds is long enough for a task that notices its interrupt and short
  enough that a stuck task does not hang the caller.

## Consequences

- `close()` may now throw, and may block for up to five seconds. The callers
  are the spike's own `Main.kt` and its tests; both want the failure.
- A test that leaves a task that ignores its interrupt makes every later close
  of that scope slow. The scope's tests release their tasks.
- The spike module grew one exception type and one test class. The application
  is untouched: nothing outside `:desktop-ai` depends on the scope.

## Links

- `desktop-ai/src/main/kotlin/com/singularity/todo/desktopai/SpikeScope.kt`
- `desktop-ai/src/test/kotlin/com/singularity/todo/desktopai/SpikeScopeTest.kt`
- `docs/research/3571-spring-ai-agent-evaluation.md`
- `docs/decisions/2026-12-16-advanced-orchestration-stays-app-owned.md`
