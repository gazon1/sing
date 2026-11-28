---
title: "Back handling belongs to the platform dispatcher"
date: 2026-11-28
status: accepted
tags: [ui, android, navigation, back]
---

# Back handling belongs to the platform dispatcher

## Context

Issue [#3274](https://github.com/gazon1/sing/issues/3274) asked for an inventory of every Back
handler in the app, the scenarios where two of them are active at once, and whether the platform
already provides the ordering that scenario list needs — before anything is built.

The suspicion behind the question was that the app had outgrown a single Back handler: a seam per
feature, a nested graph that had to intercept the gesture, screens that had to ask before throwing
a draft away. The suspicion was reasonable and it was wrong — but the reason it was wrong is worth
writing down, because the next agent to be asked this question will otherwise ask it again.

**Every Back handler in this app ends in one dispatcher.** Not one per feature, not one per graph:
the `NavigationEventDispatcher` of the single `ComponentActivity`
(`androidx.navigationevent` 1.1.1, pulled in transitively by `androidx.activity` 1.13 and
`androidx.navigation3` 1.2.0). `ComponentActivity` sets itself as the view-tree owner
(`setViewTreeNavigationEventDispatcherOwner`), so every `BackHandler` in the composition —
including Nav3's own — registers into the same place.

**That dispatcher already is the model the issue was going to propose.** It has priority groups
(`PRIORITY_OVERLAY` before `PRIORITY_DEFAULT`), a stable order inside a group (last registered
wins — a LIFO), per-handler enable/disable, an add/remove lifecycle, and a predictive-gesture
lifecycle (`onBackStarted` / `onBackProgressed` / `onBackCancelled` / `onBackCompleted`, API 34+).
That is the Essenty `BackHandler` dispatcher model, item for item — it is already in the
dependency tree and already in use.

The group and the LIFO are two separate rules: the group decides *which* handlers are considered,
the LIFO decides *which of those* wins.

### Inventory

| # | Handler | API | Registered by | Enabled when | What it does |
|---|---|---|---|---|---|
| 1 | Shell | Nav3's `NavigationBackHandler` inside `NavDisplay` | the outer `NavDisplay` in `shared/src/androidMain/kotlin/com/singularity/todo/AndroidShellNav3.kt` | the outer scene has previous entries | `navigator.goBack()` — pop, or return to the previous tab; at the ultimate root `Activity.finish()` |
| 2 | Nested graph | `SystemBackHandler` → `androidx.activity.compose.BackHandler` | the 7 nested graphs (`tasks`, `projects`, `notes`, `calendar`, `search`, `settings`, `agenda`) | the graph's own stack has ≤ 1 entry | exit the nested graph (`onExitGraph(null)`) |
| 3 | Screen | `ImeAwareBackHandler` → `PlatformBackHandler` → `BackHandler` | 6 screens (task detail, task create, note editor, project editor, search, saved agenda) | always | the screen's own meaning: hide the keyboard, ask before discarding, pop |
| 4 | Dialog / sheet | the platform window — `AlertDialog` and `ModalBottomSheet` render into their own window | Material 3 | the dialog is open | dismiss the dialog or the sheet; the activity's dispatcher never sees the press |
| 5 | IME | the platform | — | the keyboard is visible | the keyboard closes first (API 34+: the IME takes the gesture; below that: the key event) |

Desktop: handlers 2 and 3 are no-ops (`SystemBackHandler.jvm.kt`, `PlatformBackHandler.jvm.kt`),
and `navigation3-ui-desktop` installs the same Nav3 handler into a dispatcher that the desktop
never provides, so it is inert there. The desktop's back is the control it draws: the shell's own
arrow (`ShellNavigationIcon`, `ScreenBackControlHolder`), routed through
`desktopBack(navigator, onCloseRequest)` — the same policy as the Android shell, pop if there is
something to pop, otherwise ask the host to close the window. A screen that draws a control of
its own owns the meaning and the shell's stands down (ADR
`2026-11-23-the-desktop-shell-draws-one-back-control.md`). There is no keyboard equivalent of the
Android system Back: the shortcuts are Ctrl+N, Ctrl+`,`, Ctrl+F and Ctrl+Q — no Escape, no Alt+← —
and no predictive gesture on the JVM.

### Who wins

Two rules, and they are not the same rule:

