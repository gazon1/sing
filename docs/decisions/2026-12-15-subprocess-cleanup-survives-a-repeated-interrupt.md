---
title: "A repeated interrupt must not cut the subprocess cleanup short"
date: 2026-12-15
tags: [process, desktop, notifications]
status: accepted
---

## Context

`Subprocess` is the only place in the app that starts an operating-system process. Its
job is narrow: run a command with a bounded wait, and never leave a child behind.

The wait has three ways to end — the process exits, the bounded wait times out, or the
thread is interrupted while blocked in `waitFor`. The third one is not exotic: the IO
dispatcher interrupts a coroutine that is cancelled while it is blocked in a native wait,
and the Desktop reminder path calls `systemctl` through this helper.

The cleanup for a timeout or an interrupt was: SIGTERM, wait for the grace bound, SIGKILL,
wait again. The waits were bounded, so the cleanup could not hang forever — but a
**second** interrupt arriving inside one of those waits escaped as an
`java.lang.InterruptedException`, and the exception ended the cleanup *before* the SIGKILL
step. The child was left alive and unreaped, and the interrupt flag stayed cleared, so the
caller could not even tell that it had been interrupted.

## Idea

1. **Let the interrupt through.** The cleanup is interrupted; let the exception propagate and
   let the caller handle it.
2. **Swallow the second interrupt, keep the flag.** The cleanup records the interrupt,
   continues the escalation, and restores the flag at the very end.
3. **Make the cleanup a supervisor.** Give the helper a full process-lifecycle contract:
   restart, health checks, output streaming.

Option 1 leaves a live child — the exact thing the cleanup exists to prevent. Option 3
grows a narrow helper into a process supervisor, which the helper is not and should not
become.

## Decision

**The cleanup runs to its end even when it is interrupted, and it reports what it
confirmed.**

- `destroyAndReap` returns a boolean: true only when the child was confirmed gone.
  A false is never reported as a successful reap.
- Each grace wait is separately bounded, so the escalation is at most two grace windows —
  the cleanup cannot wait forever.
- An interrupt during a grace wait is caught, recorded, and treated as "not confirmed" for
  that step. The escalation continues: SIGTERM, then SIGKILL, then a second bounded wait.
- The interrupt flag is restored **after the last wait**, not before. Restoring it earlier
  makes the next `waitFor` throw at once, which is exactly the escalation the method
  exists to complete.
- `destroy()` and `destroyForcibly()` are best-effort: a child that is already gone, or
  a process handle that refuses the signal, must not stop the SIGKILL escalation.
- The interrupt stays the primary cause. The wait still answers with the existing
  `-1` sentinel for both a timeout and an interrupt, and a cleanup that was itself
  interrupted is logged as an extra — never as a replacement for the reason the wait ended.

The helper stays narrow: it starts a command, waits with a bound, and reaps. It is not a
supervisor, and this decision does not make it one.

## Rationale

**Why the flag is restored last.** The JVM clears the interrupt flag when it throws
`InterruptedException`, so the flag is not the problem — the *timing* of the restore is.
Restoring it before the escalation finishes turns the next bounded wait into an immediate
throw, which is the failure this fixes.

**Why "not confirmed" rather than "confirmed".** An interrupted wait tells us nothing about
whether the child died. Reporting it as confirmed would be a false claim about a process
that may still be running; reporting it as "not confirmed" keeps the SIGKILL step in play
and leaves the truth with the caller, which logs it.

**Why the result is a value and not an exception.** The cleanup runs on the failure path of
another failure. An exception thrown by the cleanup replaces the original cause — the
caller would learn that "the cleanup failed" instead of "the command timed out and the
child may still be alive". The original cause is the one worth reporting.

**Why the helper does not grow.** The helper exists to run a command and not leak it. A
supervisor would bring restart policies, health checks and output streaming — none of
which any caller in this repository needs, and all of which would make the narrow contract
harder to reason about on the interrupt path, where the reasoning is already the hard part.

## Consequences

- A repeated interrupt during cleanup no longer skips the SIGKILL escalation.
- The interrupt flag is restored after the cleanup, so a caller that checks it sees the
  interrupt it was given.
- A cleanup that could not confirm the child's death is logged with the argv, and the
  helper reports "not confirmed" instead of claiming a successful reap.
- The wait's public contract is unchanged: a timeout and an interrupt both answer `-1`.

## Links

- `shared/src/jvmMain/kotlin/com/singularity/todo/core/process/Subprocess.kt`
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/process/SubprocessInterruptionTest.kt`
