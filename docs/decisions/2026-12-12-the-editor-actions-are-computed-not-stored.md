---
title: "The editor's action lists are computed, not stored"
date: 2026-12-12
tags: [editor, kotlin, initialization, architecture]
status: accepted
---

## Context

`EditorAction` is a sealed interface with a companion object, and the companion
held the toolbar's two lists — `primary` and `overflow` — as stored `val`s.

That is a static field of the companion, and the companion is a static field of the
interface. Kotlin puts the companion instance in the interface's `<clinit>`, and
the interface's `<clinit>` runs when the interface is initialised — which happens
*while* one of the `data object`s is being initialised, because a `data object`
implements the interface, and the JVM initialises a super-interface that declares a
default method before the class that implements it.

So the order matters:

1. The process touches `EditorAction.H1` first.
2. `H1.<clinit>` runs; `H1` is a subclass of the interface, so `EditorAction.<clinit>`
   runs first, inside it.
3. `EditorAction.<clinit>` creates `Companion`; `Companion.<clinit>` evaluates
   `overflow = listOf(H1, H2, H3, …)`.
4. `H1.INSTANCE` is read — but `H1.<clinit>` is still in progress on this thread, so
   the field has not been assigned yet, and the read yields `null`.
5. The stored list now holds `null` where `H1` belongs, for the rest of the process's
   life.

The toolbar then offered a null action and crashed on it:
`NullPointerException: Parameter specified as non-null is null: … toolbarButtonFor,
parameter action`.

The order of the first touch is not a property anyone can know: it depends on which
test runs first, on class-loading order, and on what the platform happens to touch
before the toolbar. The test suite saw it as three intermittent failures in
`EditorSessionLinkTest` and `EditorToolbarButtonsTest` — failures that appeared and
disappeared between runs of the same code.

The same shape has bitten the project before: a static initializer that reads a
class that is still being initialised is a cycle, and the cycle is broken by the
order rather than by the code.

## Idea

**A lazily initialised holder.** Move the lists into a separate object whose
`<clinit>` runs only when the list is first read. The cycle would still exist —
reading the list still reads `H1.INSTANCE` — but by then `H1` is initialised, so
the read is safe. The holder costs a class and a nullable field, and it leaves the
cycle in place for anyone who reads the list from inside another `<clinit>`.

**A mutable list, filled after the fact.** Keep the stored field, but let the list
be built lazily and defensively: `listOfNotNull(Bold, Italic, Underline)`. This
hides the symptom — the null is dropped — and leaves a list of 12 actions where 13
were meant, with no error and no signal about which one went missing.

**Compute the list on every read.** The lists are derived from the objects, and
the objects are constants: a getter that builds the list has no static field, so
there is no back edge from the companion to the objects it names, and there is no
cycle to break. The companion's `<clinit>` stops reading any action's `INSTANCE`,
and the first read of the list happens when a caller asks for it — by which time the
actions are initialised, whatever order the process touched them in.

## Decision

`EditorAction.primary` and `EditorAction.overflow` are computed properties
(`get() = listOf(…)`), not stored ones.

The companion holds no static field that names the action objects, so the
initialisation graph of `EditorAction` has no cycle: nothing in the companion's
`<clinit>` reads an action object's `INSTANCE`.

`EditorActionsInitializationTest` pins this. It loads the classes in a class loader
of its own — the cycle is a property of class initialisation, and initialisation
happens once per loader, so the order cannot be replayed in the loader that already
initialised the classes — touches `H1` first, and then reads both lists and asserts
that they are complete and hold no null.

## Rationale

A stored field of an object's companion is a static initializer that runs inside
another class's initialization. Whether it reads a fully initialised class depends
on the order of first touch, which is exactly the kind of hidden state that makes a
codebase flaky. Computing the list removes the *field*, and with it the possibility
of a static read of a class that is still initialising.

The cost is a list allocation per read, which is irrelevant here: the toolbar reads
the lists once per composition, and the lists have three and thirteen elements.

The alternative that hides the null (`listOfNotNull`) is worse than the bug: it
turns an immediate, loud failure into a quiet list that is missing an action, and
the missing action would be found by a user rather than by a test. The lazy holder
leaves the cycle in the code and only moves it.

The regression test uses a fresh class loader because the defect is invisible in the
loader that already holds the classes: once `EditorAction` is initialised, the
companion's field holds whatever the first touch produced, and no later order can
change it. The test therefore reproduces the *order*, not just the value.

## Consequences

- The toolbar's action lists are always complete, whatever the process touched first.
- `EditorAction`'s companion holds no static back edge to the action objects.
- Reading `primary` or `overflow` allocates a list. Nothing else in the codebase
  depends on identity of these lists.
- The same pattern applies anywhere else in this codebase that a companion holds a
  stored collection of `data object`s: the read must not happen in a static
  initializer of a class that those objects can trigger.
- A future action is added to a list by editing the list, and the list is still
  exhaustive over the actions: the toolbar's `when` over `EditorAction.Target`
  remains the place where a new action has to say what it needs.

## Links

- Issues #3501, #3502, #3503, #3504 in `gazon1/sing`.
- `docs/decisions/2026-12-12-the-rich-text-engine-lives-behind-one-package.md`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/rich/EditorAction.kt`
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/ui/rich/EditorActionsInitializationTest.kt`
