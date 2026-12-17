---
title: 'A draft payload that cannot be read is dropped, and the shape is checked in'
date: 2026-12-16
status: accepted
tags: ['drafts', 'serialization', 'tasks']
issue: '#3616'
---

# A draft payload that cannot be read is dropped, and the shape is checked in

## Context

A draft is stored as a JSON string under a key of the preferences `DataStore`,
written and read with `StableJson` (`ignoreUnknownKeys = true`,
`encodeDefaults = true`, `classDiscriminator = "_type"`).

The shape of that JSON is a contract with every build that wrote one. A person who
typed a task and closed the app keeps that text; a build that cannot read the
payload takes it away, and nobody is told.

Two things were not stated anywhere:

- **Nothing checked that an older payload still reads.** The tests that existed
  round-tripped a draft the *current* build had written, which says the current
  shape reads back — a thing that was never in doubt.
- **Nothing said what happens to a payload that cannot be read.** The decoder throws
  on a payload it cannot parse, and `DataStoreDraftStore.load` catches it and
  answers null. That is the behaviour, but it was the behaviour of a `runCatching`
  in a port, not a decision anybody had made.

## Idea

1. Check in a payload that an older build wrote, and read it with the production
   decoder — `TaskDraft.serializer()` over `StableJson`, not a decoder of the
   test's own making.
2. State the policy for a payload that cannot be read, and test it.

## Decision

**The fixture.** `shared/src/jvmTest/resources/drafts/task-draft-legacy.json` is a
draft as it was written before the rich editor, the estimate row, the checklist and
the attachments existed. It is read with `TaskDraft.serializer()` over `StableJson`,
and the test says what survives it:

- the fields the payload carries keep their values;
- the fields it does not carry get their **defaults** — every field the draft has
  gained since has a default, and a build that reads an old payload must not invent
  a value for a field that was not there;
- a field the payload carries and this build does not know is **ignored**: the
  decoder tolerates it, so a build that adds a field does not make the drafts of
  the older builds unreadable.

**The policy.** A payload that cannot be decoded is **dropped**:

- `load` answers null — not an empty draft, not an exception;
- the editor opens with an empty draft, and the person can type the text again;
- nothing outside the preferences `DataStore` is touched: the drafts live beside
  the settings, outside the database, so a payload that cannot be read cannot have
  reached the database either, and a broken draft never becomes a broken row.

A payload that names a value this build does not know — a priority that no longer
exists — is dropped by the same rule. Reading it as something else would restore a
draft the person never wrote; dropping it costs the person the text of one draft,
which they can type again.

Two more payloads are checked in beside the legacy one, so that the policy is read
as files rather than as strings in a test: `task-draft-malformed.json` (not JSON)
and `task-draft-unsupported.json` (a priority this build does not know).

## Rationale

The draft is a convenience, not a record. It is the text of a form that was not
finished; the task it becomes is the record, and that one is written to the
database under the profile it belongs to. Failing a person over a form they did not
finish — an error dialog on the way into the editor — costs more than the draft.

The alternative (a payload that cannot be read becomes an error the person sees)
would also make the drafts a place where a build's own history can break a screen,
and the error would arrive at the worst moment: the editor is opening.

The fixture is checked in rather than written in the test for the same reason the
shape is a contract: a payload in a file is a payload a person can look at, and a
payload written in a test is a payload that changes when the test is edited.

## Consequences

- A build that renames or retypes a draft field must keep the old payload readable,
  or say in the fixture that it does not. The fixture is the check: it fails to
  decode, and the test says so.
- The draft's fields keep their defaults forever, unless a field is removed — a
  removed field is simply ignored by the decoder, and the fixture keeps reading.
- The policy is now stated, so a future change to it is a change to this decision
  and not a change in a port's `runCatching`.
- Nothing about the storage changed: the same keys, the same `DataStore`, no new
  dependency, and no schema of the database's own.

## Links

- `shared/src/jvmTest/resources/drafts/task-draft-legacy.json` — the checked-in payload
- `shared/src/jvmTest/kotlin/com/singularity/todo/feature/tasks/TaskDraftPersistenceTest.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/draft/DataStoreDraftStore.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/serialization/StableJson.kt`
- Issue #3616
