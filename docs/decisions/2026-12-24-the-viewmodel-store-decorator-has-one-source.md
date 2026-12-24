---
title: "The ViewModel-store decorator has one source: the outer shell and the nested graphs share it"
date: 2026-12-24
status: accepted
tags: [navigation, nav3, compose, lifecycle]
---

# Context

Navigation 3 gives every entry of a display a ViewModel store through a decorator.
Without it an entry resolves the store of whatever is above it — the window on
Desktop, the activity on Android — and Koin keys a ViewModel by its class alone, so
the second screen of a graph silently reuses the first one's ViewModel, with the
first one's arguments. That is not a hypothesis: `NestedEntryViewModelScopeTest`
measured it on Desktop.

Two paths build a decorator list:

- the nested graphs, through `rememberAppEntryDecorators()` in
  `feature/nav/NavEntryDecorators.kt`;
- the outer shell, through `Nav3State.toDecoratedEntries()`, which called
  `rememberViewModelStoreNavEntryDecorator<NavKey>()` itself.

The same critical rule therefore had two production call sites, and the outer one
had no gate: nothing said that the outer list must keep the order
ViewModel store → caller decorators → SaveableStateHolder, and nothing said that
the nested graphs must not grow a saveable-state holder of their own.

# Idea

One source for the decorator, and one place where the outer order is written down.

# Decision

**`rememberAppEntryDecorators()` is the only production source of the
ViewModel-store decorator, and the outer path builds its decorator list from it.**

- `Nav3State.toDecoratedEntries()` calls `rememberAppEntryDecorators<NavKey>()`
  instead of creating a decorator of its own.
- The outer order stays what it was: the app's decorators, then the
  caller-supplied decorators in the order the caller gave them, then exactly one
  `rememberSaveableStateHolderNavEntryDecorator()`.
- The nested path is unchanged: `rememberAppEntryDecorators()` still returns the
  ViewModel-store decorator alone. The saveable-state holder is the outer shell's
  responsibility, and the nested graphs do not acquire one.
- The outer path still creates the ViewModel-store decorator **once** for all the
  stacks it flattens; only the source of the decorator changes.

# Rationale

- The decorator decides ViewModel ownership, and ownership is not something two
  call sites may disagree about. One source means one place to read, one place to
  change, and one place to gate.
- The outer order is not a preference. The saveable-state holder provides the
  `SavedStateHandle` the ViewModel store needs, so it has to be applied inside the
  store's scope — a list built in the wrong order is a list whose entries do not
  get their state back.
- Creating the decorator once and sharing it across the flattened stacks is what
  the code did before, and it is kept: the change is about where the decorator comes
  from, not about how many instances of it exist.

# Consequences

- The outer and the nested paths cannot drift apart: they take the same decorator
  from the same helper.
- A second call site is now a gate failure, not a silent second opinion
  (`NavEntryDecoratorSourceTest`). The gate counts the *calls* — in every
  production root, `commonMain` and the platform roots alike — and not the files
  that import the decorator: a file that calls it twice, or calls it by its full
  name, is a second call site either way. A call behind an import alias is a call
  to the function the import names: the alias renames the call, not the function,
  and the gate resolves it to the imported name.
- The nested graphs keep their own responsibility split: they scope ViewModels, the
  shell scopes saved state across tab switches.
- Nothing else moves. Route serialization, the stack policy, deep links and the
  feature navigators are untouched.

# Links

- `shared/src/commonMain/kotlin/com/singularity/todo/feature/nav/NavEntryDecorators.kt` —
  the one source of the ViewModel-store decorator.
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/nav/Nav3State.kt` — the
  outer path and its decorator order.
- `shared/src/jvmTest/kotlin/com/singularity/todo/arch/NavEntryDecoratorSourceTest.kt` —
  the gate: one source, one order, no saveable-state holder in the nested path.
- `desktopApp/src/jvmTest/kotlin/com/singularity/todo/feature/nav/NavEntryViewModelStoreIsolationTest.kt` —
  the per-entry ViewModel store, measured.
- `docs/decisions/2026-09-14-nav3-vm-store-decorator-fix.md` — the decorator
  itself.
- `docs/decisions/2026-12-23-the-active-stack-is-repaired-before-the-entries-are-built.md` —
  what the outer path builds the entries for.
