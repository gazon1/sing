# Consuming the `:mvi` runtime

> The contract for a consumer of the MVI library: what the library publishes, how a scope is
> owned, what the event bus guarantees, and how to test a ViewModel that uses it.
>
> The **boundary** — what `:mvi` owns and what stays in the application — is
> `docs/architecture/mvi-library-boundary.md`. The decisions behind it are ADR
> `docs/decisions/2026-11-27-mvi-library-module-boundary.md` (what the module is) and
> `docs/decisions/2026-11-28-a-second-module-proves-the-mvi-library-boundary.md` (that the
> consumer fixture is the proof, and that nothing is published externally).
>
> Every claim in this document is checked by a build. The checks and the files that hold
> them are listed at the end.

## What the library is

`:mvi` is a Kotlin Multiplatform module with two targets — **JVM** and **Android** — that holds
the MVI runtime and nothing else:

```kotlin
interface MviIntent
interface MviEvent

interface MviDiagnostics { /* classify / report / log */ }
object NoOpMviDiagnostics : MviDiagnostics

data class MviFailure(val reportable: Throwable, val issueKey: String, val message: String)
enum class MviLogLevel { Debug, Warn }

abstract class MviViewModel<S, I : MviIntent, E : MviEvent>(
    initialState: S,
    diagnostics: MviDiagnostics = NoOpMviDiagnostics,
    scope: CoroutineScope,                 // required, no default, no factory
) : ViewModel() {
    val stateFlow: StateFlow<S>
    val state: StateFlow<S>
    val events: Flow<E>
    protected val currentState: S
    protected val vmScope: CoroutineScope
    protected fun updateState(transform: (S) -> S)
    protected fun setState(newState: S)
    protected suspend fun emit(event: E)
    protected fun tryEmit(event: E): Boolean
    protected fun catchTo(
        errorLabel: String,
        onError: suspend (String) -> Unit,
        onBeforeReport: suspend (Throwable) -> Unit = {},
        block: suspend () -> Result<*>,
    ): Job
    protected fun emitError(errorLabel: String, errorEvent: (String) -> E, block: suspend () -> Result<*>): Job
    abstract fun onIntent(intent: I)
    override fun onCleared()
}

class EventBus<E : MviEvent>(
    capacity: Int = Channel.BUFFERED,
    diagnostics: MviDiagnostics = NoOpMviDiagnostics,
) {
    val flow: Flow<E>
    val droppedAfterClose: Int
    suspend fun emit(event: E)
    fun tryEmit(event: E): Boolean
    fun close()
}

@JvmInline
value class IntentActions<I : MviIntent>(private val dispatch: (I) -> Unit) {
    operator fun invoke(intent: I)
}
```

That is the whole published surface. There is no scope factory, no closeable scope, no test
helper, no dispatcher policy, no logging adapter. The nine types above are the entire list, and a
build fails if a tenth appears.

What the build checks is the **top level** of that list: every public top-level declaration of
`:mvi` — in `commonMain` or in a platform root — has to be one of the nine types above. A new
public type fails the build, and the guide has to be updated with it.

A declaration is identified by its **kind and its fully qualified name** — the package it is
written in and the name it is declared under — and not by its simple name. Two public types that
share a simple name in different packages are two published types, so a new one cannot hide behind
an old one, and a public function or property is reported as the kind it is rather than as a type.
The one pair that *is* a single declaration is an `expect` and its `actual`: the same type written
once for the common source set and once for a platform one.

Two things that check does *not* reach, written down so no reader over-reads it:

- a public member declared **inside** one of the nine types is not seen by the scan. The members
  listed above are the written-down promise for those, and a change to them is a review matter,
  not a machine-checked one.
- the scan reads sources, not compiled metadata: it is a source-level check, not a Kotlin parser.
  Pinning the complete public API — every member of every type — would need compiler metadata
  rather than a regex that keeps growing. That is a deliberate limit of the check, not an
  oversight: `:mvi` is an internal module today, and the promise it makes is the one the check can
  keep.

