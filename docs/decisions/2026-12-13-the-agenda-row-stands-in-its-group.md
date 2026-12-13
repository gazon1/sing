---
title: "The agenda's rows stand in their group, and the group's closure says how deep"
date: 2026-12-13
tags: [agenda, tasks, rendering]
status: accepted
---

## Context

A task may hang under another task. The agenda draws a task's child indented
under its parent — but it decided that from the task alone:

```kotlin
indentLevel = if (task.parentTaskId != null) 1 else 0
```

Two things are wrong with it.

**The indent was never drawn.** The row the agenda builds carries the level in
`TaskUi.indentLevel`, and the row component takes its own `indentLevel`
parameter — the agenda passed neither, so every agenda row sat at the left
margin and the field was written and never read.

**The level said nothing about the group.** A child whose parent is in another
section — the parent is due tomorrow, the child has no date of its own — is a
row on the screen with no row above it to be nested under. It was still
indented, and the rows of one group were in whatever order the task list
happened to hold them: a child could be drawn above its own parent.

The section is a *group* of tasks, and a group here is recursive: the closure
of a group is the task that heads it and, at every depth, the tasks under it.
The closure was never computed, so the agenda had no answer to "where does this
row stand?".

## Idea

Two ways to give the row its place.

1. **The task decides.** Keep the parent link as the only input, and accept
   that a child whose parent is elsewhere is indented under nothing.
2. **The section decides.** Close the group over the section: the rows of a
   section are walked as a tree, the head of the group first, and every row
   knows how many of its ancestors are in the same section. A child whose
   parent is in another section is the head of a group of its own.

## Decision

**2. The section decides.** `AgendaGroupClosure` closes the group over the
section's rows, and the evaluator uses it for every section:

- the rows of a group stand together — the task that heads the group first,
  its children after it, and each child's own children after it;
- a row's depth is the number of its ancestors that are in the same section,
  so a child of a child is two levels down and the row is drawn that deep;
- a child whose parent is in another section is a root: there is no row on the
  screen to be nested under, and it is drawn at the margin;
- the rows that are in no group keep the order they came in with.

The depth reaches the screen: the agenda passes it to the row component, which
indents the row by a level per depth.

The closure is computed over the **section's** rows, not over the whole task
list. The task list says who hangs under whom; the section says which of those
relations the screen can show.

The section that is closed over is the one the screen really shows: a
date-grouped section is split into one group per period **before** the closure
is computed. Closing the group over the whole section and splitting afterwards
left a child indented under a parent that had fallen into another period — a
row drawn under a row that is not next to it. A row may only be nested under a
row that is in the same displayed group.

## Rationale

**Why the section and not the task.** A parent link is a fact about the task;
the place of a row on the screen is a fact about the screen. The parent of a
row that is in another section is not on the screen, so the row is not nested
under it. Answering with the task alone indents rows under rows that are not
there.

**Why the group is closed over the section.** The group is what the user reads
as one thing: a task and the work under it. A list that shows the child far
away from the parent is two lists, not one group — and the rows of one group
have to stand together for the list to read as a list.

**Why a cycle does not hang the agenda.** The parent link is a tree by rule —
a task with a parent may not become a parent itself — but that rule is
enforced on writes, and data that arrived from a backup or an import was never
checked. A traversal that followed a cycle would never end, so the walk
remembers the rows it has visited and stops there: the rows of a cycle are
shown as roots rather than taking the screen down with them.

**Why a cycle keeps its descendants.** A cyclic row is a row whose place in
the screen is ambiguous; the rows *under* it are not. The walk treats a cyclic
row as the head of a group and walks its children like any other descendant,
so a task whose parent is part of a cycle still reaches the screen. Dropping
the descendants of a cycle is a silent loss of a task: nothing on the screen
would say that the task is there but not shown.

**Why the walk is iterative.** The rows come from a backup or an import, and
nothing guarantees that the tree they describe is shallow — a cycle alone is
enough to make a recursive walk run until the stack runs out. The walk keeps
its own stack of rows to visit, so a deep group costs memory and not a
`StackOverflowError` that would take the screen down with it.

**Why every row comes back exactly once.** The answer is a picture of the
section, and a row that is missing from it is a task the user cannot see. The
walk therefore counts its rows by their place in the list rather than by their
identity, and every row that came in is added to the picture once.

**Why the depth is a number and not a flag.** The rule that a task may not
become a parent is a rule on writes, not a promise about the data. The closure
counts the ancestors that are on the screen, so a deeper group is drawn as
deeply as it is, whatever the rule says.

## Consequences

- The agenda's rows are ordered by their group: a group's members stand
  together, and the rows that are in no group keep the order the task list
  held them in.
- `AgendaRowItem` carries the depth of the row, and `TaskUi.indentLevel` is
  read by the row component for the first time — it was written and never read.
- A child whose parent is in another section is drawn at the margin, not
  indented under nothing.
- The closure is pure and in the domain: `AgendaGroupClosure` is a function of
  a section's rows, and the evaluator is the only caller that knows which rows
  a section holds.
- The section's membership does not change: a task stays in the section its
  selector matched, and the group only decides the order and the depth of the
  rows that are there.
- The closure is closed over the *rendered* section, so a date-grouped section
  nests a row only under a row that is in the same period.
- A cycle does not hide the tasks under it, and the walk is iterative: an
  imported tree of any depth is walked without recursion.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/feature/agenda/domain/logic/AgendaGroupClosure.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/agenda/domain/logic/AgendaEvaluator.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/agenda/presentation/state/AgendaUiState.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/components/list/TaskRowFlat.kt`
- ADR `2026-09-08-task-1-level-subtasks` — the rule that a task may not become a parent
