---
title: 'The desktop proof runs in two JVM processes'
date: 2026-12-15
status: accepted
tags: ['persistence', 'desktop', 'testing']
issue: '#3492'
---

# The desktop proof runs in two JVM processes

## Context

Issue #3492 asks for a proof that an acknowledged save survives the death of
the process that made it. The desktop half of that proof opened the database
twice inside one JVM: the first launch built a Koin application and wrote the profile,
the second launch built another Koin application against the same application
data directory and read the profile back.

That is a weaker claim than the contract states. Both launches ran in one
process, so the second launch found everything the first one had left behind:
the same class loader, the same connection pool, the same process's memory. The
proof showed that Room can close a file and open it again — not that the file
the application opens on the next start holds the work.

The desktop can do what the phone cannot: a desktop process is started by the
operating system, so the proof can start a JVM of its own, let it die, and start
another one. The JDK has had `ProcessBuilder` for twenty years, and the
repository already uses it to run a second JVM from a test (`import-cli`'s
`SyntheticBackupCrossProcessTest`, `PublicationLockTest`).

## Idea

The proof runs the two starts in two JVM processes, the way the phone's proof
runs them in two application processes:

1. The **write** process starts the production application against a temporary
   application root, writes the profile through the production repositories,
   closes the database and the application, and exits. A write that is still in
   the write-ahead log when the process dies is a write that was never
   committed, so the close is part of the success.
2. The **read** process starts the production application against the same
   application root and reads the profile back through the production
   repositories, checking the values and the relations between them.

The parent test starts each process with the JDK's own `java` binary, the
module's test runtime classpath, and a `main` in the test source set. The two
processes share nothing but the directory: the command line is the only channel
between them, so no object, no connection, no DI container and no in-memory
state can cross the boundary. The parent waits for the first process to be gone
before it starts the second one, and it checks the process ids to prove it.

## Decision

The desktop proof is a parent test that starts two child JVMs, and a `main` in
`desktopApp/src/jvmTest` that is the entry point of each child. The child takes
the phase (write or read) and the application root; it prints its own success
marker and exits with 0 when the phase succeeded, and with a non-zero code and
a stack trace when it did not.

The parent fails the test when a child cannot be started, does not finish in
time, exits with a non-zero code, or does not print its success marker — and it
reports the child's own output in the failure message, so the diagnosis comes
from the process that failed.

The proof never touches the user's home: the application root is a temporary
directory, and the platform module is the one that takes a root. The profile is
named by a fixed id, so both processes agree on whose rows they are looking at.

## Rationale

- The proof now says what the contract says. The rows are read by a process that
  did not exist when they were written, and that process starts the application
  the way the application starts it: the production platform module, the
  production factory, the production migrations.
- No new infrastructure. The JDK starts the process; the parent waits for it.
  There is no library of process supervision, no extra dependency, no second
  Gradle module, and no script that has to run beside the test.
- The failure of a child is the failure of the proof, and it is legible: the
  child's exit code and its own words reach the parent's assertion message.
- The temporary directory is the parent's own; JUnit removes it after the test
  and reports a failure of the cleanup next to the failure of the test, not
  instead of it.

## Consequences

- The proof needs the child's classpath. The parent takes it from the test JVM
  it runs in (`java.class.path`), which is the module's test runtime
  classpath — the same mechanism `import-cli`'s cross-process tests use.
- The two children run sequentially, so the proof takes two JVM starts: about a
  second of wall clock on the desktop tier.
- The unreadable-database half of the proof moved into the child as well: the
  read process has to fail, and the file it could not read has to be left
  alone. A startup that silently replaced the file with an empty database would
  pass a test that only looked at the rows.
- The desktop tier and the Android tier answer the same contract on different
  platforms and are reported separately. One of them passing says nothing about
  the other.

## Links

- #3492 — the proof this decision serves
- #3487 — the readiness epic it belongs to
- `desktopApp/src/jvmTest/kotlin/com/singularity/todo/persistence/CommittedDataSurvivesRestartTest.kt`
- `desktopApp/src/jvmTest/kotlin/com/singularity/todo/persistence/DesktopRestartProofChild.kt`
- `docs/decisions/2026-12-15-the-android-proof-reads-the-rows-back-in-a-process-that-did-not-write-them.md`
