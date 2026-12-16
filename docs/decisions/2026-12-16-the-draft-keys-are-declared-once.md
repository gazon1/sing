---
title: 'The draft keys are declared once, and the decision about them is part of it'
date: 2026-12-16
status: accepted
tags: ['drafts', 'profile', 'tasks']
issue: '#3617'
---

# The draft keys are declared once, and the decision about them is part of it

## Context

The task editor restores its draft from one of four keys. Those keys were named in
two places that had to agree:

- `TaskDraftKeys` held the four key strings as constants — the names the app uses;
- `TaskDraftKeys.EDITOR_RESTORE_PREFIXES` held the prefixes a profile reset clears
  — the same four names, written out a second time.

Two lists of the same thing drift. A key that reaches the first list and not the
second is a draft that survives a profile reset: the user believes the profile is
empty, and the next editor restores the text the reset was supposed to take. The
drift is silent — nothing fails, a draft simply comes back.

The check that guarded it read the two lists off the same object, by reflection over
its fields, and asked whether the writers' keys were inside the cleanup's prefixes.
That check was worth having — but it could only be as good as the two lists, and it
read the *writers* out of the constants and the *cleanup* out of the other list,
which is the only thing that made it worth having at all.

## Idea

1. Name the keys in one place, and let everything else read them from there.
2. Say, in the same place, what a profile reset does with each key — so that a key
   cannot be added without someone deciding what happens to it.

## Decision

`EditorDraftKey` is an enum, and it is the declaration:

```kotlin
enum class EditorDraftKey(
    val key: String,
    val clearedOnProfileReset: Boolean,
) {
    TaskCreate("task_create_draft", true),
    AgendaSectionPrefix("section_create_draft_", true),
    CalendarMultiDate("calendar_create_draft", true),
    AgendaMultiDate("agenda_multi_date_draft", true),
}
```

`TaskDraftKeys` keeps the names the app's own code uses — `TASK_CREATE`,
`AGENDA_SECTION_PREFIX`, `CALENDAR_MULTI_DATE`, `AGENDA_MULTI_DATE`,
`agendaSection(sectionId)` — and each of them is the declaration read out. The
cleanup list is read off the declaration as well:

```kotlin
val EDITOR_RESTORE_PREFIXES: List<String> =
    EditorDraftKey.entries.filter { it.clearedOnProfileReset }.map { it.key }
```

The flag has **no default**. A key that does not say what a profile reset does with
it is a key the compiler refuses: the decision cannot be forgotten, and it cannot be
made by accident, and it is made in the one place the key is named.

The key names are unchanged — they are the names the drafts are stored under, on the
user's disk, and a rename is a lost draft. The test pins them.

## Rationale

The declaration is the one place a draft key exists. Everything else — the screens
that write a prefill draft, the editor that restores it, the reset that clears it,
the instrumented harness that empties it — reads it from there.

The flag is what makes the declaration a declaration and not a list of strings. A
key that the reset does not clear is a real case: a draft that belongs to the app
rather than to a profile. Today no key is in that case, and that is the point: the
decision is made once, in the open, instead of being the difference between two
lists that happen to agree.

`TaskDraftKeys` stays because the app's code says `TaskDraftKeys.TASK_CREATE` in
twenty places, and renaming those to `EditorDraftKey.TaskCreate.key` would be
churn that changes nothing. The names it holds are the declaration read out — they
are not a second copy of it.

## Consequences

- `TaskDraftKeys.TASK_CREATE` and the other names are `val`s, not `const val`s: a
  value read out of an enum is not a compile-time constant. `TaskCreateDeps.DRAFT_KEY`
  and the desktop graph test's `EDITOR_KEY` follow them.
- A new draft key is one enum entry, and the compiler asks for its decision.
- The reset's cleanup cannot drift from the declaration: it is read off it. The
  test that watches the reset — a draft written under every declared key, the reset
  run, every key the declaration clears empty afterwards — is what says the
  derivation holds, and it fails if a key is declared and the reset does not take it.
- A key that the declaration does not clear survives the reset, and that is the
  decision the declaration made.
- No framework: an enum and a derived list. There is no registry, no plugin and no
  registration step.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/domain/model/TaskDraftKeys.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/application/profile/ProfileContentResetCoordinator.kt`
- `shared/src/jvmTest/kotlin/com/singularity/todo/feature/tasks/domain/model/EditorDraftKeyTest.kt`
- `shared/src/jvmTest/kotlin/com/singularity/todo/application/profile/ProfileResetReachesTheWholeProfileTest.kt`
- Issue #3617
