---
title: "zt-exec owns finite command execution and Linux sessions own process groups"
date: 2026-12-19
status: accepted
tags: ["build", "migrations", "subprocess"]
---

# zt-exec owns finite command execution and Linux sessions own process groups

## Context

The migration suite implemented stream pumping, process waits and timeout handling
inside `SupabaseCli`. `GitHistory.contentAt` read stdout to EOF before it waited
with a deadline. Other finite JVM commands had their own versions of process
execution. Session ownership remains necessary when a CLI leaves an orphan behind.

## Idea

Use a common JVM command runner for finite commands and retain the Linux-specific
session lifecycle required by the integration suite.

## Decision

`ProcessRunner` and `StandardProcessRunner` live in the JVM source set of
`:core-base`. The runner accepts argv, a deadline, a working directory, additional
environment variables and optional stdin. zt-exec 1.13.0 drains stdout and stderr
and waits for the result. Nonzero exit codes are results, startup failure is an
I/O exception, deadline expiry is a `ProcessTimeoutException` with collected
output, and interruption propagates. A failing invocation stops its direct process
before returning. Legacy one-shot wrappers explicitly choose merged output or a
storage limit when their callers require it.

`GitHistory`, one-shot commands in `Subprocess`, the ADR CLI and finite-command
test fixtures call the shared runner. Long-lived duplex protocol sessions still
use their existing streaming interfaces.

The build logic of the integration suite is outside that boundary: the build
time of the application and the runtime of the application are different
boundaries, and a build step that needs the product's modules to run a command
breaks the first one. The unpacking of the CLI archive is therefore bounded by
the build script itself: the archive is unpacked under a deadline, its output
goes to a file (a file cannot block the writer, so the build never waits for a
reader), a command that does not finish in time is killed and waited for
bounded, the binary is looked for in a staging directory and moved into place
only after it was found, and the stamp of the artifact is written last — after
the unpack succeeded and after the binary it names was verified. A failed
unpack leaves neither a partial binary nor a stamp behind. The task
`verifySupabaseCliUnpacking` checks that behaviour against controlled commands:
one that never finishes, one that fails, one that leaves a part of the binary
behind, one without a binary, and one that succeeds.

The fetching of the same archive is bounded the same way, because a network
operation is no more patient than a command: the connection has a deadline of
its own, the wait for the data has a deadline of its own, the archive lands in
a temporary file, and only a file whose SHA-256 matches the pinned value is
published. A failed fetch leaves the archive of the previous run where it was
and leaves nothing of itself behind, and the stamp of the artifact is still
written last, by the install. The task `verifySupabaseCliFetching` checks that
behaviour against servers on the loopback: one that sends the archive, one that
sends another archive, one that accepts the connection and says nothing, one
that sends a part of the archive, and one whose accept queue is full, so that
the connection is never established.

`LinuxProcessGroup` implements the same command contract in the migration suite.
It uses zt-exec's asynchronous execution and output pumps, observing the leader's
exit separately so session cleanup precedes waiting for the complete result.
`ProcessGroups` owns the Linux mechanism. The validated `setsid` wrapper records
its kernel PID, PGID and SID before `exec`. A failed confirmation rejects the
launch and cleans up the possible session. Cleanup sends TERM to the verified
process groups of the session, waits a bounded grace period, sends KILL to remaining
groups and checks for survivors. Observed detached descendants are tracked by
handle — and so is every descendant that was observed inside the session, since
a child seen there may leave it afterwards and its handle is then the only
thing that still names it. A process that left both the session and the
observed tree is found by the output it holds: the inode numbers of the pipes
of the CLI are read from `/proc` while the CLI is alive, the processes holding
those pipes are released, and the release is reported in the result. The
session of the JVM is excluded, and a released group stays released on
repeated cleanup. Cleanup errors accompany the original failure.

## Rationale

The zt-exec deadline covers stream drainage as well as the wait for process exit.
Its stopping mechanism operates on the direct process. The integration suite also
needs to reach grandchildren and orphans that retain the session, including
members of another process group in that session. Observing the leader's exit
makes it possible to release those groups before the library finishes the output
pumps. The Linux component obtains group identity from `/proc` and uses the system
`kill` executable to signal group IDs; no additional process-management library
is required.

The published zt-exec POM declares Apache-2.0 and `slf4j-api` 1.7.32 as its sole
runtime dependency. Its implementation is a JVM-only dependency in the central
version catalog.

## Consequences

- Finite JVM commands use the shared execution contract. Stdout and stderr are
  collected separately by default, with a deadline for the complete execution.
- The standard runner guarantees termination of the process it started on failure;
  descendants require session ownership. An escaped process outside both the
  session and the observed tree is released when it holds the output of the
  CLI — the pipe that keeps the command from coming back is what names it. A
  process that holds nothing is outside the Linux guarantee, and that limit is
  stated rather than implied.
- Linux session ownership is available when a suitable `setsid`, `/proc` and the
  group signalling executable are available. Pre-launch fallback uses observed
  descendants and explicitly reports its weaker guarantee.
- The Supabase output storage limit remains two MiB with a truncation marker.
  A stalled reader reports timeout after its bounded drain wait.
- The build logic of the migration suite bounds its own commands the same way,
  without borrowing the runner of the application: the boundary between build
  time and runtime is a boundary, not an inconvenience.
- The migration replay, its placement in CI and the PostgreSQL assertions remain
  governed by the earlier migration ADRs.

## Links

- `core-base/src/jvmMain/kotlin/com/singularity/todo/core/process/ProcessRunner.kt`
- `core-base/src/jvmMain/kotlin/com/singularity/todo/core/process/StandardProcessRunner.kt`
- `integration-tests/src/test/kotlin/com/singularity/todo/integration/LinuxProcessGroup.kt`
- `integration-tests/src/test/kotlin/com/singularity/todo/integration/ProcessGroups.kt`
- `integration-tests/src/test/kotlin/com/singularity/todo/integration/LinuxProcessGroupTest.kt`
- `docs/decisions/2026-12-17-the-migrations-are-checked-by-postgresql.md`
- `docs/decisions/2026-10-07-closing-child-streams-sends-sigpipe.md`
- [zt-exec 1.13.0](https://central.sonatype.com/artifact/org.zeroturnaround/zt-exec/1.13.0)
