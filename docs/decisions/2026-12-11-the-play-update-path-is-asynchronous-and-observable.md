---
title: "The Google Play update path is asynchronous, and the cooldown follows an offer that was made"
date: 2026-12-11
status: accepted
tags: [android, updates, play-core, coroutines, testing]
issue: "#3397"
---

# The Google Play update path is asynchronous, and the cooldown follows an offer that was made

## Context

The Google Play in-app update path read Play Core's `Task` synchronously.
`GooglePlayUpdateStore` called `appUpdateManager.appUpdateInfo.result` and
`startUpdateFlow(...).result` inside `runCatching { }.getOrNull()`, on the main
thread, from `Activity.onResume`.

`Task.result` blocks until the Task completes and throws when it has not. A Task
that had not answered yet and a Task that had failed both became `null`, and
`null` became "there is no update". So the two situations a user actually
reports — a check that is slow, and a check that fails — were indistinguishable
from a device with no update available, and nothing was logged.

The cooldown was recorded on the wrong result. The old constant was
`START_UPDATE_RESULT_AVAILABLE = 1`, and Play's flow answers with an Activity
result code: `RESULT_OK` (-1) when the user accepted the update,
`RESULT_CANCELED` (0) when they refused it, and
`ActivityResult.RESULT_IN_APP_UPDATE_FAILED` (1) when Play could not ask for
the confirmation and the flow failed. The comparison therefore matched the
one result that means *nothing was offered*, and did not match the
acceptance: the cooldown was started by the flow that showed nothing, and a
user who accepted an update was asked again on the next resume.

`RESULT_FIRST_USER` is not one of Play's results: it is
`android.app.Activity.RESULT_FIRST_USER` (3), and it says that the user is
the first user of the device. Reading it as a Play result is what a comment
in the update path did, and a comment that explains an API wrongly is a
comment the next reader believes.

A flexible update downloads in the background while the app runs. Nothing in
the code asked Play to complete that download, so an update that had finished
downloading waited for the next cold start, if it was ever noticed at all.

The Activity that hosts the update dialog was read before the check of the
update and was still held when the check answered. The check suspends, and an
Activity that is held across a suspension cannot be destroyed: the weak
reference the host keeps bought nothing for the window that mattered, and a
rotation in the middle of the check ended with the flow offered on an Activity
that was already gone.

None of this was covered by a test: the whole path sat in `androidApp`, which
had no JVM unit-test source set, and its logic was mixed with the Activity and
the Play Core types that cannot be constructed outside Play Core.

## Idea

- Make the difference between "Play has not answered yet" and "Play says
  there is no update" representable: a suspending call behind a port, and a
  state type that carries the three facts the app acts on.
- Record the cooldown when an offer was **made** — the dialog was shown, or
  the page was opened. A refusal is a dialog the user saw; a flow that never
  started is nothing at all.
- Complete a downloaded update before anything else asks the store anything:
  it is the end of an offer the user already accepted, not a new one.
- Take the Activity that hosts the offer *after* Play has answered, and offer
  the flow only to one that is still alive.
- Put the decision in a JVM test source set, so the gate's logic is checkable
  without a device and without Play Core's types.

## Decision

The update path is asynchronous end to end, and the pieces Play Core answers
about are behind ports that a test can fake.

- `PlayUpdateClient` asks Play about the update and suspends until it answers.
  A failed query throws: a failed query is not an answer of "no update", and
  the caller has to be able to tell the two apart. The state it returns is
  `PlayUpdateState` — three booleans — not Play Core's `AppUpdateInfo`, which
  cannot be built outside Play Core.
- `PlayUpdateHost` is the Activity that can host the update dialog. It answers
  whether it is still alive, and it starts the flow. The Activity is held
  weakly, so a check that is still in flight cannot keep a destroyed Activity
  alive. The weak reference covers the window *before* the flow starts — the
  gate's check and the wait for Play's answer about the update. From the
  moment `startUpdateFlow` runs, the local reference holds the Activity for
  as long as Play's dialog is on screen, and Play's own Activity outlives the
  call anyway.
- `Task.await()` replaces `Task.result`. Play's KTX artifact does expose a
  public `runTask`, but it is shaped around a callback rather than a plain
  suspension, and the manager's own call (`requestAppUpdateInfo`) is already
  suspending in that artifact. The
  general `Task` adapter is the separate `kotlinx-coroutines-play-services`
  artifact, whose `await()` is the plain suspension the ports need.
