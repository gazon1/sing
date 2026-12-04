---
title: "The back swipe is the navigation's pop"
date: 2026-11-28
status: accepted
tags: [ui, android, navigation, back]
---

# The back swipe is the navigation's pop

## Context

The task detail registered its own back handler: `ImeAwareBackHandler` →
`PlatformBackHandler` → `androidx.activity.compose.BackHandler`. Its job was to
write the draft before the screen left, and to close the keyboard when the
keyboard was up.

That handler **shadowed the navigation's**. The dispatcher picks one handler per
press — the overlay tier first, then the default tier, each LIFO — and both the
activity's `BackHandler` and nav3's `NavigationBackHandler` live in the default
tier. The navigation installs its handler inside `NavDisplay`, before the scene
content, so a handler a screen registers later wins.

The consequence was not a broken navigation; it was a *silent* one. The screen's
handler only implements `onBackCompleted`: the press is delivered when the
finger is lifted, and nothing moves while the finger moves. The navigation's
handler — the one that consumes `onBackStarted` / `onBackProgressed` and drives
`predictivePopTransitionSpec` — never saw the gesture at all. On the task
detail a back swipe showed no preview and popped at the end.

The nested tasks graph had the same problem one level down: its own
`SystemBackHandler(enabled = stack.size <= 1)` sat between the scene and the
navigation's handler, and its action (`onExitGraph(null)` → close → go back) was
the action the navigation's handler performs anyway.

And the app never received the gesture at all. Predictive back is enabled by
default on the platforms that have it, and the manifest attribute
`android:enableOnBackInvokedCallback` is the opt-*out* control: `"false"` is
what makes the platform ignore `OnBackInvokedCallback` and draw its own
preview. The app declares the attribute as `"true"` — the intent stated
explicitly instead of left to the platform's default, whose documented value
is `"true"` as well. The declaration is a statement of policy, not an override
of a version-dependent default: what differs between the API levels is the
animation the platform draws when it draws one, not the attribute's default.
The value read at the application level is the default for every activity
of the app. The attribute was added in API 33; below that there is no
predictive back to opt into.

What was measured on the device was the app *before* it declared the
attribute: with the attribute absent, the app's back callback was registered as
a *non*-animation callback (`mIsAnimationCallback=false`), and `CoreBackPreview`
drew the platform's own preview instead of the app's. That is a record of the
earlier configuration, not a rule about the platform: with the attribute
declared, the app receives `onBackStarted` / `onBackProgressed` and drives its
own preview.

