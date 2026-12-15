---
title: "The preview samples live with the feature whose types they name"
date: 2026-12-14
status: accepted
tags: [architecture, preview, features]
issue: "#2442"
---

# The preview samples live with the feature whose types they name

## Context

One `PreviewSamples` object held the sample data of every feature: the task, the
project, the tag, the note, the reminder, the attachment, the checklist item, the
saved agenda view, the profile — plus the `now`, `today` and `userId` every one
of them was built from. It sat in the module-level package
`com.singularity.todo.preview` and it was `internal`, so it was visible to the
whole module and to nothing outside it.

Two things were wrong with it.

**The dependency ran the wrong way.** A preview of a *task* imported a file that
also built *projects*, *tags*, *reminders*, *attachments*, *checklist items*,
*saved agenda views* and *profiles*. Every preview of every feature therefore
depended on the sample data of every other feature, and the file that drew one row
could not be read without reading the sample data of nine features.

**The file was not one subject.** It was a file of builders named after types
that live in nine different features, and the only thing the builders had in
common was that they were sample data. The result was a package that no feature
owned and every feature depended on.

## Idea

1. **Leave it.** One file of sample data is one place to look.
2. **Split it by feature.** Each feature's builders live with that feature; the
   values they share stay in the module-level package.
3. **Split it by layer.** One package for the models, one for the fixtures.

## Decision

**Option 2 — the samples live with the feature whose types they name.**

```
com.singularity.todo.preview                  PreviewFixtures   (now, today, userId)
com.singularity.todo.feature.tasks.preview    TaskPreviewSamples
com.singularity.todo.feature.projects.preview ProjectPreviewSamples
com.singularity.todo.feature.tags.preview      TagPreviewSamples
com.singularity.todo.feature.notes.preview     NotePreviewSamples
com.singularity.todo.feature.reminders.preview ReminderPreviewSamples
com.singularity.todo.feature.attachments.preview AttachmentPreviewSamples
com.singularity.todo.feature.checklist.preview ChecklistPreviewSamples
com.singularity.todo.feature.agenda.preview    AgendaPreviewSamples
com.singularity.todo.feature.profile.preview   ProfilePreviewSamples, PreviewProfileRepository
```

The split is by the types the builders name, not by the screens that draw them.
`TaskPreviewSamples.taskDetailUi` names a project, tags, checklist items and
reminders, and it stays with the tasks: it is the sample of the *task detail
screen*, and the screen is the thing that owns the rows around the task.

What spans the features stays in the module-level package: a clock, a day and an
owner are not one feature's business, so `PreviewFixtures` keeps `now`, `today`
and `userId` and nothing else.

`PreviewProfileRepository` moves with the profile samples: it implements the
profile port, and a port implementation belongs with the feature that owns the
port, not with a package of sample data.

## Rationale

The rule the split follows is the one the rest of the module already follows: a
package owns the types it names, and a feature owns its own vocabulary. A
`@Preview` of a task row now depends on the task samples and on nothing else,
and a feature can be deleted — with its samples — without touching another
feature's file.

The alternative — one file of sample data — was convenient to write and
expensive to read: every change to a domain type was a change to a file that
held nine features' samples, and the file's own package declared no ownership
of anything it built.

The values that stay in `PreviewFixtures` are the ones that are *not* a feature's
business. `now` and `today` are facts about a render pass, and `userId` is the
owner every row belongs to; a feature's builder asks for them, and no feature
owns them. Splitting those as well would have made every builder depend on nine
other packages to read a timestamp — the dependency the split was meant to
remove.

## Consequences

- **`com.singularity.todo.preview.PreviewSamples` is gone.** It held the builders
  of nine features and now holds only the values they share.
- **Each feature's samples live under that feature.** A preview imports the
  samples of the feature whose types it draws, and nothing else.
- **`PreviewProfileRepository` moved** to
  `com.singularity.todo.feature.profile.preview`, with the profile samples it serves.
- **The three content-state mappers are pinned by tests.** The notes, tags and tag
  groups screens each project their own state into the shared `ContentState`, and
  each projection is now `internal` and has its own test: a branch that was
  dropped, or an error code that changed, fails a test instead of quietly saying
  something else on a screen.
- **The previews still render the same data.** The values are unchanged; only
  the file they live in changed.

## Links

- Issue #2442 — the preview fixtures, split per feature, and the pinned mappers.
- `shared/src/commonMain/kotlin/com/singularity/todo/preview/PreviewFixtures.kt` —
  the values that span the features.
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/*/preview/` — the
  per-feature samples.
- `shared/src/commonTest/kotlin/com/singularity/todo/feature/notes/presentation/screen/NotesContentStateTest.kt`
  — the pinned notes projection.
- `shared/src/commonTest/kotlin/com/singularity/todo/feature/tags/TagsContentStateTest.kt`
  — the pinned tags projection.
- `shared/src/commonTest/kotlin/com/singularity/todo/feature/tags/presentation/screen/TagGroupsContentStateTest.kt`
  — the pinned tag groups projection.
