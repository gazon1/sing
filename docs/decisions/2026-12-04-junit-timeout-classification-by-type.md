---
title: Classify JUnit timeouts by exception type on Jupiter 5.12
status: accepted
date: 2026-12-04
tags: [testing, junit]
---

# Classify JUnit timeouts by exception type

## Context

`CoroutinesTimeoutExtension` decided whether to write coroutine diagnostics by
matching the exception's class name and message ("Timeout", "timed out", "timeout").
That is a heuristic: it misfires on unrelated failures whose message contains the
word, and misses a timeout that arrives wrapped.

The obvious fix — "use Jupiter's own timeout exception type" — needs the type to exist
and to be public. Checked in the bytecode of the pinned 5.11.4 and of 5.12.2:

- The engine builds the timeout failure in `TimeoutExceptionFactory`, and it builds
  `java.util.concurrent.TimeoutException` — in the same-thread mode and in the
  separate-thread mode alike. The separate-thread mode adds the original failure as
  the timeout's cause.
- There is NO `org.junit.jupiter.api.TimeoutException` in 5.11.4, 5.12.2, 5.13.4 or
  6.1.3: `junit-jupiter-api` only ships the private
  `Assertions.AssertTimeoutPreemptively.ExecutionTimeoutException` (a `JUnitException`),
  which the preemptive assertion path throws.

So the type Jupiter reports a timeout with is the JDK's
`java.util.concurrent.TimeoutException`. Matching it by type is the whole fix; no
framework, no wrapper type, no message parsing.

## Decision

- Pin JUnit Jupiter 5.12.2 / Platform 1.12.2 / Vintage 5.12.2.
- Classify a timeout as `throwable is java.util.concurrent.TimeoutException`, with one
  cause level checked so a wrapper cannot hide it.
- Write the dump best-effort and rethrow the original throwable unchanged.

## Consequences

- A failure whose message mentions a timeout no longer produces a coroutine dump.
- The classifier is three lines; the separate testable helper and the cause-depth
  constant that came with it are gone.
- Jupiter 5.12 is newer than the previously pinned 5.11.4, so the whole suite runs
  against a different engine release — the risk is behavioural, not API.

## Links

- `shared/src/jvmTest/kotlin/com/singularity/todo/test/helpers/CoroutinesTimeoutExtension.kt`
- `gradle/libs.versions.toml`
- Issue #3347