- The gate launches the check in an injected scope on the main thread — Play
  requires the flow to be started from there — and the caller is never blocked.
  The scope is bound once, in the Koin module, which is the composition point
  where the dispatcher is chosen; the gate itself receives the scope and names
  no dispatcher.
- That scope is bound **under a qualifier**. `platformModule()` already binds
  an unqualified `CoroutineScope` — the background scope of the notifier and
  the pomodoro timer — and Koin allows an override by default, silently: a
  second unqualified binding of the same type replaces the first, and the
  platform's background work would move to the main thread. Two scopes, two
  meanings, two names.
- The update path's bindings live in `update/UpdateDiModule.kt`, and every
  port is bound **as the port** (`single<PlayUpdateClient>`,
  `single<UpdateStorePort>`, `single<DirectUrlStore>`, `single<UpdateCooldown>`)
  as well as by its concrete class. The gate asks for ports; a binding that
  registered only the class leaves the port unresolvable, and the failure is a
  `NoDefinitionFoundException` at the first resume, on the user's device.
- The cooldown is recorded **when an offer was made**: the Play dialog was
  shown (`Activity.RESULT_OK` or `Activity.RESULT_CANCELED`), or the browser
  was opened. A check that found nothing, a check that failed, and a flow that
  never got as far as a dialog all leave the cooldown alone. The comparison is
  against `Activity.RESULT_OK` and `Activity.RESULT_CANCELED` explicitly, and
  the flow's answer is a three-valued `PlayUpdateFlowResult` — accepted,
  declined, failed — so that "the user refused it" and "the flow never
  started" are not the same fact.
- The cooldown is written **at the moment the offer is made**, not when the
  check that led to it returns. The writing happens inside the offer, where
  the dialog is put in front of the user — not in the caller, which only
  learns about it when the whole flow returns.
- **One offer at a time, and one offer per session.** Two guards, both in the
  gate:
  - an offer that is in flight is not joined by a second one. Play's dialog is
    its own Activity, and this app's Activity resumes the moment the dialog
    is dismissed — which is *before* Play has answered with the user's
    choice. The resume asks for an update again, and the cooldown that the
    first offer will record is not there yet to keep the second dialog away.
  - an offer that was made in this session is not made again in this session.
    The cooldown counts days; this counts the session.
  The priority that skips the cooldown does not override either guard. It says
  "do not wait seven days", not "ask the user who has just closed the dialog
  again". The gate is a singleton, so the session is the process.
- A failed check is reported, logged and retried on the next resume. It is
  not cached as an answer.
- **The failed check reaches crash-reporting in every build, once per
  process.** The report does not depend on the channel the build uses: the
  level of the log line does, and in the shipped build — the sideload one,
  which the package manager says was not installed by Play — that level is the
  debug one. A failure that only ever
  reaches a debug line is a failure nobody fixes. Once per process, because
  the check is retried on every resume and the sideload build's check fails on
  every single one of them: one report says that the check does not answer,
  and a report per resume is the noise that hides the failures that matter.
  The issue key is a fixed literal — `update.play_check_failed` — because the
  key is transmitted off-device and the stack trace is what tells two
  failures apart.
- **The level of that log line is chosen by whether Play could have answered,
  not by what the configuration names.** Play could have answered when this
  is a build that Play installed — a fact about the build, and the package
  manager is what knows it: `InstallSourcePort` asks it, and
  `PackageInstallSource` answers with the installing package. Neither the
  configuration nor the sideload fallback URL is that fact: the configuration
  names the channel a *new* offer goes to, and it says nothing about what
  can be read from Play; the URL says what this build does when Play has
  nothing to offer, and a build can carry a fallback URL and have been
  installed by Play all the same. So the URL only says what the build does
  when Play has nothing to offer, and the install source says who put it
  there. A failure that nobody was going to answer is a debug line, not a
  warning on every resume: the sideload channel's check fails on every single
  resume, and a warning with a stack trace on every resume is noise that
  hides the failures that matter. The branch is reachable in the build that
  ships: the package manager answers the question in every build, whatever
  the configuration says and whatever fallback URL the build carries.
