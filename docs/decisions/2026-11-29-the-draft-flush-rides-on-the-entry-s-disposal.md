---
title: "The draft flush rides on the entry's disposal"
date: 2026-11-29
status: accepted
tags: [ui, android, navigation, back, tasks]
---

# The draft flush rides on the entry's disposal

## Context

ADR `2026-11-28-the-back-swipe-is-the-navigation-s-pop.md` made the task detail's
back press the navigation's press, and moved the draft's flush into a
`BeforePopActions` registry that `Nav3State` carried and that the app-level pop
(`Navigator.goBack`) and the nested graph's pop (`TasksNavigator.back`) both ran.

That registry had two problems, and both were visible in the app.

**It did not survive the disposal of the entry.** The registry ran *before* the
entry left the stack, but the flush's write went to a scope the application owns
(`PersistenceScope`) while the entry's own ViewModel — and the scope that
ViewModel cancels — was torn down at the same moment. A write that was in flight
when the entry was destroyed was cancelled with the screen it belonged to, so the
edit the person had just made was thrown away by the very gesture that was
supposed to keep it.

**It was a global registry with an entry-keyed protocol.** `Nav3State` carried it,
the nested graph bridged its own route onto the graph's outer key, and the
navigator exposed `registerBeforePop` / `unregisterBeforePop` for it. Three
pieces of wiring for one side effect, and the wiring had to be right on two pop
paths that had to agree on when they run the actions.

The nested graphs had their own version of the same mistake. Six of them
registered `SystemBackHandler(enabled = stack.size <= 1) { onExitGraph(null) }` —
a handler that sat between the gesture and the navigation's own handler, and so
shadowed the navigation's predictive-back preview at the root of every nested
graph. The agenda graph was worse: its `NavDisplay(onBack = { onExitGraph(null) })`
left the whole graph even when the graph's own stack had entries to pop.

## Idea

The screen's side effect belongs to the screen. Compose already tells the screen
when it goes away — the entry's content leaves the composition — and that moment
is exactly when the draft has to be written. No registry, no bridge, no pop
paths to keep in sync.

## Decision

**The flush is triggered by the entry's own disposal.**
`TaskDetailContent` registers `DisposableEffect(coordinator) { onDispose {
coordinator.flushDraft() } }`. The disposal fires on a pop, on a forward
navigation, on leaving the whole nested graph, and on a completed predictive
gesture — and on nothing else, because a *cancelled* gesture disposes nothing.

**The flush's write does not belong to the screen it belongs to.** It goes to
`TaskDetailDraftWriter` — a Koin `single` with a scope of its own
(`createBackgroundScope(...)`), so the write lands whether or not the screen that
started it is still there. The writer is a plain class next to the slot, not a
service the ViewModel injects: the issue that asked for this (#3298) forbids
giving an `MviViewModel` an application-lifetime scope, and a writer that nothing
but the slot calls does not need to be one.

**The write is queued per target, in the order the writes were asked for.** Every
write for one target goes through one queue; writes for different targets never
wait for each other. The queue is a chain of links, and the place in it is taken
*synchronously* — on the thread that asks for the write — so a write that is asked
for later cannot overtake one that was asked for earlier, whatever the dispatcher
does with the two coroutines.

A write that dies — cancelled with its screen, or failed at the repository —
keeps its place in the chain until the write asked for before it is done. It
writes nothing, so it is tempting to let the next write past it at once; but the
write before it may still be running, and the next write would then land *before*
it. The older value would arrive last and undo the newer edit — the very defect
the queue is there to prevent. The queue therefore waits for the *predecessor*,
never for the dead write's own body.

The debounced write of an ordinary edit and the flush of the same task share that
queue, so a flush that was delayed cannot land after the edit that came after it.
The flush's two writes (title and description) are issued inside one write, so they
cannot interleave with another write of the same task either.

**The debounced writes stay on the screen's scope.** *(Superseded on 2026-12-04:
the debounced write rides the writer's scope too. The teardown that flushes the draft is
one of the callers of that write, and a write on the screen's scope would be cancelled by
the very disposal that asks for it — see
`2026-12-01-the-bridged-text-field-flushes-on-demand.md`.)* An ordinary edit that
nobody is waiting for is cancelled with the screen that typed it — that is the
truth about it. Only the flush's write outlives the screen.

**The registry, the bridge and the registration API are gone.**
`BeforePopActions`, `Nav3State.beforePop`, `TasksNavigator.registerBeforePop` /
`unregisterBeforePop` and the graph-exit bridge are deleted. The nested graph
registers nothing with the app-level pop any more, so the two pop paths have
nothing to agree on.

**The nested graphs register no back handler of their own.** The six
`SystemBackHandler(enabled = stack.size <= 1)` registrations are deleted, and
the `SystemBackHandler` seam with them — there is no platform difference in the
back press any more, both platforms answer it with the navigation's own pop.
The agenda graph's `onBack` now pops the graph's own stack
(`navigator.back()`), which is what it always meant to do.

## Rationale

The registry was a way to make the navigation run a side effect it does not know
about. It needed two pop paths to agree, a bridge to translate between the
graph's inner stack and the app's outer stack, and a key scheme to keep two
stacks' drafts apart. Disposal needs none of that: it is the screen's own
lifecycle, it is already scoped to the entry, and it fires on more paths than a
pop does — a forward navigation leaves the composition too, and the draft of a
screen that was navigated away from is just as worth keeping.

