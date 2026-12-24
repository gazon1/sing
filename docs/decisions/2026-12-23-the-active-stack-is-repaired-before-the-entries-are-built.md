---
title: "The selected tab keeps the display: the active stack is repaired before the entries are built"
date: 2026-12-23
status: accepted
tags: [navigation, nav3, shell, lifecycle]
---

# Context

`Nav3State.toDecoratedEntries()` flattens the back stacks that are in use into the
flat list of entries `NavDisplay` draws from. Two things can break that flattening,
and they break it in different ways.

The tree is empty: every stack holds nothing. The flattened list is empty, and
`NavDisplay` throws `IllegalArgumentException: entries cannot be empty` on an empty
list. The old code had a fallback for it — reseed the start stack and return its
entries — but the fallback ran *after* the entries had been built, so it returned the
empty list it was given, and the shell crashed instead of recovering.

The tree is not empty but the ACTIVE stack is: the user is on a tab other than the
start tab, that tab's stack holds nothing, and the start stack still holds its own
route. `getTopLevelRoutesInUse()` returns both routes, the flattened list ends with the
START tab's entries, and the all-empty fallback never runs. The display draws the
start tab while the user is on another one: the wrong screen, silently.

Both shapes have the same cause: the conversion decided what to draw from the stacks
as they were, and the repair of a broken stack came after that decision.

# Idea

The conversion repairs the stack it is about to draw from, and it does so before it
builds the entries. The stack that is repaired is the ACTIVE one, and it is reseeded
with the active route — so the route the state says is selected and the stack that is
drawn from are the same route. The start route is the last resort, used only when the
active route has no stack at all.

# Decision

**`Nav3State.toDecoratedEntries()` repairs the active stack before it builds the entries: an empty active stack is reseeded with the active route; the start route is reseeded only when the active route has no back stack at all.**

- The repair happens *before* `rememberDecoratedNavEntries` runs, because the entries
  are built from the stacks as they are at that moment. A stack repaired afterwards
  would leave the display with the empty list it was already given.
- The active stack is reseeded with `topLevelRoute`, not with `startRoute`: the route
  the state says is selected and the stack that is drawn from must agree, or the
  display shows a tab the user did not choose.
- The start route is the fallback for a state that has no renderable active entry at
  all — the active route has no stack. It never overrides a selected tab that can be
  recovered.
- A stack that is not empty is left alone, malformed or not. The conversion is not the
  place to decide that a stack holds the wrong route.
- The blank-tree diagnostic still fires for the genuinely blank tree: the report is
  built before the reseed changes the answer, and recorded from a `SideEffect`, so a
  discarded composition cannot log a state that is already gone.
- The `NavDisplay` invariant is unchanged and stays hard: the conversion returns a
  non-empty list whenever a top-level route can be recovered.

# Rationale

- The rendering invariant is about what the user sees, and the conversion is the only
  place that knows which stack the display is about to draw from. Repairing the stack
  there keeps the route and the entries in agreement by construction.
- The repair belongs before the entries are built because the entries are derived from
  the stacks. Any repair after that point is a repair of something the display no
  longer looks at — which is exactly how the empty tree kept crashing.
- The active route wins over the start route because the user chose it. The start
  route is a last resort, not a default: a shell that always falls back to the start
  tab is the wrong-tab bug in another shape.
- A malformed stack is left alone because the conversion cannot know what the stack
  was meant to hold. The screens in it are the ones that know.

# Consequences

- An empty tree no longer crashes the shell: the start stack is reseeded and the
  display gets a screen.
- An empty active tab no longer shows the start tab: the active tab is reseeded and
  the display draws it.
- Tab switching, reselect, deep links and Back are unchanged — the repair touches only
  a stack that is empty, and only at conversion time.
- The repair mutates the stack, so the state of a tab that was emptied is not restored
  by itself: the tab shows its own route from then on.

# Links

- `shared/src/commonMain/kotlin/com/singularity/todo/feature/nav/Nav3State.kt` — the
  conversion and the recovery.
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/nav/NavEntryDecorators.kt` —
  the decorators every graph applies.
- `desktopApp/src/jvmTest/kotlin/com/singularity/todo/feature/nav/Nav3StateEntryConversionTest.kt` —
  the mounted display, the empty tree and the empty active tab.
- `docs/decisions/2026-09-27-nav3-startroute-invariant.md` — the start route and the
  stacks it needs.
- `docs/decisions/2026-09-14-nav3-vm-store-decorator-fix.md` — the per-entry
  ViewModel store the decorators hand to every entry.
