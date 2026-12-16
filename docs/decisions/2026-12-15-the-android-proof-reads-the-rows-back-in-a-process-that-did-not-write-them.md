---
title: 'The Android proof reads the rows back in a process that did not write them'
date: 2026-12-15
status: accepted
tags: ['persistence', 'android', 'testing']
issue: '#3492'
---

# The Android proof reads the rows back in a process that did not write them

## Context

The personal-use readiness contract says that an acknowledged save survives the
death of the process that made it, and #3492 asks for a proof of it on Android
and on the desktop.

On the desktop the proof is easy: close the application, open it again against
the same application data directory, read the rows back. The Android half has a
shape the desktop half does not: an instrumentation test runs *inside* the
application process, and a test that killed that process would be killed with
it. The proof needs a second process of the same application — one that did
not write the rows and can read them back after the writer is gone.

The usual way to have that second process is a component declared with
`android:process`: the proof service or proof provider runs apart from the
process the test is in, the test kills it, and the next call to it starts a new
process that reads the rows back.

That does not work on every device. On the phone this proof was written on —
an Android 15 handset whose package parser is not the stock one — every APK that
declares `android:process` on a component fails to install:
`INSTALL_PARSE_FAILED_UNEXPECTED_EXCEPTION`, with
`ParsedProviderImpl cannot be cast to java.lang.String` in the parser's own
stack. The attribute is fatal for the whole package, not for the component: a
debug build that cannot be installed on the device is a worse outcome than a
missing proof, and a proof that only runs on the devices whose ROM happens to
parse the attribute is a proof with a hole in it.

## Idea

The proof does not need a second process *of the same package*. It needs a
process that did not write the rows. The death can happen between two runs of
the test instead of inside one:

1. The **write** run writes the profile through the production repositories,
   closes the database — the close is the commit — and writes down the id of
   the process that wrote it.
2. The process is terminated. `am force-stop` ends it without uninstalling the
   application and without clearing its data; the rows are on the disk.
3. The **read** run is a new process. It finds the note the write run left
   behind, checks that the process that wrote the rows is gone and that it is
   a different process, and reads the profile back through the production
   repositories.

## Decision

The Android proof is one test class with two halves, told apart by the
`restartProofPhase` instrumentation argument, and it is orchestrated by
`scripts/run-android-restart-proof.py`: the write half, `am force-stop`, the
read half. Without the argument the test decides for itself — a note from a
process that is no longer alive means the read half, anything else means the
write half — so a plain device run still proves the write path and the values.

The two APKs are installed by the script as well, and they are not the same
kind of package: the instrumentation is built as a **test-only** one, and the
package manager refuses to install a test-only package unless it is told that
it may (`INSTALL_ALLOW_TEST`, `-t` for `adb install`). Without the flag the
install ends in `INSTALL_FAILED_TEST_ONLY` and the proof never reaches the
device. The application is an ordinary package and is installed without the
flag; both keep `-r`, so the data of the write half is there for the read
half.

The desktop half needs no operating system to help it: a desktop process is
started by the JDK, so the two starts are two JVM processes — see
`docs/decisions/2026-12-15-the-desktop-proof-runs-in-two-jvm-processes.md`.

## Rationale

- The proof says what it means on every device the application runs on. The
  only thing it asks of the device is `am force-stop`, which every Android has.
- Nothing outside the test is needed: no second process in the debug manifest,
  no debug-only provider, no extra dependency, no new framework. The debug APK
  stays installable everywhere, which is what a debug APK is for.
- The termination is a real one. `am force-stop` ends the process the way the
  system ends a backgrounded application — no clean shutdown, no `close()` on
  the database, no flush of anything that was not committed. The rows are on
  the disk because the write half committed them, not because the process said
  goodbye.
- The read half is in a process that did not exist when the rows were written,
  and it says so: it compares the process id that wrote the rows with its own,
  and it checks that the writing process is gone.
- The assertions stay in JUnit, so the device tier's reports and floors see
  them like any other instrumented test.

## Consequences

- The proof takes two runs, and the death happens between them. A script owns
  that sequence; the test alone cannot perform it, because the process that
  would perform it is the process the test lives in.
- The write half leaves a database file and a note behind on purpose. They are
  the test's own: a database file of the test's own in the application's own
  database directory, under a profile id of the test's own. The read half
  deletes them, and the write half deletes what a previous run left.
- The desktop tier and the Android tier answer the same contract on different
  platforms and are reported separately. One of them passing says nothing about
  the other.

## Links

- #3492 — the proof this decision serves
- #3487 — the readiness epic it belongs to
- `androidApp/src/androidTest/kotlin/com/singularity/todo/persistence/CommittedDataSurvivesRestartTest.kt`
- `desktopApp/src/jvmTest/kotlin/com/singularity/todo/persistence/CommittedDataSurvivesRestartTest.kt`
- `scripts/run-android-restart-proof.py`
- `docs/decisions/2026-12-15-the-desktop-proof-runs-in-two-jvm-processes.md`