> **Corrected on 2026-11-30** (#3300). This paragraph used to imply that an
> *absent* attribute is the same thing as an opt-out. It is not: the platform's
> documented default for the attribute is "enabled", so removing it is not an
> opt-out experiment. The three configurations were measured separately — the
> attribute `"true"`, the attribute `"false"`, and the attribute absent — and
> they behave differently. See "Consequences".
> **Corrected on 2026-11-29** (#3300). This paragraph used to say that on
> Android 15 (API 35) the attribute is the *only* way in, and that on Android 16
> (API 36) it is the default for apps that target SDK 36. Neither is what the
> platform documents: predictive back is enabled by default, the attribute is
> the opt-*out* control, and the app-level value is only the default for the
> app's activities. The attribute was added in API 33. The manifest comment
> said the same thing and was corrected with it.

## Idea

A screen that owns the *meaning* of a back press owns it only when the meaning
is not the navigation's. When the action **is** the pop, the navigation owns the
press — and the side effects ride along with the pop instead of replacing it.

## Decision

> **Superseded in part on 2026-11-29** (#3298, #3299). The `BeforePopActions`
> registry, the graph-exit bridge and the nested graphs' own back handlers are
> gone, and the flush is triggered by the entry's disposal instead of by a pop
> path. See `2026-11-29-the-draft-flush-rides-on-the-entry-s-disposal.md`. The
> paragraphs below describe the design as it was when it was made; the parts
> that are gone are marked.

**The task detail stops listening for the back press — except for the
keyboard.** `ImeAwareNavigationBackHandler` listens only while the IME is up,
because a back press with the keyboard up is the platform's to close it, and no
preview means anything for that. Every other back press is the navigation's,
and the navigation previews it and lets the pop follow the finger.

**The draft rides along with the pop. — *gone, see 2026-11-29*.**
`Nav3State` carries a
`BeforePopActions` registry; the task detail registers its flush there and
unregisters it when the screen goes away. The registry runs on both pop paths:
the app-level pop (`Navigator.goBack`) and the nested graph's pop
(`TasksNavigator.back`). The registry does not clear itself — a screen that is
still on the screen owes the next pop its side effect too — and the two paths
never run it twice, because leaving the nested graph delegates to the app's
pop instead of running the actions itself.

**The registry is scoped to the entry that is popped. — *gone, see 2026-11-29*.**
The app keeps several
back stacks in use at the same time (`startRoute` and `topLevelRoute`), so a
global registry would let a pop in one stack write another stack's draft. An
action is therefore registered under the key of the entry it belongs to, and a
pop runs the actions of the entry it is leaving — and only those. The keys are
compared by *identity*, not by value: two stacks can hold two equal routes (the
same task opened from two places), and each of them is its own entry with its
own draft.

The two levels meet at a bridge. A screen inside the tasks graph registers its
action under its own route; the app's pop leaves the graph's *entry* in the
outer stack. So the graph registers a bridge under the graph's outer key, and
the bridge runs the actions of the route on top of the graph's stack — the one
that leaves with it.

**The write the pop asks for does not belong to the screen it belongs to. — *the scope is now `TaskDetailDraftWriter`, see 2026-11-29*.**
The flush runs *before* the entry leaves the stack, and then the entry is removed — and
with it the ViewModel that owns the draft, and the scope that ViewModel cancels. A
write that was still in flight at that moment would be cancelled with the screen,
and the edit the person made would be thrown away by the very gesture that was
supposed to keep it. So the flush's write goes to a scope the application owns
(`PersistenceScope`): it is created once by the composition root, it is not
cancelled while the process lives, and the write lands whether or not the screen
that started it is still there. The flush itself does not block — the navigation
does not wait for the write, it only guarantees that nobody else can cancel it.

**Only that write outlives the screen.** The debounced writes of an ordinary edit
stay on the screen's own scope: a write that belongs to the screen is cancelled
with the screen, and that is the truth about it. Moving every write to the
application's scope would give an edit that nobody is waiting for the same
uninterruptible life as the one write the navigation owes — and it would hide the
difference between "this edit was saved" and "this edit was saved on the way out".

**The flush's two writes do not race each other.** A task in a series has its
title and its description as *shared* fields, so both of the flush's writes are
series writes — and both are launched at once. A series write reads the members,
changes each of them and writes the whole list back, so two of them running at
the same time both read the members as they were, and the second write silently
reverts the first one's change: the flush would report success with one of the
two edits gone. `UpdateTaskSeriesUseCase` therefore serialises its
read-modify-write with a `Mutex`, the way `UpdateTaskUseCase` does for a single
row — the second writer reads what the first one wrote. The lock covers that
use case instance only (DI binds it as a `factory`), so a series write and an
occurrence write of the same row still do not synchronise with each other.

**A write that outlives the screen does not report to it.** The callbacks a write
produces — the error and the "saved" pulse — belong to the screen. The flush's
write lands after the entry is gone, so its outcome is delivered only while the
screen's scope is still alive; a ViewModel that has been torn down is not told
about a write it can no longer show.

**The nested graph's own back handler is gone.** It shadowed the navigation's
handler, and everything it did was already done by the navigation's handler.
*(Implemented on 2026-11-29, #3299 — the six graphs had kept it, and the agenda
graph's `onBack` left the whole graph instead of popping its own stack.)*

**The app states its intent explicitly: `android:enableOnBackInvokedCallback="true"`.**
The manifest declares it on `<application>`. Predictive back is enabled by default
and the flag is the opt-*out* control, so declaring "true" states the intent
explicitly instead of relying on a per-version default. *(Corrected on
2026-11-29, #3300 — this paragraph used to say that without the attribute
there is no gesture to preview on Android 15 and older.)*

**The declaration is retained as a deliberate statement of intent, and the
measurements say exactly what it buys.** The app-level declaration is what makes
the app's own preview the thing that moves on every supported level:

| configuration | API 34 | API 35 | API 36 |
|---|---|---|---|
| attribute `"true"` (shipped) | 12.9% | 21.0% | 21.8% |
| attribute `"false"` (the documented opt-out) | 0.0% | 0.0% | 0.0% |
| attribute omitted | 0.0% | 0.0% | 14.4% |

The explicit opt-out is the control that matters: with `"false"` the platform
takes the gesture away from the app and the title band does not move at all on
any of the three levels — the app's preview is gone.

The *omitted* row is a different experiment and is not read as one. An absent
attribute is not the same thing as `"false"`: the platform's documented default
is "enabled", so omitting the attribute is not an opt-out experiment, and the
omitted configuration behaves per platform version — on API 36 the platform
draws its own legacy window-scale animation (14.4%, *above* the test's
threshold, so the test would have passed for the wrong reason there), while on
API 34 and API 35 nothing in the band moves.

So the declaration is kept because it is the app's own explicit statement of
what it wants on every level it supports, and because the measurements show
that only the declared-`"true"` configuration gives the app's own preview on all
three. It is *not* claimed that removing the attribute disables the preview —
that is not what the omitted row shows. See "Consequences" for the raw numbers.

**The guard screens keep their handlers.** The task create editor, the note
editor, the project editor, the search screen and the saved agenda still
register `ImeAwareBackHandler`: their back press is a *question* ("discard
changes?"), and a question has no meaningful interactive preview. That is
accepted, not overlooked. The per-screen state is written down in
`docs/navigation.md`; the remaining screens get their own issue (#3301).

> **Corrected on 2026-11-30** (#3301, PR #3321). The search screen is no longer
> one of them: its back press was only ever the navigation's pop — there is
> nothing to discard and nothing to ask — so it registers no handler of its own
> and its pop previews. The four editors named above are the screens that still
> register one, and they keep it for the reason given. The follow-up issue
> (#3301) has been carried out: the per-screen state in `docs/navigation.md` is
> the record of it.

**The manifest declaration is app-wide, so the inconsistency is visible.**
`android:enableOnBackInvokedCallback="true"` changes the back dispatch for the
whole application, not for the task detail. The screens that still register a
handler of their own therefore behave differently from the ones that do not —
which is why #3301 exists rather than a silent half-migration. (#3301 has since
been carried out; the screens that still register a handler are the four
editors, and each says so in the code next to it.)

## Rationale

The alternative was to forward the gesture progress from the screen's handler to
the navigation (candidate 2 of issue #3292), which re-introduces exactly the
coupling the platform seam exists to avoid: a screen would have to know that
the navigation can preview a pop.

The chosen shape keeps one owner per press. The navigation owns the press; a
screen owns a *side effect* of the press, and hands it over through a registry
that the navigation runs. The registry lives on `Nav3State` rather than in a
new service so that the nested graph reaches it through the composition local
it already has, and the screen reaches it through the navigator it already has —
no new wiring in the shell, and the previews keep working (they provide only
`LocalTasksNavigator`).
*(The registry is gone — see 2026-11-29. The one-owner-per-press shape
survived it: the side effect is now the entry's own disposal.)*

The keyboard exception is not a compromise: it is the platform's contract, and
ADR `2026-10-28-the-back-press-means-what-the-screen-means.md` already decided
that a back press with the keyboard up closes the keyboard and leaves the
screen alone.

## Consequences

- A back swipe on the task detail previews the pop and the pop follows the
  finger.
- The draft is still written before the entry leaves the stack, on both pop
  paths, and with the same timing as before (the flush runs at pop time, not
  after the entry's content has left the composition).
  *(Superseded on 2026-11-29: the flush now runs when the entry's content
  leaves the composition, which is the moment the screen's own lifecycle
  reports it — see `2026-11-29-the-draft-flush-rides-on-the-entry-s-disposal.md`.)*
- The draft's write survives the destruction of the screen that owned it: the flush's
  write runs on the application's persistence scope, so cancelling the outgoing
  ViewModel cannot cancel it. `DraftSurvivesThePopTest` holds that with a write that
  is *in flight* while the entry is destroyed — a write that belonged to the entry
  would be cancelled with it.
- The debounced writes of an ordinary edit stay on the screen's scope, so they are
  cancelled with the screen that typed them; only the flush's write outlives it.
  *(Superseded on 2026-12-04: the debounced write rides the writer's scope too — see
  `2026-11-29-the-draft-flush-rides-on-the-entry-s-disposal.md` and
  `2026-12-01-the-bridged-text-field-flushes-on-demand.md`.)*
- A flush that changes both fields of a task in a series keeps both: the two
  series writes are serialised, so the second one reads what the first one wrote.
  `FlushKeepsBothFieldsTest` holds this — the repository's read of the series is
  made slow on purpose, so the two writes of one flush overlap for certain, and
  without the serialisation one of the two edits is lost.
- A write that lands after its screen is gone reports to nobody: the error and the
  "saved" pulse are delivered only while the screen is alive.
  `DraftWriteLifecycleTest` holds both halves of that boundary.
- The task editor's guard is untouched: `EditorBackGuardTest` still holds, and
  the dirty draft still asks.
- Desktop is unchanged: the seam is a no-op there, and there is no predictive
  gesture to lose.
- The device test (`PredictiveBackTest`) holds the interactive behaviour on a
  gesture-navigation device; the pure decision (`BackActionTest`) and the
  registry's own tests hold the rest. *(The registry's tests are gone with the
  registry — see 2026-11-29.)*
- **The nested graph's root exit is proven on a device too**
  (`NestedGraphRootBackTest`, #3299). The graph under test is the projects graph,
  opened from the app menu and standing at its root. That is the only place
  where the gesture can mean "leave the graph" — one entry deeper it pops that
  entry instead — and the graph's own handler is disabled at its root, because
  there is nothing behind the root entry to pop: the navigation that owns the
  *outer* stack is the one that takes the gesture, and a preview at the root of
  the graph can therefore only be the outer pop's preview. The test measures the
  preview the same way the task detail's is measured, through the shared
  `BackGestureDriver` — the threshold is a measurement, and a measurement two
  files hold separately is a measurement with two answers — and then checks what
  the completed gesture did: the graph is gone and the shell's bar names the
  screen underneath it again. The cancelled gesture is held to the same bar: the
  graph and its route are unchanged. Measured on the API 36 (`Medium_Phone`)
  emulator: 11.1% of the band's pixels had changed when the preview was first
  seen and 8.6% during the cancelled swipe — above the 5% threshold in both
  cases; the same test passed on API 35 hardware (realme RMX3938).
- The behaviour was measured on a realme RMX3938 on Android 15 (API 35) and, with
  the same test, on emulators for Android 14 (API 34) and Android 16 (API 36). The
  Android 14 and Android 16 runs are emulator runs, not hardware runs; #3301 still
  carries the coverage of the remaining screens. The measurements are local runs of
  `PredictiveBackTest`: the CI pipeline's Android jobs compile the instrumentation,
  and the device tier runs it on a pull request that carries the
  `run-device-tests` label — but the numbers above are local, because the device
  tier's emulator is not a measurement instrument: its API level and its system
  state are not controlled the way an AVD used for a measurement is.
- The declaration itself was checked on the *merged* manifest of both variants
  (#3300, 2026-11-29): `android:enableOnBackInvokedCallback="true"` sits on
  `<application>` in the debug manifest and in the release manifest, with
  `minSdkVersion` 26 and `targetSdkVersion` 36, and there is no Activity-level
  override anywhere. The app-level value is the default for every activity, so
  an override is not needed: the release manifest declares one activity
  (`MainActivity`), and the debug overlay adds two debug-only activities (the
  Compose test host and the seed activity), which inherit the same value.
- The gesture was measured on all three API levels with the same test class, and the
  proof is the *picture* of the screen: while the finger is down, the band of pixels
  that holds the title is compared with the band as it looked at rest, and the
  preview is live when at least `PREVIEW_CHANGE_RATIO` (5%) of that band has changed.
  - Android 14 (API 34, `Api34Aosp` emulator): 12.9% of the band had changed when
    the preview was first seen, 17.7% during the cancelled swipe.
  - Android 15 (API 35, realme RMX3938, hardware): 21.0% and 16.5%.
  - Android 16 (API 36, `Medium_Phone` emulator): 21.8% and 17.5%.

  All three are emulator-or-hardware runs of the same instrumentation test; the
  numbers above are local runs. The device tier runs the same test class in CI,
  but the numbers a CI emulator produces are not read as measurements: its API
  level and its system state are not controlled the way an AVD used for a
  measurement is.
- **The threshold has a measured negative control.** The control is the app with
  its *own* predictive pop transition switched off (`NavDisplay`'s
  `predictivePopTransitionSpec` overridden with
  `ContentTransform(EnterTransition.None, ExitTransition.None)` in
  `AndroidShellNav3.kt`), and with the shipped declaration left in place. It is a
  separate measurement-time build — the control is not a committed test, because a
  committed variant would only be another thing to keep green in the device tier.
  - API 34 (`Api34Aosp` emulator): 32 samples, all **0.0%**.
  - API 35 (realme RMX3938, hardware): 38 samples, all **0.0%**.
  - API 36 (`Medium_Phone` emulator): 32 samples, all **0.0%**.

  The test *fails* on the control at every level, which is the point: the proof
  comes from the app's preview and not from anything that moves on its own. The
  threshold therefore stands five points above the control's measured maximum
  (0.0%), not above a number that was assumed.
- **The manifest attribute was measured in three configurations**, not two. All
  three are measurement-time builds; none of them is a committed test.

  | configuration | API 34 | API 35 | API 36 |
  |---|---|---|---|
  | `android:enableOnBackInvokedCallback="true"` (shipped) | 12.9% | 21.0% | 21.8% |
  | `android:enableOnBackInvokedCallback="false"` (the documented opt-out) | 0.0% | 0.0% | 0.0% |
  | attribute omitted | 0.0% | 0.0% | 14.4% |

  - The **explicit opt-out** (`"false"`) is the control that isolates the app's
    contribution: the platform ignores `OnBackInvokedCallback` and draws its own
    preview, and the title band does not move at all — 0.0% on every level. The
    test fails there, as it must.
  - The **omitted** configuration is a *different* experiment and is not read as
    an opt-out. The platform's documented default for the attribute is
    "enabled", so an absent attribute is not the same thing as `"false"`, and
    the two configurations behave differently: on API 36 the platform draws its
    own legacy window-scale animation (14.4%, *above* the 5% threshold, so the
    test would have passed for the wrong reason there), while on API 34 and
    API 35 nothing in the band moves.

  Two consequences are recorded rather than smoothed over. First, the platform's
  own animation is **not** "a few pixels" — on API 36 it moves the title band by
  more than the threshold, so on that level the picture can only tell the app's
  preview from the platform's because the app declares `"true"` and the platform
  therefore delegates the gesture to it. Second, the omitted row does **not**
  prove that removing the attribute disables the app's preview; the explicit
  `"false"` row is the one that does. What the three rows together support is
  the decision the app actually made: declare the attribute explicitly, so that
  the app's own preview is what moves on every supported level instead of a
  per-version default deciding it.
- The accessibility tree cannot carry that proof, and the test does not ask it to.
  The tree is a snapshot of the semantics, and the semantics of a detail that is
  being scaled do not change — so the tree keeps reporting the resting position for
  as long as the animation runs, and a lookup in it answers a question about a
  screen that is no longer there. On the API 36 image the previous scene is composed
  while the back animation runs, but its rows are not in the tree for the length of
  it: an earlier version of the test looked for such a row, and it could not tell
  a live preview from a scene that had merely been composed. The tree also witnesses
  the platform's own animation — the window moves under the gesture — which is a
  different thing from the app's preview.
- The gesture is injected at the speed of a finger (25 px every 16 ms). A stream of
  moves that arrives in one burst is read as a fling, and a fling is committed when
  the finger is lifted — with no preview at all. The earlier, unpaced injection was
  exactly that: a committed fling, mistaken for a missing preview.

## Links

- `androidApp/src/main/AndroidManifest.xml`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/components/ImeAwareBackHandler.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/nav/Nav3State.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/nav/TasksNavGraph.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/screen/TaskDetailContent.kt`
- `shared/src/commonTest/kotlin/com/singularity/todo/feature/tasks/presentation/nav/TasksNavigatorBackTest.kt`
- `shared/src/commonTest/kotlin/com/singularity/todo/feature/tasks/presentation/nav/FlushKeepsBothFieldsTest.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/domain/usecase/UpdateTaskSeries.kt`
- `androidApp/src/androidTest/kotlin/com/singularity/todo/ui/PredictiveBackTest.kt`
- `androidApp/src/androidTest/kotlin/com/singularity/todo/ui/BackGestureDriver.kt` —
  the injected gesture and the picture that says whether it was live, shared by
  the two device tests that need it
- `androidApp/src/androidTest/kotlin/com/singularity/todo/ui/NestedGraphRootBackTest.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/projects/presentation/nav/ProjectsNavGraph.kt`
- `docs/decisions/2026-10-28-the-back-press-means-what-the-screen-means.md`
- `docs/decisions/2026-11-29-the-draft-flush-rides-on-the-entry-s-disposal.md` — the
  successor of the registry, the bridge and the nested graphs' back handlers
- `docs/navigation.md` — "Back handling per screen"
- issue [#3301](https://github.com/gazon1/sing/issues/3301) — the remaining screens