- A flexible update that finished downloading is completed through Play's
  `completeUpdate()`. The completion happens **before** the priority
  and the cooldown are read: a finished download is the end of an offer the
  user already accepted, so the priority — which governs new offers — does not
  apply to it, and the call returns afterwards instead of putting a second
  dialog in front of the user. The state that says "the download finished" is
  the same Play state the offer is read from, so a build that Play did not
  install — where Play reports no update at all — completes nothing. The
  completion does **not** depend on the configured store type: the store type
  says where a *new* offer goes, and it says nothing about whether the offer
  the user already accepted can be finished. A remote config that switches a
  Play build to another channel must not leave a downloaded update
  uninstallable. The install-state listener is registered **once**, in the
  client's `init`, because registering it per resume grows the manager's
  listener list on every foreground; the resume path covers the case where
  the app was not running when the download finished.
- The install-state listener is not a coroutine and does not become one: Play
  calls it on the main thread, and the completion is started from there
  directly.
- **The completion of a downloaded update is started once, and it is one Play
  Task.** The install-state listener and the resume path are the same offer —
  Play calls the listener with the current state as soon as it is registered,
  so the completion starts there, and the resume path finds the same finished
  download. The two paths therefore start the *same* completion: one
  `completeUpdate()` Task, one registered callback, and one answer. Two Tasks
  would be two install prompts for one download.

  The claim on the completion is given back when the completion did not
  happen: one that failed, and one that Play refused to start — the second
  is a synchronous throw before Play answered, and it is the case a flag that
  is only cleared by the Task's answer never clears. A completion that did
  not happen and keeps the claim strands the download for the life of the
  process: the user could never install the update they had already accepted.

  The claim is **not** given back when the coroutine that waits for the
  answer is cancelled. A cancelled wait is not a cancelled completion: a plain
  `Task.await()` does not cancel the Task it waits for, and the callback that
  was registered with the Task still holds its outcome. The answer — and with
  it the claim — belongs to the operation, not to whoever happened to be
  waiting for it. The wait is on the completion's own answer rather than on
  the Task, which is what makes that separation possible.

  The claim is cleared when the download is gone, which means the update was
  installed: the next download is a different one, and it may be completed on
  its own terms.

  **A cancelled Play Task is a completion that did not happen.** Play reports
  the cancellation in the Task itself and answers `null` for the Task's
  exception — the same answer a succeeded Task gives. An answer that reads
  only the exception would read a cancelled completion as a completion that
  happened, and the claim would never be given back: the update the user had
  already downloaded could not be installed for the life of the process. The
  three answers are read apart — succeeded, failed, cancelled — and the
  cancellation is reported as the failure it is. It is not the cancellation of
  a coroutine: the Play operation is over, and the answer is that it did not
  happen.
- **The Play Core operations the client needs are behind a narrow port.**
  `PlayCoreOperations` is the three things the app asks Play for — the update
  state, the completion of a download, and the callback that says the
  download finished. Play Core's own types (`AppUpdateInfo`, `Task`) cannot be
  built outside Play Core, and an interface over the three operations can be
  driven in a JVM test — so the rule that decides *whether* the install
  prompt is offered is checkable without a device. The mapping from
  `AppUpdateInfo` onto the three booleans stays in `PlayCoreOperationsImpl`,
  where Play Core's types live.
- **The Activity that hosts the flow is taken after Play has answered.**
  The check of the update suspends. The Activity that was read before the
  suspension was still held when Play answered — and an Activity that is held
  across a suspension is an Activity that cannot be destroyed: a rotation in
  the middle of the check ended with the flow offered on an Activity that was
  already gone. The Activity is therefore read from the weak reference
  *after* the answer, and its `isFinishing` and `isDestroyed` are read again
  there: a dead Activity is not offered the flow, and the offer is not a
  failure that the user saw — nothing was shown.

  The Play operations the host needs are behind a port of their own,
  `PlayUpdateFlowOperations`: the check, and the start of the flow. The
  Activity is an argument of the second and of nothing else, so the shape of
  the port makes it impossible to hold a strong reference to an Activity
  across the check — the defect cannot be written back into the host without
  changing the port. `PlayUpdateFlowOperationsImpl` keeps the update the
  check found, so that the flow offers the very update that was checked:
  asking Play a second time could answer with a different update — or with
  none.