- **The group first.** The dispatcher searches the `PRIORITY_OVERLAY` group, then the
  `PRIORITY_DEFAULT` group (`NavigationEventProcessor`:
  `overlayHandlers.firstOrNull(predicate) ?: defaultHandlers.firstOrNull(predicate)`). A handler in
  the overlay group wins over any default one, whatever the registration order.
- **The LIFO inside a group.** Each group is a deque filled with `addFirst`, so inside a group the
  most recently registered handler is checked first.

All three of the app's handlers — Nav3's `NavigationBackHandler` (row 1, and the nested
`NavDisplay`s) and `androidx.activity.compose.BackHandler` (rows 2 and 3) — register through
`NavigationEventDispatcher.addHandler(handler)` **without a priority argument**, so every one of
them sits in `PRIORITY_DEFAULT`. Nothing in the app registers in the overlay group. (The Activity
also installs an overlay *input* — `OnBackInvokedOverlayInput` — but that is an event source, not
a handler, and it does not change the order among handlers.)

Because they share a group, the order among them is the LIFO: the handler composed last is
invoked. Composition order in the shell is

```
outer NavDisplay (1) → nested graph's SystemBackHandler (2) → nested NavDisplay (Nav3's own) → the screen's ImeAwareBackHandler (3)
```

so **among today's handlers** the precedence is **screen → graph → shell**. That is the order ADR
`2026-10-28-the-back-press-means-what-the-screen-means.md` asked for: the screen decides what
back means, and the navigation layers only get the press when the screen does not want it.

That is a property of the handlers as they are registered today, not a rule the app owns: a
handler put in the overlay group would outrank all of them wherever it is composed, and moving a
handler out of its screen would reorder it inside the group. Both are reasons the rule is written
down here rather than left to be re-derived.

### Scenarios with more than one handler active

Every handler in rows 1–3 of the inventory is in the `PRIORITY_DEFAULT` group, so the group never
decides anything in this table — the winner is the one composed last.

| Scenario | Active handlers | Group | Winner | Why |
|---|---|---|---|---|
| Task detail with a dirty draft | 3, Nav3's inner handler, 2, 1 | all default | 3 | composed last; its action is "ask, then pop or exit" |
| Note / task / project editor, keyboard open | 3, 5 | 3 is default; 5 is the platform | 3 | the app's rule: the keyboard closes, the screen stays (ADR 2026-10-28) |
| Editor with the "discard changes?" dialog open | 4, 3 | 4 is not in this dispatcher | 4 | the dialog owns its own window; the press never reaches the activity |
| Search with the keyboard open | 3, Nav3's inner handler | all default | 3 | the field keeps what was typed into it |
| Nested graph at its root (e.g. Calendar) | 2, 1 | all default | 2 | the graph exits; the shell's pop is not reached |
| Nested graph one level deep | 2 (disabled: stack > 1), Nav3's inner handler | all default | Nav3's inner handler | pops exactly one entry |
| Tab root with a previous tab | 1 | default | 1 | `navigator.goBack()` returns to the previous tab |
| Ultimate root | 1 disabled (no previous entries) → the platform default | — | the platform | the activity finishes |
| During a transition | the outgoing screen's 3 and the incoming screen's 3 | all default | the incoming screen | `AnimatedContent` composes the outgoing content first and the incoming one last, so the incoming handler registers last |

### Essenty's model, and what we already have

| Essenty `BackHandler` | `androidx.navigationevent` (already here) |
|---|---|
| callback enabled / disabled | `handler.isBackEnabled`, plus a dispatcher-level enable |
| explicit priority | `PRIORITY_OVERLAY` / `PRIORITY_DEFAULT` groups — the overlay group is searched first, whichever way the handlers were registered |
| stable order for equal priority | LIFO by registration *inside* a group — last registered wins |
| registration / removal lifecycle | `addHandler` / `removeHandler`, driven by `DisposableEffect` |
| nested dispatchers | one owner per window: the activity for content, the dialog's own window for a dialog |
| predictive gesture lifecycle | `onBackStarted` / `onBackProgressed` / `onBackCancelled` / `onBackCompleted`; `OnBackAnimationCallback` on API 34+ |

The one thing the platform's dispatcher does not have is an app-level *declaration* of priority —
the order is a consequence of composition order, not something the app writes down. That is a
documentation problem, not a missing feature, and the fix for it is this document.

### Predictive back