The scan reads a declaration through what is written in front of it. An annotation is not a
declaration — `@JvmName("specialName") fun specialName()` declares `specialName` — and a modifier
on a line of its own still writes the visibility of the declaration below it: `internal` on one line
and `fun hidden()` on the next are one declaration written on two lines.

A line can hold more than one declaration. Kotlin allows `public val published = 1; public val
undocumented = 2`, and the second one is published exactly as the first is, so the scan reads every
declaration of a line rather than the first one it finds. What separates two declarations is a
semicolon *outside* a literal and outside a comment: a semicolon inside a string is part of the
string, and a keyword inside a comment is prose. Both are masked out before the line is read, so
neither invents a declaration nor hides one.

And the check **fails when it cannot read a line**. A top-level line that holds a declaration
keyword and that the scan cannot classify is a finding, not a silence: a check that skips what it
does not understand reports a surface smaller than the published one, and the promise it makes is
then false in the only direction that matters. A form the scan does not read yet is a red build
until the scan learns it — the price of a check whose whole job is to notice that the surface grew.

Everything else a consumer needs — its own state vocabulary, its own error classification, its own
scopes — belongs to the consumer. That is the point of the boundary: the library owns the *shape*
of the loop, the consumer owns the *content*.

## Dependency setup

A consumer depends on the library and its declared public dependencies, and on nothing else:

```kotlin
// build.gradle.kts
kotlin {
    jvm()
    android { /* … */ }

    sourceSets {
        commonMain.dependencies {
            api(project(":mvi"))
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test.junit5)
            implementation(libs.junit.jupiter)
            implementation(libs.kotlinx.coroutines.test)   // test-only, never production
        }
    }
}
```

`:mvi`'s own production graph is exactly seven coordinates, and the consumer's is the same seven
one project deeper:

```
org.jetbrains.kotlinx:kotlinx-coroutines-core
org.jetbrains.androidx.lifecycle:lifecycle-viewmodel
org.jetbrains.kotlinx:atomicfu              ← coroutines' own
org.jetbrains.kotlin:kotlin-stdlib
androidx.lifecycle:lifecycle-viewmodel      ← the android artifact behind the JB one
androidx.annotation:annotation
androidx.collection:collection
```

Two of them are declared, the rest is their transitive closure. `kotlinx-coroutines-core` and
`androidx-lifecycle-viewmodel` are `api`, because `StateFlow`, `Flow`, `Job`, `CoroutineScope` and
`ViewModel` all appear in the public signatures.

**Supported targets: JVM and Android.** The fixture's own suite runs on both targets. The
published-surface scan reads the sources rather than the behaviour, so it runs on the JVM only —
one target is enough to say something true about the tree. It reads **every production source set**
of the library — `commonMain` and the platform roots alike — because a public type written in
`jvmMain` or `androidMain` is published to exactly the consumers a `commonMain` type is. There is
no iOS target, and no native target — the library's `expect`/`actual` seam is a single
`platformModule()`, which this module does not use.

KGP ABI validation complements this scan for the JVM and Android targets:
`:mvi:checkKotlinAbi` compares `mvi/api/jvm/mvi.api` and
`mvi/api/android/mvi.api` and catches public member/signature changes
that the top-level source scan does not model. It does not replace the
cross-source-set top-level inventory, fixture import checks, or dependency
boundary checks. The comparison and decision are in
`docs/decisions/2026-11-30-mvi-jvm-abi-dump-complements-source-scan.md`.

## A consumer ViewModel, end to end

Nothing below comes from the application. The counter's state, intent, event and diagnostics are
the consumer's own; the base class is the only thing borrowed.