The writer's queue is the ordering the old design got for free by running the
flush *before* the entry left the stack. That ordering is no longer free — the
flush now starts after the screen is gone — so it is stated explicitly: one
queue per target, one writer, one order.

**The order is the order the writes were asked for, not the order they started
in.** A `Mutex` cannot say that: a mutex orders by *acquisition*, and the
acquisition order is the dispatcher's choice. The flush's coroutine starts on the
writer's own scope, so it can start after a newer edit has already been written —
and with a mutex the older value lands last, and the newer edit is gone. The
queue therefore takes the place in the chain *synchronously*, on the thread that
asks for the write, and the coroutine that carries the write waits for the write
asked for before it.

Removing the graphs' own back handlers is behaviour-preserving at the root. At a
nested graph's root the navigation's own handler is disabled (there is nothing
behind the graph's entry), so the press reaches the outer `NavDisplay`, whose
`goBack()` pops the graph's entry — the same thing `onExitGraph(null)` did. The
handler was in the way only of the *preview*: it shadowed the navigation's
handler, so the root pop was never previewed.

## Consequences

- The draft of a task detail survives the disposal of its entry: the flush's
  write runs on the writer's scope, and the screen that typed it cannot cancel
  it. `DraftSurvivesThePopTest` holds that with a repository write that is *in
  flight* while the entry is destroyed.
- One test holds the whole acceptance criterion of #3298 at once: the delayed
  write, the disposal of the entry, the newer edit and the latest value winning
  are a *single* scenario, not three separate ones. `DraftSurvivesThePopTest`'s
  `the delayed write lands after the disposal and the newer edit still wins`
  gates the repository write, closes the first detail's screen (its scope is
  disposed), types a newer title into the second detail of the same task,
  releases the gate and asserts that both writes land and that the *latest*
  title is the one that survives. The individual scenarios (disposal survival,
  delayed write against a newer edit, a flush that has not started yet) are
  kept next to it.
- A delayed flush cannot overwrite a newer edit of the same task:
  `DraftSurvivesThePopTest` holds the ordering with two details of one writer
  and a gated repository, and `TaskDetailDraftWriterTest` holds the order the
  writes were *asked for* in — the two schedulers are driven separately, so the
  write asked for first starts last.
- A write that dies does not let a newer write overtake one that is still
  running: `TaskDetailDraftWriterTest` holds it with three writes of one target
  — a held flush, a cancelled write in the middle, and a newer write behind it.
- The flush's write lands after the entry is gone, so it reports to nobody — the
  "saved" pulse and the error stay with the screen that is still alive.
  `DraftWriteLifecycleTest` holds both halves of that boundary.
- The *production* path is covered too, not only the slot's: the desktop test
  `TaskDetailDraftSurvivesThePopTest` opens a task, types a title and pops the
  screen with the screen's own back arrow, and the agenda's row comes back
  renamed. The debounce is given an hour there — the window is a Koin binding
  (`TaskContextDeps`), so a test can choose it — and the only writer left is the
  one the pop asked for.
- The nested graphs' root pop is previewed by the platform again, and the
  agenda graph's inner entries pop inside the graph instead of leaving it.
  `NestedGraphBackTest` holds both per graph.
- Two details that are on screen at the same time keep their drafts apart: the
  disposal of one writes its own row and leaves the other detail's pending
  edit alone. `DraftsOfTwoEntriesStayApartTest` holds that — two details with
  their own scopes, one writer, one shared repository.
- The same holds for the topology the acceptance criterion of #3298 names: a
  detail in the start stack and a detail in the active top-level stack, which
  `Nav3State` composes at the same time. `DetailsOfTwoStacksStayApartTest`
  builds that state, holds both stacks in use, and asserts that the disposal of
  the start stack's detail writes its own row and leaves the other stack's
  pending edit alone — until that stack's own disposal asks for it.
- There is no global registry on `Nav3State` any more, and no registration API
  on the navigator — a screen's side effect is its own business.
- The desktop is unchanged: the back press is the navigation's pop on both
  platforms, and there is no gesture to lose.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/viewmodel/slot/TaskDetailDraftWriter.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/viewmodel/slot/TaskDraftSlot.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/screen/TaskDetailContent.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/nav/TasksNavigator.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/nav/Nav3State.kt`
- `shared/src/commonTest/kotlin/com/singularity/todo/feature/tasks/presentation/nav/DraftSurvivesThePopTest.kt`
- `shared/src/commonTest/kotlin/com/singularity/todo/feature/tasks/presentation/nav/DraftsOfTwoEntriesStayApartTest.kt`
- `shared/src/commonTest/kotlin/com/singularity/todo/feature/tasks/presentation/nav/DetailsOfTwoStacksStayApartTest.kt`
- `shared/src/commonTest/kotlin/com/singularity/todo/feature/tasks/presentation/viewmodel/slot/TaskDetailDraftWriterTest.kt`
- `desktopApp/src/jvmTest/kotlin/com/singularity/todo/feature/flows/tasks/TaskDetailDraftSurvivesThePopTest.kt`
- `shared/src/commonTest/kotlin/com/singularity/todo/feature/nav/NestedGraphBackTest.kt`
- `docs/decisions/2026-11-28-the-back-swipe-is-the-navigation-s-pop.md`
- `docs/navigation.md` — "Back handling per screen"
- issue [#3298](https://github.com/gazon1/sing/issues/3298)
- issue [#3299](https://github.com/gazon1/sing/issues/3299)