- `androidApp` gains a JVM unit-test source set. The gate's decision —
  priority, cooldown, retry after a failed check, the lifetime of the Activity
  that hosts the offer, as the gate sees it — is logic, and it is exercised on
  the JVM with fakes. The Activity's own lifetime is covered too: the host
  reads `isFinishing` and `isDestroyed`, and a fake of the framework's
  Activity answers them, so the rule that a dead Activity is not offered the
  flow is executed — an Activity that dies while the check is in flight ends
  the offer as a failure and never starts the flow. What the JVM suite does
  **not** cover is Play Core's own types: `PlayCoreOperationsImpl`'s
  mapping of Play Core's `AppUpdateInfo` onto the three booleans needs
  Play Core's types. The client's own decision — whether the completion is
  started, and whether a failed one — or one Play refused to start — is
  tried again — is behind the operations port, and it is executed. The
  DI-graph test resolves the
  real client, so the wiring is checked; the mapping of Play Core's
  `AppUpdateInfo` inside it is not — that mapping needs Play Core's types.
  The mapping of Play's Task onto the failure the client acts on is covered:
  it is a function over the Task's own three answers, and Play's own Task
  factories build them.
  The module's `useJUnitPlatform` block applies the same tag filter as every
  other module, so `fast` and `slow` mean the same thing here.
- The update module's DI graph is resolved by a test, because the compiler
  cannot check it. The Android graph is assembled from a runtime-computed
  module list, so `koin-compiler-plugin` reports it as unverifiable (KOIN-W003)
  and checks nothing inside it — a missing binding is a crash on the device,
  not a failed build.

The store-selection behaviour decided in
`docs/decisions/2026-12-06-supported-update-channels.md` is unchanged: a
sideloaded build whose `GOOGLE_PLAY` check finds nothing still falls back to
the GitHub Releases page. What changed is that the fallback is a decision made
from a *known* state, not from a `Task` that had not answered.

## Rationale

The defect class is "an unanswered question read as a negative answer". Every
part of the fix follows from making the difference representable: a suspended
call, a state type that carries the three facts the app acts on, and an
interface for the Activity so the gate's logic does not need one.

Recording the cooldown when an offer was **made** — the dialog was shown —
rather than on an accepted one is the behaviour the seven-day cooldown is
for. A user who refused the dialog has seen the update, and the previous
semantics asked again on the next eligible resume, which is a re-prompt loop
on every foreground. The old constant made it worse: it compared against the
error result, so a failed flow started the cooldown and a successful offer did
not.

Seven days is not the only distance between two dialogs. The dialog the user
has just closed is the closest one there is, and the seven-day cooldown does
not protect it: the priority that skips the cooldown asks again on the next
resume, and the resume comes right after the dialog is dismissed. Two guards
close that: one offer at a time, and one offer per session. They are what the
promise "asking again on the next resume is the re-prompt loop the cooldown
exists to prevent" needs in order to hold for the priority that skips the
cooldown as well — and the promise is in the ADR, so the code has to keep it.

The log level of a failed check follows the same reasoning: the question that
failed was one nobody was going to answer. A build that Play did not install
has no Play state, and its check fails on every resume; a warning with a stack
trace on every resume is the noise that hides a failure worth reading. The
criterion is what Play could have answered — this is a build Play installed —
and not what the configuration says, because the configuration says where a
*new* offer goes, not what can be read from Play. The fallback URL is not that
fact either: it says what the build does when Play has nothing to offer, and
a build can carry one and have been installed by Play all the same.

The report does not follow that reasoning, because the report is not a log
line. The criterion above picks a *level*, and the level of the shipped
build's failed check is the debug one — the shipped build is the sideload one,
and the package manager says that nobody from Play put it there. A rule that
leaves the shipped build's failure in a debug line is a rule that hides it:
the build that ships is the build nobody looks at. So the failure is reported
to crash-reporting whatever the channel is, once per process — once, because
the check is retried on every resume and the report is grouped under one
issue key, and a report per resume is the same noise the level rule avoids.

Completing a downloaded update before the priority is read follows from what
the download is. The user accepted that update already; the priority governs
whether to *start* offering, and the completion is the end of one that was
started. Gating it on the priority left a downloaded update uninstalled for
as long as the priority was low, and let a new offer compete with the install
prompt for the same attention.

Registering the install-state listener once, in the client's constructor, is
what keeps the listener count constant. A per-resume registration is a leak
that looks like nothing until the manager's listener list is long enough to
matter.