```kotlin
package com.example.counter

import com.singularity.todo.core.ui.IntentActions
import com.singularity.todo.core.ui.MviDiagnostics
import com.singularity.todo.core.ui.MviEvent
import com.singularity.todo.core.ui.MviIntent
import com.singularity.todo.core.ui.MviViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

sealed interface CounterState {
    data object Idle : CounterState
    data class Counting(val value: Int) : CounterState
}

sealed interface CounterIntent : MviIntent {
    data object Increment : CounterIntent
    data object Fail : CounterIntent
}

sealed interface CounterEvent : MviEvent {
    data class Announced(val value: Int) : CounterEvent
    data class ShowError(val message: String) : CounterEvent
}

class CounterViewModel(
    diagnostics: MviDiagnostics,
    scope: CoroutineScope,
) : MviViewModel<CounterState, CounterIntent, CounterEvent>(
        initialState = CounterState.Idle,
        diagnostics = diagnostics,
        scope = scope,
    ) {
    val actions: IntentActions<CounterIntent> = IntentActions { intent -> onIntent(intent) }

    override fun onIntent(intent: CounterIntent) {
        when (intent) {
            CounterIntent.Increment ->
                vmScope.launch {
                    val next = (currentState as? CounterState.Counting)?.value?.plus(1) ?: 1
                    updateState { CounterState.Counting(next) }
                    emit(CounterEvent.Announced(next))
                }
            CounterIntent.Fail ->
                emitError("counter failed", CounterEvent::ShowError) {
                    Result.failure<Unit>(IllegalStateException("the counter refused to count"))
                }
        }
    }
}
```

Four things are worth noticing.

**The state is written only through the base class.** `updateState` (CAS) and `setState`
(direct replacement) are the only writers, and both are `final`. The backing `MutableStateFlow` is
private, so a subclass cannot write state behind the base class's back — and a caller cannot
either: `stateFlow` and `state` are read-only `StateFlow`s.

