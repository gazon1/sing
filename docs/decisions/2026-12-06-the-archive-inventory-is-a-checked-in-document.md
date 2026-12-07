---
title: "The archive inventory is a checked-in document"
date: 2026-12-06
status: accepted
tags: [backup, documentation]
---

# The archive inventory is a checked-in document

## Context

The portable archive carried the account's content, and it left out three
things that were in the database: the built-in chat transcript (now decided
separately — see `2026-12-06-the-built-in-chat-transcript-is-archive-content.md`),
the pending AI proposals with their items, and the staged calendar-import
events.

The chat was an oversight. The other two were not — but nothing said so. The
code had no field for them and no comment said why, so the archive and the
database had grown apart without anyone deciding they should.

That is the state this record exists to end. The question a user asks before
handing over a file — *what is in it, and what is not?* — had no answer that
was not a reader's guess at the exporter's constructor.

The same shape already had a precedent in the repository: the profile reset
carries an inventory of the tables it does and does not reach
(`docs/architecture/wipe-inventory.md`), and a gate that fails when the
document and the schema disagree.

## Idea

1. **The exclusions live in the code as comments.** Each excluded table gets a
   comment in the exporter saying why.
2. **The exclusions live in a document.** One table per Room table, with the
   owner, the scope and the verdict.
3. **The document is checked.** A gate reads the schema and the document, and
   fails when they disagree.

## Decision

**Every table of the Room schema has a verdict in a checked-in document, and a
gate keeps the document true.**

- **The verdict says three things about a table.** Who owns the rows, whether
  the table is profile-scoped, and the verdict itself — backed up, excluded
  with a reason, reconstructible, or operational.
- **The file covers the files outside the database too.** The attachment bytes,
  the drafts, the settings, and the credentials that never travel.
- **The document is `docs/architecture/backup.md`.** The inventory is the section
  "Что несёт архив": one row per table — who owns the rows, whether the table
  is profile-scoped, and the verdict (backed up, excluded with a reason,
  reconstructible, or operational). The section covers the files outside the
  database too: the attachment bytes, the drafts, the settings, and the
  credentials that never travel.
- **The two decisions the issue asked for are recorded there.** The AI
  proposals and the staged calendar-import events are **excluded**, each with
  the reason: a proposal is a pending machine suggestion whose outcome the user
  already decided (and that outcome is in the archive as ordinary content),
  and a staged import event is a copy of the provider's event, held while it
  waits to become a task — the provider still has it, and the task the user
  made of it travels.
- **The reason the user can act on is said in the app.** The backup screen
  says what an archive carries and what it does not, next to the button that
  creates it. An exclusion the user cannot see is an exclusion the user cannot
  plan around.
- **The gate is a test.** `BackupInventoryTest` reads the exported schema and
  the document, and fails when a table of the schema has no verdict, when the
  document names a table the schema no longer has, and when a kind the archive
  carries is not a table the document backs up. The paths are declared inputs
  of the test task, so an edit of either re-runs the gate.
- **The verdict is stated twice.** Once in the document, and once in the code:
  a kind the archive carries is a kind in `BackupEntityKind` and a field in
  `BackupPayload`; a table the archive excludes has no kind at all.

## Rationale

**An exclusion nobody can see is an exclusion nobody can plan around.** A user
whose pending AI suggestions are not in the archive is not harmed — the
suggestion is a question that can be asked again — but a user who finds that out
from a document they never read is not helped at all. The document and the note
in the app are the two places the answer lives.

**The reason matters more than the verdict.** "Not backed up" is a fact; "a
proposal is a machine suggestion whose answer is already in the file" is a
reason, and it is the reason that lets the user decide whether the exclusion is
acceptable. A table that cannot be justified from the code is excluded and said
so, not guessed at — the same rule the profile reset follows.

**A document that nothing checks is a document that rots.** A table added to
the schema is not a row in a document: the sentence "the archive carries the
account's content" stays true in the prose while the code has quietly stopped
carrying something. The gate is the point — a table the schema grows is a
question the document has to answer, and the failure to answer it is a build
failure rather than a discovery on the user's new phone.

**The gate reads the code, not a copy of it.** The document is checked against
the exported schema and against the kinds the archive carries, so the three
cannot drift apart silently.

## Consequences

- Every table of schema 56 has a verdict, and every verdict is justified.
- A new table is a question the document has to answer, and the build asks it.
- The pending AI proposals and the staged calendar imports are excluded on the
  record, in the document, and in the app.
- The operational tables — the sync cursors, the queues, the caches — are
  excluded as a group, with the reason that they describe a device rather than
  an account.
- The credentials, the drafts and the settings are accounted for outside the
  database: the drafts are scratch space, the settings travel by their own
  export, and the credentials never travel at all.

## Links

- `docs/architecture/backup.md` — the section "Что несёт архив", the inventory.
- `shared/src/jvmTest/kotlin/com/singularity/todo/arch/BackupInventoryTest.kt` —
  the gate.
- `docs/architecture/wipe-inventory.md` — the same shape for the profile reset.
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/backup/BackupScreen.kt`
  — what the user is told.
- Issue: #3394