One completion for one download follows from what the two paths are. Play
calls the listener with the current state as soon as it is registered, so the
listener and the resume path describe the same download, and two Play Tasks
would be two install prompts for it. One Task and one registered callback
also fix the two ways the claim could be lost: a Task that fails and a start
that Play refuses — a synchronous throw before any Task exists — are both
completions that did not happen, and both must give the claim back. A claim
that is only given back by the Task's answer is never given back by the
second.

The claim is not given back by a cancelled wait, because a cancelled wait is
not a cancelled completion. `Task.await()` does not cancel the Task it waits
for, so the operation goes on after the waiter is gone, and the callback
that was registered with it is the only thing that still holds its outcome.
Releasing the claim there would put a second install prompt in front of a
user who is already looking at one — and holding it there would strand a
download whose completion failed after the waiter left. So the answer, not
the waiter, decides.

A cancelled Play Task is read apart for the same reason. Play's Task carries
the cancellation in the Task and answers `null` for its exception, so the
exception alone cannot tell a cancelled completion from a succeeded one — and
the two mean opposite things: one is the end of the offer, the other is an
offer that did not happen. Reading them apart is what keeps the promise that a
completion that did not happen can be tried again.

The JVM source set is what makes any of this checkable. The alternative —
instrumented tests on a device — would not have covered the pending-Task case
at all, because the defect is a timing defect.

Taking the Activity after the answer is the same kind of care, applied to the
Activity instead of the Task. The weak reference was already there, and it
was already the right idea: a check that is in flight must not keep a
destroyed Activity alive. But the reference was read *before* the check, and
the check suspends — so the weak reference bought nothing for the window that
mattered. The reference is now read after the answer, where the Activity can
still be gone, and the port that asks Play about the update does not take an
Activity at all, so the mistake cannot be written back into the host: the
Activity is an argument of the start of the flow, and of nothing else.

The qualified scope and the port bindings are not decoration. Koin resolves by
exact type, so a `single<CoroutineScope>` in the app's module *replaces* the
platform module's background scope rather than coexisting with it, and the
platform's background work would silently move to the main thread. And a graph
that no compiler checks is a graph that is only checked by the device that runs
it first — which is why the graph has a test of its own.

## Consequences

- `androidApp` now has a `src/test/` source set, a `:androidApp:test` task, and
  the same JUnit tag filter as the other modules. The task is named in the CI
  test invocation and in the coverage report's list.
- `androidApp` depends on `kotlinx-coroutines-play-services` (the `Task`
  adapter) and on `kotlinx-coroutines-android` (the main dispatcher the scope
  uses).
- `UpdateStorePort.offerUpdate` is a suspend function and no longer takes an
  `Activity`: the store offers, the host hosts, and neither needs the other.
  `DirectUrlUpdateStore` implements the narrower `DirectUrlStore` interface —
  it opens a URL and knows nothing about availability.
- The gate's `AppUpdateGate` constructor takes the collaborators as named
  parameters. The Koin module binds the Play client, the scope, the cooldown
  and the stores as separate singles.
- The gate takes a `CrashReportingPort` as one of those collaborators, and a
  failed Play check is reported through it under the fixed issue key
  `update.play_check_failed`. The binding is the one the platform module
  already provides — the free build's rolling file log, the pro build's
  vendor buffer — so the report reaches the same place every other handled
  failure reaches.
- The update module moved out of `SingularityApp.kt` into
  `update/UpdateDiModule.kt`, so that the module can be resolved by a test
  without starting the application. `SingularityApp` now only wires it.
- The DI-graph test replaces Play's own manager with a fake, because the real
  one reads the package manager while it is constructed and a JVM unit test has
  no answer for that. The client under it is the real one, so the chain the app
  runs — port, client, manager — is the one the test resolves.
- The cooldown now means "an offer was made". A device that was offered an
  update and refused it waits out the cooldown before it is asked again, and a
  device whose flow failed to start is asked again on the next eligible
  resume. Users on a metered connection see the dialog once per cooldown
  period rather than once per resume.
- The Play path asks for the update state on every resume. It is a local IPC
  to Play Core, not a network call, and the completion of a downloaded update
  needs it — the state that says "the download finished" is the same state.
  The question is asked whatever channel the configuration names, because the
  completion cannot depend on the channel; a build that is not distributed
  through Play has no answer to it, and that failure is a debug line rather
  than a warning on every resume. The warning is for the case where Play was
  the channel that could have answered and did not.