**The scope is the last constructor parameter and it is required.** The base class has no business
choosing a dispatcher or a failure destination, so it does not offer a default. See
[Scope ownership](#scope-ownership) below.

**`diagnostics` is a seam, not a requirement.** The default is `NoOpMviDiagnostics`: it classifies
generically (the throwable, grouped by the call-site label, saying the throwable's own message) and
reports nothing. A consumer that handles real errors supplies its own implementation. That is where
the consumer's knowledge goes — what to report, how to group it, and what the user is told:

```kotlin
class MyDiagnostics(private val reporter: MyReporter) : MviDiagnostics {
    override fun classify(error: Throwable, errorLabel: String) =
        MviFailure(reportable = error, issueKey = errorLabel, message = error.message ?: errorLabel)

    override fun report(error: Throwable, issueKey: String) = reporter.report(error, issueKey)

    override fun log(level: MviLogLevel, message: String) = Unit
}
```

**The error funnel is the library's; the knowledge is the consumer's.** `emitError` classifies the
failure through `diagnostics`, reports it, and turns the classified message into a one-shot event.
In the example above, that is the `Fail` branch:

```kotlin
CounterIntent.Fail ->
    emitError("counter failed", CounterEvent::ShowError) {
        Result.failure<Unit>(IllegalStateException("the counter refused to count"))
    }
```

`catchTo` is the primitive underneath: `emitError` is the common case where a failure becomes an
event. Its `onError` is `suspend`, so a caller can `emit` straight from it.

What the runtime guarantees when the diagnostics implementation misbehaves:

| Step | If it throws |
|---|---|
| `classify` | Guarded. The runtime falls back to the generic classification, so the user still sees a message. |
| `report` | Best-effort. The reporter's exception is dropped; the message still reaches the screen. |
| `log` | Best-effort, and silent by default. |

So a broken diagnostics adapter degrades the *diagnosis*, never the *error handling*. A consumer
that wants to know its adapter is broken should assert it in its own tests — the runtime will not
raise it, because raising it would defeat the guard.

`CancellationException` is never absorbed: a cancelled coroutine propagates.

## Scope ownership

This is the part of the contract a consumer can most easily get wrong, so it is stated precisely.

**The scope's `Job` belongs to one ViewModel instance.** The caller creates it for this one
ViewModel; the ViewModel cancels that `Job` at teardown and does nothing else.

"Owned" is about *who cancels what*, and it is narrower than "nobody else may cancel it":

- one independently owned child `Job` per ViewModel instance;
- the ViewModel cancels that child `Job` at teardown, and nothing else;
- **a parent may cancel the child** — cancelling a parent cancels its children, which is
  ordinary structured concurrency, not a violation of this contract;
- the ViewModel must not be handed a `Job` shared with an unrelated ViewModel, because its
  teardown would cancel that other ViewModel's work.

**The scope must carry a `Job`.** `MviViewModel` checks this at construction and fails loudly:

```
MviViewModel requires a CoroutineScope whose context carries a Job — a scope without one cannot be
cancelled at teardown, and every coroutine launched on it would outlive the ViewModel.
```

A missing `Job` is a construction error rather than a silent leak: teardown would have nothing to
cancel.

**A child scope must be parented explicitly.** This is the trap:

```kotlin
val shared = CoroutineScope(SupervisorJob())     // independent — not a child of anything
val first = FirstViewModel(scope = shared)       // constructing these is legal
val second = SecondViewModel(scope = shared)     // clearing `first` cancels `second`'s work
```

Two ViewModels handed the same scope look identical from inside the library, and clearing one
cancels the other's work. No heuristic can tell that apart from a correct parent/child pair, so
this is a **contract on the caller, not a validation**: create one scope per ViewModel instance.

For a scope that has to be tied to a parent, the parent is an argument — `SupervisorJob(parent)`
*is* a child, while `context + SupervisorJob()` *replaces* the context's `Job` with an independent
one and is not a child scope at all.

A child is also cancellable *by* its parent: cancelling the parent cancels the child, and the
ViewModel's work stops with it. That is what parenting buys, not an exception to the contract.

**Teardown.** The base class registers `addCloseable { ownedJob.cancel() }` in its initializer, so
clearing the ViewModel cancels the scope's `Job` and nothing else. A caller-supplied child `Job`
keeps the parent's other work intact.

**There is no library scope factory, and that is deliberate.** A library that owns scope creation
owns the dispatcher's choice and the failure destination as well — two decisions that belong to the
application. The composition root builds the scopes; the library consumes them.

## The event bus: single-consumer, backpressured, gracefully closed

`EventBus` is a `Channel` under the hood. It is **not** a broadcast bus, and this is the property
most likely to be got wrong.

**One consumer.** The bus has exactly one consumer: two collectors of `flow` *split* the events —
each event goes to one of them, never to both. A screen that collects the same bus twice races for
every event. If several consumers need the same event, the consumer owns a `SharedFlow` for that
purpose and the bus is not the right tool.

**No loss; backpressure instead.** `emit` suspends while the buffer is full rather than dropping,
so a live consumer misses nothing — the sender waits. The default capacity is `Channel.BUFFERED`
(the kotlinx default of 64).

**`tryEmit` never blocks.** It returns `false` when the event could not be handed over right now
or the bus is closed, and `true` otherwise. A refusal is real loss, so the first one per bus is
logged at `MviLogLevel.Warn` — every call site ignores the returned flag, so the log is the only
record that it happened.

**Close is graceful, not a cut.** After `close()` the events already in the buffer are still
delivered, and the collecting flow completes once they are drained. A *new* `emit` after the close
is discarded, counted in `droppedAfterClose`, and never reported as a crash — a discard is a
lifecycle race, not a defect. A `CancellationException` is never counted as a discard.

`close()` and `cancel()` are opposites here, and the difference is the whole guarantee: cancelling
a channel fails a suspended send with `CancellationException`; closing it does not. The bus only
ever closes.

## Testing a consumer ViewModel

`kotlinx-coroutines-test` is a **test-only** dependency. The library publishes no test helper of
its own — no `testScope()`, no fixture, no scheduler wrapper — and the consumer writes the three
lines it needs.

The shape that matters:

```kotlin
@Test
fun `the state moved`() = runTest {
    val parent = checkNotNull(coroutineContext[Job])          // runTest always provides one
    val vmJob = SupervisorJob(parent)                          // an explicit child
    val vmScope = CoroutineScope(coroutineContext + vmJob)     // …not `+ SupervisorJob()`

    val vm = CounterViewModel(RecordingDiagnostics(), vmScope)

    try {
        vm.actions(CounterIntent.Increment)
        advanceUntilIdle()

        assertEquals(CounterState.Counting(1), vm.stateFlow.value)
    } finally {
        // The teardown the screen drives — and it cancels `vmJob`, so the test body
        // does not leave a running child behind.
        ViewModelStore().apply {
            put("counter", vm)
            clear()
        }
    }
}
```

Three rules this shape encodes:

1. **The `Job` is an explicit child of the test's.** `SupervisorJob(parent)` — an unparented
   `SupervisorJob()` is not a child at all, and `scope.coroutineContext + Job()` *replaces* the
   context's `Job` rather than adding one. Neither is a child scope.
2. **Closing the ViewModel cancels the child, not the parent.** The test scope stays alive and
   keeps running work afterwards. This is the property that makes a ViewModel teardown testable at
   all, and it is what the library's contract exists to provide.
3. **The scope is cleared the way a screen clears it.** `ViewModelStore.clear()` runs the
   ViewModel's clear, which runs the closeable the base registered. `ViewModel.clear()` is
   internal in the lifecycle library, so the store is the public way in.

There is no `testScope()` in the library, and this is the settled decision rather than an omission:
a library should not ship production API whose only justified callers are tests, `runTest` and
`TestScope` already provide the scheduler, and what a helper adds here is one child-`Job` wrapper
that a consumer can write in three lines. The application's own `testScope(...)` helper stays in
`:shared` where the rest of the application can use it; it is not exported.

## How the app uses the library

The application's own usage is documented here **without making app internals part of the public
API**. Two points matter for a consumer:

- The application supplies `AppMviDiagnostics`, an implementation of `MviDiagnostics` that maps the
  app's `AppError` vocabulary onto `MviFailure` — the original cause, the error code as the
  grouping key, and the user-facing message. That adapter lives in `:shared` and is an ordinary
  consumer of the same public API this guide describes. A consumer outside the application writes
  its own; the library names no app type.
- The application keeps `DraftMviViewModel`, its draft protocol and the app's scope infrastructure
  in `:shared`. ADR `docs/decisions/2026-11-28-draft-mvi-stays-app-owned.md` records why that
  protocol is not part of the library; a consumer who wants the same mechanics must write them for
  its own domain.

Nothing in the application's error vocabulary, persistence, DI, navigation or feature code is part
of the contract. A consumer that finds itself wanting `AppError`, `CrashReportingPort`,
`reportingScope`, `createBackgroundScope` or `AutoCloseableCoroutineScope` is reaching past the
library, and the answer is that it needs its own version of that concept.

## What is checked, and by what

| Property | Check | Where |
|---|---|---|
| The published **top-level** declarations are exactly the nine types above | Source scan of every production source set of `:mvi` — `commonMain` and the platform roots alike. A declaration is identified by its kind and its fully qualified name, so a type that shares a simple name with a published one is still a new published type. A member inside a type is outside the scan's reach, and a top-level line the scan cannot read fails the check | `mvi-consumer/src/jvmTest/…/ConsumerApiVisibilityTest.kt` |
| The JVM public ABI members/signatures stay intentional | KGP ABI dumps compared against `mvi/api/jvm/mvi.api` and `mvi/api/android/mvi.api`. Covers target public members more strongly than the source scan; does not replace top-level cross-source-set inventory, fixture imports, or dependency boundaries. Update intentional changes with `:mvi:updateKotlinAbi` | `:mvi:checkKotlinAbi` |
| The base class's helpers (`updateState`, `emit`, `catchTo`, …) are not public | Source scan of `MviViewModel.kt` | `ConsumerApiVisibilityTest` |
| The fixture imports nothing outside the published API | Import scan of the fixture's own sources | same |
| The consumer reaches nothing but `:mvi` | Resolution of the **component** graph of every production source set — a platform/BOM produces no artifact and would be invisible to an artifact list — judged against the allow-list by `scripts/verify-consumer-boundary.py` | `:mvi-consumer:verifyConsumerBoundary` |
| The library reaches nothing but coroutines and lifecycle | The same component-graph resolution, checked inline | `:mvi:verifyDependencyBoundary` |
| The scope contract holds on both targets | State, event, error, teardown, parent-cancellation and construction tests | `mvi-consumer/src/commonTest/…/CounterViewModelTest.kt` |
| The bus has one consumer, and a close is graceful | Two collectors split the events; the buffer is drained after the close | `mvi-consumer/src/commonTest/…/EventBusConsumerTest.kt` |

The dependency checks are graphs, not import lists: an import list cannot see a dependency nobody
has used *yet*. Both lists are exact coordinates, matched exactly — a prefix accepts names nobody
wrote down, and the whole purpose of an allow-list is that every accepted name was written down.

The consumer's graph is resolved by Gradle and judged by `scripts/verify-consumer-boundary.py`: the
task knows how to resolve, the script holds the rules, and the script has tests for them. An
unresolved transitive dependency, an extra project dependency, an unexpected Android-only
dependency and an empty resolved graph are all failures; a legitimate transitive dependency is
accepted. Rules written inside a `doLast` block can only be seen working by breaking the build on
purpose, and the failure modes that matter here are exactly the ones nobody notices by eye.

The judge is run eagerly, and the wiring test pins that. A lazy process call leaves the report
unwritten and the verdict unspoken, and the task reports green over a graph nobody looked at — a
check that passes because it did not run is worse than no check.

The inventory the judge reads is the resolved **component** graph, not the resolved artifacts. An
artifact view enumerates artifacts, and a component that produces no artifact is invisible to it —
a platform/BOM contributes constraints and no artifact, so it would be a dependency the fixture has
and the allow-list never mentions. The component graph names it, and the allow-list rejects it like
any other coordinate.

## External publishing: not started, and not yet justified

`:mvi` is **not** published to Maven Central, is not signed, is not released, and has no artifact
coordinates, version scheme or compatibility policy. There is no separate repository for it.

The issue that would open that question requires a **second real consumer** — someone outside this
repository who actually depends on the library. There is none today: the application's own `:shared`
module is the only consumer, and `:mvi` was extracted from it rather than adopted from outside.
Without a second consumer there is nobody to publish for, no release cadence to keep, and no
compatibility promise worth making.

So the decision recorded is: **publish nothing, and open the publication decision only when a
second real consumer exists.** The decision, with what it would take to change it, is ADR
`docs/decisions/2026-11-28-a-second-module-proves-the-mvi-library-boundary.md`.

## Links

- `docs/architecture/mvi-library-boundary.md` — what `:mvi` owns, what the app keeps.
- `docs/decisions/2026-11-27-mvi-library-module-boundary.md` — why the module exists at all.
- `docs/decisions/2026-11-28-mvi-runtime-lives-in-its-own-module.md` — how the extraction landed.
- `docs/decisions/2026-11-28-a-second-module-proves-the-mvi-library-boundary.md` — the fixture as
  proof; no external publishing.
- `docs/decisions/2026-11-28-draft-mvi-stays-app-owned.md` — why the draft protocol stays app-owned.
- `mvi-consumer/` — the fixture this guide describes.
