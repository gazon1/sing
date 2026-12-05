---
title: "A generic row update may not change the cross-references"
date: 2026-12-05
status: open
tags: [tasks, repository, architecture]
issue: "#3334"
---

# A generic row update may not change the cross-references

## Context

`TaskRepository.update` and `TaskRepository.updateWith` are the generic writes of
a task row. They take a whole `Task`, and a `Task` carries three things that are
not in the row itself:

- the **tags** of the work, in the tag cross-ref table;
- the **blocking edges** of the work, in the dependency cross-ref table;
- the **follow-up edges** of the work, in the same table.

They live in tables of their own because they are shared: a tag of a task is a
tag of the work, and an edge of a task is an edge between two works.

Neither generic write carries them. The write path says so in as many words:
`TaskWriterRepositoryImpl.writeTask` writes the row, and the row does not hold
the tags or the edges. The cross-references have their own operations —
`setTags`, `addTags`, `removeTags`, `setDependencies` — and those write them.

So a caller that changed the tags of a row and wrote it back through `update`
or `updateWith` got a success and a row with the old tags: the write did not
carry the tags, and nothing said so. The caller believes the work was
retagged; the work is not. The same hole stood for the edges: a caller that
wired a prerequisite through the generic write got a success and no edge.

The hole was quiet in both directions. There was no error, and there was no
change either — and a caller cannot tell the difference between "the write did
not carry this" and "there was nothing to carry" without reading the row again.

## Decision

The generic row updates refuse a cross-reference they would not write, and
the rule lives in the domain, in one place both sides of the boundary call.

- `TaskCrossRefDecisions.requireCrossRefsUnchanged(before, after)` is the rule
  for a read-modify-write. The transform saw the row *with* its
  cross-references, so a difference is a change the caller decided — and the
  generic write is not the operation that carries it. The tags are compared
  as a set: the same tags in another order are the same tags.
- `TaskCrossRefDecisions.requireNoCrossRefClaim(before, after)` is the rule for
  a whole-row write. A whole-row write is handed a row the caller holds, and
  the caller may have read that row through a read that does not load the
  cross-references — such a row carries no tags and no edges, and their
  emptiness says nothing about the work. So an empty field is not a claim:
  it is the absence of one, and the write leaves the cross-references as they
  are. A field that carries something is a claim, and a claim that differs
  from the truth is refused.
- The row the comparison is made against is read *with* its cross-references
  (`freshTask`), inside the transaction that writes the row. A comparison made
  against a row that was read without them would read the emptiness of an
  unloaded table as a change of the work.
- The refusal names the operation that does write them — `setTags` and
  `setDependencies` — so the caller is told where to go, not only that it
  failed.
- A refused write leaves nothing behind: not the row, not the cross-references,
  not the patch in the sync outbox. The refusal happens before the write, so
  the transaction that was opened for it commits nothing.
- The fake answers the same questions through the same functions, so a test
  written against the fake holds the production code to the same rule.
- The fake keeps the cross-references of a row it writes, because the
  production write leaves them alone. The fake stores them in the row, so a
  row that was written without them would lose them here and keep them there.

The port says the same in its KDoc: the generic updates are row-level updates,
and the cross-references are not part of the row.

Two writers are deliberately left alone:

- the remote write (`TaskRepository.upsert(TaskDocument)`) applies a row that
  arrived from another device, and the document has a contract of its own —
  it says what it carries, the cross-references included;
- the batch write (`TaskRepository.updateAll`) writes several rows at once and
  is left as it was, so the change this decision makes stays reviewable on
  its own.

## Rationale

- The rule lives in the domain and both writers call it. A rule checked in one
  writer and not in the other is a rule the tests do not hold the production
  code to.
- The emptiness of a cross-reference table is not a claim about the work. A
  caller that read a row through `get()` — a read that does not load the
  cross-references — holds a row without them, and refusing that row would
  make the generic update unusable for every caller that reads before it
  writes.
- The refusal is a refusal, not a silent success. "The write did not carry
  this" and "there was nothing to carry" are different answers, and the
  caller has to be able to tell them apart.
- The comparison is made against the row as the database holds it *now*,
  inside the transaction that writes the row — the same rule the read of the
  row itself follows.

## Consequences

- A caller that changed the tags or the edges of a row and wrote it back
  through `update` or `updateWith` gets a failure that names `setTags` or
  `setDependencies`, instead of a success that did not happen.
- An ordinary edit of a tagged task is an ordinary edit: a whole-row write
  that carries the tags it has, or none at all, is allowed.
- A whole-row write that carries no cross-references leaves them as they are,
  in the fake as well as in production.
- The generic row update reads the row with its cross-references in the
  whole-row path as well — one more read inside the transaction that writes
  the row.
- The contract test runs against both implementations — the fake and the Room
  one — so the two answers are held to the same question.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/domain/logic/TaskCrossRefDecisions.kt` —
  the two rules.
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/data/TaskWriterRepositoryImpl.kt` —
  the guarded whole-row write and the guarded read-modify-write.
- `shared/src/commonMain/kotlin/com/singularity/todo/test/fakes/FakeTaskWrites.kt` —
  the fake that answers the same questions the same way.
- `shared/src/jvmTest/kotlin/com/singularity/todo/feature/tasks/TaskCrossRefWriteContractTest.kt` —
  the cross-reference contract, run against both implementations.
- `docs/decisions/2026-12-03-a-generic-update-may-not-change-a-series-membership.md` —
  the membership, which the generic update holds to in the same way.
- `docs/decisions/2026-12-05-the-row-update-asks-which-row-the-work-is.md` —
  the row that says what the work is, and the read with the cross-references
  it needs.