- `InstallSourcePort` is a new port in the update path, bound to
  `PackageInstallSource`. The gate asks the package manager who installed the
  build when a Play check fails. The sideload fallback URL no longer stands in
  for that fact: it says what the build does when Play has nothing to offer,
  and the two answers can differ — a Play-installed build can carry a
  fallback URL all the same.
- The failure the completion carries is read from Play's Task by one small
  function, `Task.completionFailure()`, and the three Play answers are read
  apart: succeeded, failed, cancelled. A cancelled Task is a failure — the
  completion did not happen, and the claim is given back — and it is not a
  cancelled coroutine: the Play operation is over.
- `PlayCoreOperations` is a new, internal port between the update client and
  Play Core. The client speaks in terms of `PlayUpdateState` and of the three
  operations it needs, and the Play Core types stay in the implementation.
  The JVM suite drives the client through it, so the rule that starts the
  install prompt once — and starts it again after a completion that failed or
  that Play refused to start — is checked without a device.
- `PlayUpdateFlowOperations` is a second, internal port, between the Activity
  host and Play Core. It carries the check and the start of the flow, and the
  Activity is an argument of the second only. The host reads the Activity
  from its weak reference after the check has answered and refuses a
  finishing or destroyed one, so a rotation in the middle of a check does not
  end with the flow offered on an Activity that is already gone.
- An offer is made at most once per session. A user who is asked on every
  foreground is asked again after closing the dialog, which the cooldown was
  supposed to prevent; now the priority that skips the cooldown does not
  re-open it either. The next session asks again.
- The install prompt for a downloaded update appears once. Play's install-state
  listener and the resume path describe the same download, and the prompt is
  not put in front of the user a second time on the next foreground. The
  completion is one Play Task with one registered callback: a completion that
  failed or that Play refused to start is tried again on the next resume, and
  a completion that is still running when the coroutine that waited for it is
  cancelled keeps running — the callback that was registered with it still
  holds its outcome, and the prompt is not offered a second time because the
  waiter left.
- `RuStoreUpdateStore`'s browser fallback catches `ActivityNotFoundException`
  and only that, like `DirectUrlUpdateStore` next to it. A `SecurityException`
  is not a missing browser, and a log that says it is sends the reader of the
  log looking in the wrong place.
- `androidApp:test` now has a floor in `config/docs/test-runs-baseline.txt` and
  `failOnNoDiscoveredTests = true`, so a green task means the suite ran rather
  than that it was found and found empty.
- The gate's tests run on a scheduler of their own, and the classes that touch
  the main dispatcher are serialized under a resource lock. `runTest` without
  a context takes the scheduler of the mocked `Dispatchers.Main` — and the
  DI-graph test mocks it for the whole class. JUnit runs the two classes at
  the same time, so the gate's background work landed in the *other* test's
  queue: the other thread could take the event and run it while this thread
  asserted, and the assertion then saw an offer that had not happened yet.
  The failure is intermittent and it reads like a broken gate — the CI run of
  2026-12-11 failed exactly that way, with nothing thrown.

## Links

- Issue #3397
- `docs/decisions/2026-12-06-supported-update-channels.md`
- `androidApp/src/main/kotlin/com/singularity/todo/update/`
- `androidApp/src/main/kotlin/com/singularity/todo/update/InstallSourcePort.kt`
- `androidApp/src/main/kotlin/com/singularity/todo/update/PlayCoreOperations.kt`
- `androidApp/src/main/kotlin/com/singularity/todo/update/PlayUpdateFlowOperations.kt`
- `androidApp/src/main/kotlin/com/singularity/todo/update/ActivityPlayUpdateHost.kt`
- `androidApp/src/test/kotlin/com/singularity/todo/update/AppUpdateGateTest.kt`
- `androidApp/src/test/kotlin/com/singularity/todo/update/PlayCoreUpdateClientTest.kt`
- `androidApp/src/test/kotlin/com/singularity/todo/update/PlayCoreOperationsTest.kt`
- `androidApp/src/test/kotlin/com/singularity/todo/update/ActivityPlayUpdateHostTest.kt`
- `androidApp/src/test/kotlin/com/singularity/todo/update/UpdateDiGraphTest.kt`
- `androidApp/src/main/kotlin/com/singularity/todo/update/UpdateDiModule.kt`
