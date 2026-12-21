---
title: "A title that is being cut short is not written"
date: 2026-12-11
status: accepted
tags: [tasks, draft, maestro]
issue: 3435
---

## Context

The task detail writes the title the person is typing through a debounce: the
keystrokes land in the draft at once, and the write to the repository follows
when the person pauses. A blank title is refused — a title of spaces is a title
with no name — and the draft goes back to the title the repository last
accepted.

That refusal is the last step of a longer chain, and the chain has a hole in
it. The person who empties the title to type a new one deletes it character by
character, and the debounce fires between the deletions: every pause in the
erasure writes the title as it stands at that moment. The repository accepts
"RenameM", then "Rename", then "R" — and the last accepted title is what the
blank title is refused back to. The task ends up called "R", and the field
shows "R" too, so the two agree and nothing looks broken.

The Maestro flow `tasks/09-rename-empty` caught exactly this on the night of
2026-12-10: it emptied the title of a task called "RenameMe" and waited for
the field to show "RenameMe" again. The field showed "R" — the last
character standing. The erasure had taken six point nine seconds, roughly
eighty-six hundredths of a second per character, so the debounce had time to
fire between every one of them.

The defect is in the product, not in the flow: the flow asked for the title the
task had, and the task lost it because the person was on the way to typing a
new one.

## Idea

- **A.** Keep the debounce as it is and make the draft remember the title it
  should go back to, separately from the title the repository holds.
- **B.** Do not write a title that is only the stored title with its end cut
  off. The write waits for the title to become something else.
- **C.** Make the flow erase the title faster, so the debounce cannot fire
  between the deletions.

## Decision

**B.** The debounced write of the title does not carry a title that is a
strict prefix of the title the row holds. The flush — the write the leaving of
the screen asks for — carries it.

The description is not touched by this rule: it has no name to lose.

## Rationale

- **The repository must not hold a name nobody chose.** "R" is not a title
  the person wrote; it is the last character standing while they were erasing.
  Writing it is not a faithful record of an edit, and the blank title that
  ends the run is refused — so the person is left with the mangled name
  instead of the one they had.
- **A fixes the symptom and keeps the hazard.** The revert target of **A**
  has to be a title the repository never accepted, or the restore is a write
  the write conditions refuse; and the write of the partial title it is
  meant to undo is already on its way. Two writes of one row, in an order the
  person did not ask for, is a harder thing to get right than not making the
  write.
- **C optimises the measurement.** The speed of an erasure is the host's
  business: the same flow took six point nine seconds on the night run and
  well under a second on an idle machine. A rule that says "erase faster"
  makes the product's behaviour depend on how fast the keyboard is.
- **The prefix is the honest test.** A title the person wrote from scratch
  that happens to be shorter is a new name, and it is written like any other
  name. Only the *end* being cut off tells a trimming from a name.
- **The flush keeps the edit.** The cost of **B** is that a shortened title is
  written when the person leaves the screen rather than while they type. That
  is the right side of the trade: the title the person meant to shorten is
  kept, and the titles they passed through on the way are not.

## Consequences

- The empty title is refused back to the title the row holds, and the row
  still holds it: the task keeps its name while the person erases it, and the
  name comes back when the erasure ends in a blank.
- A title that is shorter than the stored one and is not its prefix — a name
  deleted in the middle, a name written from scratch — is written by the
  debounce as before.
- The debounce holds back a trimmed title, so the edit is written when the
  screen is left. The flush is the last chance the edit has, and it takes it.
- `tasks/09-rename-empty` is the flow that proves it: it empties the title and
  waits for the title the task had.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/viewmodel/slot/TaskDraftSlot.kt`
  — `writeCurrentDraft` and `isTrimmedTitle`
- `shared/src/commonTest/kotlin/com/singularity/todo/feature/tasks/presentation/viewmodel/slot/TaskDraftSlotTest.kt`
  — the three cases: not written, refused back, written on the flush
- `Maestro/flows/tasks/09-rename-empty.yaml` — the flow that found it
- gazon1/sing#3435