The app is opted in without saying so: the platform enables the callback by default for
`targetSdk > 35` (`ParsingPackageUtils.setOnBackInvokedCallbackEnabled(targetSdk > VANILLA_ICE_CREAM, …)`)
and the app targets 36. `NavDisplay` ships a `predictivePopTransitionSpec`, so a Nav3 pop is
interactive.

It is not interactive on the six screens of row 3, because their handler wins the dispatch and
only reacts on completion. `androidx.activity.compose.BackHandler` does expose the gesture hooks
(`BackHandlerCompat.onBackStarted` / `onBackProgressed`); the app's seam does not use them. That
is the one real gap the inventory found, and it is tracked in
[#3292](https://github.com/gazon1/sing/issues/3292) — not here, because fixing it is an
implementation, and this decision is not one.

## Idea

Ask the platform's dispatcher the question it already answers, and stop looking for a second
answer.

## Decision

**No app-level Back dispatcher.** The platform's `NavigationEventDispatcher` is the dispatcher:
priority groups, ordering, enable/disable, lifecycle and the predictive gesture are its job, and
the app's job is to say what back means on each screen.

**The two existing seams stay.** `PlatformBackHandler` (core/ui/components, the screen's meaning,
IME-aware) and `SystemBackHandler` (feature/nav, the nested graph's exit) are the whole app-side
surface. No third seam, no event bus, nothing in `:mvi` — the MVI runtime is not where a platform
gesture lives.

**Among today's handlers the precedence is screen → graph → shell, and it comes from composition
order inside the `PRIORITY_DEFAULT` group.** All of them are in that group — the group is searched
before any LIFO — so a handler stays inside the screen that owns the meaning; hoisting one out of
its screen inverts the order without anything failing. A handler that had to outrank a screen's
would be registered in the overlay group, not by being composed later; none is today.

**No Essenty dependency.** The model it would bring is the model already in the tree.

**Predictive back stays a follow-up** ([#3292](https://github.com/gazon1/sing/issues/3292)).

## Rationale

The question the issue asked — "do two handlers ever fight, and who should win?" — has an answer
that is not ours to give: the dispatcher already picks a winner (the overlay group first, then the
handler composed last inside it), and every scenario in the matrix resolves to the screen that owns
the meaning of back. Adding a dispatcher on top would add a second, app-level source of truth
about ordering, and the two would have to agree about every screen, forever. The one place where
the app-level answer and the platform answer could disagree — a screen handler that shadows the
interactive pop — is a missing hook, not a missing arbiter.

Deleting the alternative is also the cheapest correct outcome: no new abstraction, no new
dependency, no new tests to maintain, and no change to the behaviour ADR 2026-10-28 measured on a
real phone.

## Consequences

- The app has one Back dispatcher, and it is the platform's. A future screen that needs to
  intercept back implements `ImeAwareBackHandler` and is done.
- The precedence rule is implicit in composition order — within the default priority group, and
  only as long as every handler stays in that group — so it has to be written down somewhere close
  to the code. It is written down here.
- The six screens of row 3 have no interactive back gesture, and the screens whose back is a
  question (the editors) will not get one either — a "discard changes?" dialog has no preview to
  show. Tracked in #3292.
- Desktop is unchanged and stays unchanged: the seam is a no-op, the shell's arrow is the back, and
  no predictive back is claimed for the JVM.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/components/PlatformBackHandler.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/components/ImeAwareBackHandler.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/nav/SystemBackHandler.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/nav/Nav3State.kt` (`Navigator.goBack`)
- `shared/src/androidMain/kotlin/com/singularity/todo/AndroidShellNav3.kt` (the shell's `NavDisplay`)
- `docs/decisions/2026-10-28-the-back-press-means-what-the-screen-means.md`
- `docs/decisions/2026-11-23-the-desktop-shell-draws-one-back-control.md` (the desktop's back control)
- `shared/src/jvmMain/kotlin/com/singularity/todo/shell/DesktopShellNav3.kt` (`desktopBack`, the shortcuts)
- `docs/navigation.md` (the navigation map)
- `androidx.navigationevent` 1.1.1 — `NavigationEventDispatcher`, `NavigationEventProcessor`
- `androidx.activity` 1.13 — `BackHandler`, `BackHandlerCompat`
- `androidx.navigation3` 1.2.0 — `NavDisplay`, `NavigationEventHandler`
- Issue [#3274](https://github.com/gazon1/sing/issues/3274) — the research this records
- Issue [#3292](https://github.com/gazon1/sing/issues/3292) — the predictive-back gap
