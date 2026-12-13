---
title: "The Desktop failure bundle owns its attempt directory, and one classification decides the retry"
date: 2026-12-11
status: accepted
tags: ["testing", "desktop", "diagnostics"]
---

# The Desktop failure bundle owns its attempt directory, and one classification decides the retry

## Context

The Desktop UI test harness had four defects, all of them in the machinery that
runs a failing test and explains it:

- **The attempt directory had three owners and no lifecycle** (#3431). The
  directory was keyed by the test class and the attempt number alone, the harness
  assembled a second path by string for the post-body diagnostics, and the bundle
  *deleted* the directory before it wrote its own artifacts. Two methods of one
  class shared `attempt-1/`, and the second method's bundle destroyed the first
  method's diagnostics.
- **The bundle's error handling was inconsistent** (#3432). An artifact write was
  wrapped in an inner `runCatching` that caught `Throwable`, so an `Error` and a
  `CancellationException` were swallowed there, while the operations next to it
  let them through. The directory preparation ran outside the guarded collection,
  so a filesystem error there replaced the original test failure. An
  `InterruptedException` was converted into a diagnostic failure and the interrupt
  flag was lost.
- **Two retry layers, and no failure kind excluded** (#3433). The harness loop
  and a JUnit extension both retried every `Throwable`. The extension was broken
  besides: it called `invocation.proceed()` a second time, which JUnit forbids,
  so a failing desktop test reported the framework's complaint instead of its own
  failure — and the body never ran again.
- **The frozen frame clock was never restored** (#3430). The failure path froze
  `mainClock.autoAdvance` to photograph the last frame; the harness retries inside
  the same receiver, so the next attempt inherited the frozen clock and failed for
  a reason the diagnostics introduced.

## Idea

- One object owns the directories of an invocation, and the bundle asks it where
  the attempt goes instead of assembling a path of its own.
- The attempt directory belongs to one invocation, and nothing deletes it: the
  path is unique, so there is nothing of another attempt to clean up.
- One table classifies a failure, and every layer that decides what to do with it
  applies that table — before the bundle is collected, not after.
- The bundle collects its artifacts one by one: an ordinary failure is reported,
  a cancellation and an `Error` propagate.
- The frame clock goes back to the value it was found in, on every path.

## Decision

**The path.** `build/diagnostics/<TestClass>/<invocationId>/attempt-N/`, where
`invocationId` is a UUID drawn once per harness invocation (`DiagnosticsDirs`).
The retries of one invocation share it; the next invocation of the same class
never does. `baseline/` stays class-scoped. No directory is ever deleted — the
attempt directory is prepared by its owner (`DiagnosticsDirs.prepareAttemptDir`),
inside the bundle's guarded collection, so a filesystem error there is reported
instead of replacing the failure it explains. The artifact names and their
content are unchanged: this is a change of the path, not of the artifact set.

**The preparation of the directory is exclusive.** `Files.createDirectories`
does not create anything exclusively: it succeeds on a directory that is already
there, and a directory that belongs to somebody else would be written into as if
it were ours. So the owner prepares the attempt directory itself, and the
preparation distinguishes three cases:

- the **first** creation is atomic — `Files.createDirectory` either creates the
  directory or fails, and the owner records itself in it (`.attempt-owner`);
- a **repeat** access by the same invocation finds its own marker and is
  accepted: the post-body diagnostics and the bundle write into the same
  directory, and the second one must not be a surprise for the first;
- a directory that exists and is **not** this invocation's is refused: somebody
  else's artifacts are not this attempt's to write into, and nothing is deleted
  on the way out.

Every writer goes through that one operation — the bundle, the post-body
diagnostics (`a11y.txt`, `steps.txt`) — because the directory has to be created
before it can be written into, and a second way of creating it is a second way
of getting it wrong.

**The preparation is a precondition of the artifacts, not one of them.** The
artifacts write into the attempt directory, so a directory that is not ours
must not be written into at all: the bundle prepares the directory once, before
the artifacts run, and a refused or failed preparation is reported as a
diagnostic failure and stops every artifact that writes into that directory.
Reporting the refusal and writing into the refused directory anyway would leave
the exclusive ownership as a sentence in a report.

**The owner marker is not optional.** Without it, a directory cannot be told
apart from a foreign one later, so a marker that could not be written means the
directory was not prepared: the failure is reported, not swallowed. A
cancellation and a fatal `Error` are not swallowed either — they mean the run
is over.

**The preparation is classified like everything else.** The preparation is a
filesystem operation of its own, and it can be interrupted like any other: the
owner marker is written through a file channel, and a channel opened on an
interrupted thread reports the interrupt instead of doing the work — the flag
is still set when the failure arrives. So the failure of the preparation goes
through the same classification as the failure of an artifact: an interrupt
clears the flag and says that the thread was interrupted, so the attempt is not
retried and the flag goes back on after the teardown. An interrupt keeps its
type on the way there as well — wrapped in a plain `IOException`, it would be
an ordinary filesystem error to the caller, and the flag would stay set.

**A missing owner marker is an answer; a broken read is not.** The owner of the
directory is read to tell "mine" from "somebody else's". Only an **absent**
marker answers that question — it is what a directory of another invocation
looks like. Every other failure of the read keeps its type: an interrupt that
arrived while the marker was read is an interrupt of the thread, and a plain
null would turn it into "a directory of somebody else", an ordinary read error
would hide a directory that cannot be read at all. Swallowing both would leave
the interrupt flag set and the classification blind — the same defect the
collection of the artifacts had.

**The classification** (`FailureClassification`), applied by the harness *before*
it collects the bundle:

| Throwable | Retried? | Failure bundle collected? |
| --- | --- | --- |
| ordinary `AssertionError` / ordinary `Exception` | yes | yes |
| `InterruptedException` / `ClosedByInterruptException` | no | yes |
| `CancellationException` | no | no |
| fatal `Error` (`VirtualMachineError`, `ThreadDeath`) | no | no |

A cancellation and a fatal error mean the run is over: collecting a bundle would
only add work to a JVM that is already in trouble. An interrupt keeps its bundle
— the diagnostics are exactly what an interrupted test needs — but the flag is
cleared before the bundle work (the bundle interrupts the thread itself) and
re-asserted **after** the framework's teardown, when the failure is on its way to
the caller. The order is load-bearing: the teardown of the Compose test
framework talks to the AWT event queue, and a flag set before it makes the
framework report its own `InterruptedException` — with no message and no
relation to the test — instead of the failure the test raised.

**The retry layers.** The JUnit extension is **removed**, not repaired. JUnit
allows an invocation to be proceeded exactly once, so a hand-rolled re-proceed
cannot work; a repaired extension would have to be a JUnit test template, and
the harness loop already *is* the retry layer. Two layers can only disagree about
what a failure is, and the disagreement is invisible until a test retries a fatal
error. The harness loop applies the classification; there is no second layer to
apply it to.

**The bundle's error handling.** The artifacts are a list of named operations,
collected one by one. An ordinary failure is reported and the remaining
artifacts still run; a `CancellationException` and an `Error` propagate; an
`InterruptedException` is reported and the interrupt flag is **cleared**, not
set.

**The best-effort diagnostics have one policy too.** The post-body diagnostics
(`a11y.txt`, `steps.txt`, the baseline) are best-effort: an ordinary failure of
one of them is a gap in the report, not a failure of the run, and it must not
fail a test that passed. But the three non-ordinary failures are not gaps: a
cancellation means the run was called off, an `Error` means the JVM is in
trouble, and an interrupt means the thread was told to stop. Swallowing an
interrupt there would report the test as **passed** while the thread was
interrupted, and the flag would reach the teardown of the framework, which
breaks when it is set. So the best-effort operation applies the same table as
everything else (`runBestEffortDiagnostic`): an ordinary failure is swallowed,
the three others reach the harness, which already knows what to do with them.

**The boundary of a retry does not swallow an interrupt.** The retry loop used
to *clear* the interrupt flag before every attempt. The flag of a handled
interrupt is already off by then, so the call only ever removed an interrupt
that nobody had handled: an interrupt that arrived between two attempts was
thrown away, and the next attempt started on a thread that was supposed to be
stopped. The flag is **checked** at the boundary instead: if it is set, the loop
ends as interrupted, the failure of the test stays the failure of the test, and
the flag goes back on after the teardown. The flag is cleared at the exit of the
loop — the teardown of the framework breaks when it is set — and re-asserted by
the harness after it.

**An interrupt is never a pass.** The exit of the retry loop looks at the flag
of the thread, and a flag that is set turns the outcome into a failure: the
failure of the test when there is one, and an `InterruptedException` of its own
when the test did not fail at all. A test whose thread was interrupted did not
succeed, and reporting it as a success hides the interrupt from the report
altogether — the flag comes back, the test is green, and the run looks clean.
The interrupt of a *passing* body is the case that shows it: the body is not
the failure, and only the thread knows that the run was over.

**The diagnostics have one best-effort policy, and it is the classification.**
The semantics dump, the Allure attachments, the post-body diagnostics — all of
them are best-effort, and all of them apply the same table: an ordinary failure
is a gap in the report (the semantics dump says so in its fallback, the
attachments move on to the next file), a cancellation and an interrupt reach
the caller, and an `Error` stays an `Error`. A `runCatching` in one of those
places would swallow all three: an interrupted semantics dump would become the
line "tree unavailable", and the report would not know that the thread was
interrupted at all — which is exactly the state in which the next attempt must
not start and the flag must go back on after the teardown.

An interrupt that escapes the diagnostics is *reported*, not thrown: the
diagnostics are still diagnostics, and an interrupt in them is a fact about the
thread rather than about the test. The failure of the test stays the failure of
the test, the flag is cleared for the teardown, the attempt is not retried, and
the flag goes back on after the teardown.

"An interrupt" is what `FailureClassification.isInterrupt` says it is: an
`InterruptedException` and a `ClosedByInterruptException`. The second one is
the same event seen from the I/O side — a blocking read woke up because the
thread was interrupted — and the interrupt flag can still be set when it
arrives: catching it is not the same as handling it. The classification is
the one the retry layer applies, and the bundle applies the same one, so the
two cannot disagree about what an interrupt is.

The flag was the other half of the bug. The collection used to put the flag back
on *inside* the collection, and everything that followed — the rest of the
artifacts, the summary of the steps, the semantics tree, the Allure
attachments, and the teardown of the Compose framework — then ran with the flag
set. A teardown that runs with an interrupt flag set makes the framework report
its own `InterruptedException` instead of the failure of the test.

So the collection *reports* the interrupt instead of acting on it:
`ArtifactCollectionResult` carries `interrupted`, the flag stays off while the
diagnostics run, the harness turns the report into `AttemptOutcome.interrupted`,
and the flag goes back on after the teardown. An interrupt inside the
diagnostics also ends the retry loop: the thread was interrupted, and the next
attempt would start on a thread that is still coming out of it. The failure of
the test stays the failure of the test; the failed artifact rides along as a
suppressed exception.

**The failure the caller gets is the failure the test raised.** The coroutine
machinery copies an exception on its way out of the coroutine: the copy keeps
the message and the stack trace, but it does **not** keep the suppressed
exceptions — and the suppressed exceptions are where the diagnostics of the
failure live (the artifacts, the steps, the semantics tree). A plain
`java.lang.AssertionError` is copied; a failure whose class carries fields of
its own (an `AssertionFailedError`, for one) is not, which is why a report can
keep its evidence in one case and lose it in the other. So the harness
remembers the failure it raised, and when the exception that arrives is the
copy of that failure, the original is thrown on to the caller: the failure the
test raised, with everything the diagnostics hung on it.

**The frame clock.** The harness records `mainClock.autoAdvance` before the
attempt and restores that value in a `finally` — on the failure path as well as
on the success path. The restore assigns the value it found and never advances
the clock: the frame is photographed, not played. A failing restore is reported
and never replaces the throwable in flight. `captureAnnotated` freezes and
restores the clock the same way, for the same reason.

**The report names its own bundle.** The bundle already hangs on the failure
everything it knows — the artifacts, the steps, the semantics tree — and it
hangs the path of the attempt directory there too (`<diagnostics: …>`). Gradle
prints the suppressed exceptions into the stack trace of the report, so the
report carries the exact path of the bundle of that failure. The reader
(`scripts/test-evidence.py`) follows that path instead of guessing which
invocation of the class the failure belongs to: the class directory cannot
say, because every invocation writes under it. The marker is checked against
the report it came with — it has to name a directory of THIS module and of
THIS class — and a marker that names nothing usable (a bundle that was not
uploaded, a directory of another class) is not a licence to guess either: the
failure has said where its bundle is, so every other directory is known to be
somebody else's, and nothing is attached.

**A failure names one bundle, and the reader attaches one.** The reader is
fail-closed: the marker is authoritative, and a marker that is present — even
an unusable one — never sends the reader back to the layout lookup, because
the fallback would answer a question the failure has already answered. Two
different markers in one stack trace are two different claims, and the reader
does not pick one of them and does not attach both: nothing is attached. The
marker also has to name a *bundle*, which is an attempt directory —
`<invocationId>/attempt-N` of the current layout or `attempt-N` of the layout
before #3431. The invocation directory holds several attempts, the class
directory holds the invocations, and a directory below an attempt is a part of
the bundle, not the bundle: none of them is a link.

**The fallback resolves only what is unambiguous.** A report without a marker
(an older run, or a suite that does not use this harness) can only be read by
the shape of the tree, and the shape is a proof only when it leaves no room
for a second reading. One invocation directory under the class directory is
that — there is nothing else it could be, and inside it the highest attempt
number is the last attempt of that run. Several invocation directories are
not: the age of a directory says which run wrote LAST, not which run the
failure came from, and two methods of one class that failed in the same run
are exactly that case. So with several candidates the reader says nothing. An
absent link is better than a wrong one — a report that points at the bundle
of another run is worse than a report that points at no bundle at all.

## Rationale

The attempt directory was the only piece of the diagnostics tree with more than
one owner, and the deletion made the collision destructive rather than merely
ambiguous. A UUID per invocation is the smallest thing that makes the path
unique: it costs one directory level, and it makes "two invocations of one class"
and "two attempts of one invocation" the same shape of question.

Deleting nothing is a consequence, not a goal: once the path is unique, the
bundle has no reason to delete it, and a bundle that deletes its own directory is
a bundle that can destroy a diagnostic of another attempt. The directory
preparation therefore happens inside the guarded collection — a filesystem error
there is a diagnostic failure, not the test's failure.

The classification table is the contract of the retry, and it lives in one place
because the two layers that used to exist disagreed about it in exactly the way
that hides: the extension retried the failures the harness was supposed to exclude,
and the retry of an interrupt left the next attempt running with the interrupt
flag set.

The copy of the failure is the same kind of accident: the diagnostics are
attached to the failure, and the machinery that carries the failure out of the
coroutine quietly drops the attachment. The report then shows a failure
without the evidence that explains it, and the reader is left with a bundle
directory and no reason to look at it. Keeping the original is the smallest
repair: the harness already holds the failure it raised.

Removing the extension is the honest repair. "Repair" in the sense of "make the
re-proceed work" is impossible — JUnit forbids it — and "repair" in the sense of
"replace it with a test template" adds a second retry layer to a harness that
already has one, with its own idea of what a failure is. The extension also had a
second defect that no repair of the retry would fix: it ended a failing test with
the framework's complaint, so the report showed the framework instead of the
test.

## Consequences

- The bundle path has one more level. Every consumer of
  `desktopApp/build/diagnostics/**` reads it — the CI upload glob is
  path-agnostic, and the skill, `docs/architecture/tests.md` and the Allure
  attachments follow the path. Two reporters read the tree by shape rather than
  by name: `scripts/test-evidence.py` (the link from a failing testcase to its
  bundle) and `scripts/step-duration-report.py` (the step-duration profile) now
  read the attempt directory under the invocation directory as well as the
  older layout, so a report of an earlier run still resolves.
- `FailureBundleCollector` is a parameter of `runDesktopAppTest`: the policy
  tests need to observe that the collector was **not called at all**, and a file
  that did not appear proves less than a collector that never ran.
- The retry policy is testable only where the throwable can be produced inside
  the harness, so the policy test runs its cases through a real JUnit Platform
  run (`DesktopRetryPolicyTest`, `RetryCases`).
- A fatal error is no longer retried, so a test that provokes one now fails on
  the first attempt. That is the point: retrying it re-ran the operation that
  caused it.
- The interrupt flag is cleared before the bundle work and re-asserted after the
  framework's teardown, so the flag a test observes when the failure reaches it
  is the one the failure carries — not one the diagnostics left behind, and not
  one that broke the teardown on the way out.
- The failure that reaches JUnit is the failure the test raised, with its
  suppressed exceptions intact. The suppressed exceptions are the only place
  the artifacts, the steps and the semantics tree appear in a test report, so a
  failure that arrives without them is a failure the report cannot explain.
- The attempt directory carries an `.attempt-owner` file. It is the record of
  who owns the directory, and it is what lets a repeat access tell "mine" from
  "somebody else's".
- The reporter that links a failing testcase to its bundle
  (`scripts/test-evidence.py`) reads the link the failure itself carries: the
  bundle adds a suppressed exception `<diagnostics: …>` to the failure, Gradle
  prints suppressed exceptions into the stack trace of the report, and that
  path names the exact attempt directory. The class directory alone cannot do
  it — every invocation of one class writes under it, so two methods of one
  class that fail in the same run both resolved to the newest invocation, and
  the order of the testcases in the XML decided which of them got the right
  bundle. The marker is honoured only when it names a directory of the same
  module and of the same class, and a marker that names a bundle that is not
  here attaches nothing at all.
- The layout lookup remains as the fallback for a report that carries no
  marker (an older run, or a suite that does not use this harness), and it
  resolves only when the class directory holds exactly ONE candidate: one
  invocation directory, inside it the highest *attempt number*, or — in the
  layout before #3431 — one legacy attempt directory. Several invocation
  directories are ambiguous, and the reporter says nothing rather than point
  at the bundle of another run: the age of a directory is not a proof of
  belonging.

## Links

- #3431 — the attempt directory of its own
- #3432 — the bundle's error handling
- #3433 — one retry classification, and the broken JUnit extension
- #3430 — the frame clock after the capture
- `desktopApp/src/jvmTest/kotlin/com/singularity/todo/test/helpers/DiagnosticsDirs.kt`
- `desktopApp/src/jvmTest/kotlin/com/singularity/todo/test/helpers/FailureClassification.kt`
- `desktopApp/src/jvmTest/kotlin/com/singularity/todo/test/helpers/DesktopAppHarness.kt`
