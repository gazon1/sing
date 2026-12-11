---
status: accepted
title: "A seed hangs its content on the task it names"
date: 2026-12-09
tags: ["seed", "testing", "backup", "fixtures"]
---

## Context

Issue #1470 asks for a proof that the portable backup carries a whole profile, not only the rows
the agenda shows. The proof needs a seeded profile that holds tasks, notes, projects, tags,
dependencies, checklists, attachments and attachment annotations — the content the round trip has
to bring back, and the content that has to come back with the *same bytes*.

The seed vocabulary (`core/seed/SeedLinkKeys.kt`) had a key for a task, a note, a project, a
dependency, a due date and a priority. It had no key for a tag, a checklist step, an attachment or
an annotation. A fixture that holds a file and a note written against that file could not be
written down at all, so the round trip could not be proved on a device — and the proof on a device
is the whole point of the issue.

The ways out of that were three:

1. **A fixture file the app reads.** A JSON document on the device describing the whole profile,
   read by a debug endpoint. It carries everything and says nothing about how a *deep link* names
   things, and it is a second way into the database — the issue's boundary forbids a test-only
   import endpoint that bypasses `BackupImporter`, and a second seed surface is the same kind of
   thing wearing a different hat.
2. **A key per relation.** `tag=`, `checklist=`, `attachment=`, `annotation=` — four more keys in
   the vocabulary, each naming one thing, each hanging on the task the link names.
3. **A key that carries the whole graph.** One key whose value is a description of the profile's
   content. It is one key to keep, and it is a query string that has to encode a tree, a list and
   a file's bytes — and a link that says everything says nothing about what it is.

## Idea

The seed's job is to write the fixture a flow names, and the flow names its fixtures the way a
person names them: by title, by name, by file name. The content around a task has those names
already — the tag is a word, the checklist step is a title, the file is a name — so the content
keys need no vocabulary of their own. That is the second idea.

The first idea is a fixture file, and it is the one worth refusing: it makes the debug surface
the place where the app's data model is written down twice.

The third idea — one key carrying the whole graph — is the one worth refusing too: a flow that
seeds a task with a tag and a checklist step should say `tag=…` and `checklist=…`, so that the
flow's fixture can be read as the flow's fixture.

## Decision

**The content keys hang on the task the link names.** `tag=`, `checklist=`, `attachment=` and
`annotation=` describe the content *of the seeded task*, and they are written after the task, in
the same profile, by `SeedContentWriter`.

The contract of each key:

- **`tag=<name>[,<name>…]`** — the names of the tags the task is filed under. A tag the profile
  does not have is created: a tag is a word the profile learns, and a fixture that could only file
  a task under a tag somebody else had made first could not be written down.
- **`checklist=<title>[;<title>…]`** — the steps of the task's checklist. A list in a query string
  is a list of titles separated by `;`; a comma would have been a title of its own.
- **`attachment=<file name>`** — the file attached to the task. The bytes are written down: the
  file's first line is its own name and its second line is a fixed sentence. A fixture whose bytes
  cannot be written down cannot be checked after a restore, and these bytes are what the restore
  has to bring back. The name is a file's name and not a path: the seed writes one file, under the
  attachment directory, and a name that carries a separator names a place rather than a file.
- **`annotation=<note>`** — the note written against the task's attachment, anchored at the file's
  first line. The attachment has to be there: a note without a file is a note that points at
  nothing, so the seed fails and nothing is written (`2026-11-13-the-seed-parent-contract.md`).

Two rules about the link as a whole:

- **The content is checked before the first write.** The rules the keys hold against each other
  are checked before anything is written, so a link that cannot be written as asked writes
  nothing at all. The content is written *after* the task, and a rule that was checked while the
  content was being written failed halfway: the task and the tag were already on the device, and
  the seed said it had failed. The profile then held half a fixture, and the next run of the same
  flow found rows it did not write.
- **The content is written once.** The task the link names is *replaced* — the seed holds one
  row per name — and the content around it follows the same rule: a step the task already carries
  is not written a second time, a file the task already has under that name is written again (its
  bytes are the fixture's, so they are the bytes that are wanted) rather than a second file beside
  it, and a note the file already carries is not written twice. A fixture that grew with every run
  would not be the fixture the link asked for, and a flow that counts what came back would count
  the runs before it rather than the profile it seeded.
- **A bulk seed ignores the content keys, and says so.** `count=` writes many tasks, and the
  content keys belong to *one* task; which one the link meant is not something the link can say.
  The keys are ignored and the log names them, rather than guessed at.
- **The content is written after the task.** The tag, the step, the file and the note all need the
  task's id, so the task is the first thing written and the content follows it. A failure in the
  content fails the seed the way a failure in the task does — the reason is on the seed's own
  screen, and the app does not come up.

Six rules about what happens when a write fails:

- **An invalid fixture is rejected before any write.** The rules the keys hold against each other
  — a note without a file, a file name that is a path — are checked before the first write, so a
  link that cannot be written as asked writes nothing at all. This is the guarantee the seed
  makes; it is *not* a promise of transactional atomicity for runtime failures, and the two are
  not the same thing.
- **A runtime failure takes back what this call made.** A write that fails halfway — a repository
  that refuses the write, a file system that cannot write the bytes — leaves behind only what was
  there before: the file the seed wrote is taken away, or put back the way the account had it if it
  was there before; a tag or a checklist step the seed created is deleted again. What the account
  had is never taken away: the tag the profile already had, the step the task already carried, the
  file the account already had under that name. The failure that stopped the seed is the one the
  caller sees; a compensation that fails is added to it rather than raised on its own.
- **A tag the profile has under another spelling is the account's.** The app finds a tag by the name
  with the case and the spaces forgotten (`name_normalized = lower(trim(:name))`), so "work" and
  "Work" are the same word to it — and the repository hands back the tag it found instead of making
  a second one. The seed resolves the names the same way, and a tag the repository hands back is
  never taken back: a failure of the seed is not a reason to take away a tag the profile had before
  the seed ran, under whatever spelling it spells it.
- **A cancellation is a failure like any other.** The take-back runs when the seed is cut short, and
  the cancellation is the failure the caller sees — so the take-back's own failures are added to it
  rather than lost. A cancellation that swallowed them would leave a row the seed could not remove
  and nobody would know. The cancellation is caught where it can be kept, thrown on as the very
  exception it carries, and the take-back adds its failures to it (`SeedCancellation.kt`).
- **A row is named before it is written, and the take-back reconciles what the write may have
  committed.** A write that is cut short *after* the database has committed leaves the row behind
  and takes the id with it: the caller never learns which row it wrote, so the take-back has nothing
  to take back and the profile holds a row no run of the fixture wrote. So the seed names every row
  before the write — the id of the tag, of the checklist step, of the attachment row, and the
  links it adds to the task — and the take-back works from what it named. A row that holds what the
  seed wrote is taken away; a row that holds what the account had is left alone. The note is the one
  row whose id the repository names, so it is found by what it says and where it points at instead.
  A take-back never fails on a row that is not there: the repository refuses to delete a row that is
  not there, and a write that was cut short before the row was made leaves nothing to take away.
- **The take-back is of the content as a whole.** The four kinds of content are written in an order
  that matters — the note is anchored at a span of the file, so the file has to be there first — and
  they are one thing the seed does. So a failure in the last of them takes back the first three: a
  profile that holds a tag, a step and a file without the note is half a fixture, and the next run
  of the same flow finds rows it did not write. The content is therefore written by one call
  (`SeedContentWriter.writeContent`), and that call owns the take-back of everything it made: the
  writers behind it take back their own failures, and the call takes back the writes that *landed*
  when a later one did not. The take-back walks the writes backwards — the note, then the file,
  then the steps, then the tags — because a note points at a file, and a file at a step. A seed
  that is *cancelled* between two writes takes the same way back: the take-back runs under
  `NonCancellable`, because a cancellation is not a reason to leave the first half of a fixture on
  the device. What the account had is left as it was: a tag the profile already had, a step the
  task already carried, the file the account already had under that name — with its own bytes and
  its own moments — and the note it already carried against that file.
- **The seed does not wrap its writes in a transaction.** Room can make a set of database writes
  atomic, but a Room transaction does not roll back a file that was written to the disk, and the
  attachment is a file *and* a row. So the seed compensates by hand where the compensation is
  safe, and does not promise an atomicity it cannot deliver. A homemade transaction framework for
  a test fixture is a bigger thing to own than the fixture.
- **The take-back is of the content, and not of the task.** The task is written before the content
  — the content hangs on it — and a failure in the content therefore leaves the task on the
  device. That is deliberate: the task may have been there before the seed ran, and the seed
  *replaces* the row it names, so taking the task back would take away a row the account had. The
  seed promises the take-back of the content it wrote around the task, and not the take-back of
  the whole fixture. The take-back of the task is a separate question, and it is not answered
  here.

Four rules about the file and the note:

- **A file the account had is put back the way it was.** The seed writes the file again when the
  task already has one under that name — the fixture's bytes are the bytes the fixture wants — and
  a replacement that fails halfway is how an account loses a file it still has. So the bytes the
  account had are copied aside before the write and put back when the row cannot be written. The
  row and the file agree about the bytes at every moment: the row carries the checksum and the
  size of the bytes that are on the disk.
- **A file the row pointed at and that the seed did not write over is taken away with the write.** A
  row can point at a file the seed is not going to write over — the file was written under another
  name — and the write then leaves that file behind with nothing pointing at it: a file the profile
  grows on every seed and nothing ever removes. The row lands pointing at the file the seed wrote,
  and the file the row pointed at is litter, so it goes. A write that does not land takes the row
  back, and the file stays — it is the row's file again.
- **A row that does not hold a file is not the file the seed writes over.** A link to a page can
  carry the name of a file, and the seed writes a file under that name. The row the seed replaces
  is the row that holds a file, so a row of another kind is left alone and the file arrives as a
  row of its own: otherwise the seed takes the row of the link and writes its file over it, and the
  link the account had is gone for a name that says nothing of what the row holds.
- **A row the account had keeps the moment it was made.** The seed replaced the content, and that
  is a change of the content: the row keeps its `createdAt` and gets a new `updatedAt`. A row the
  seed made gets both moments from now.
- **A note is identified by its text and its anchor.** The production model keeps two notes with the
  same text at two different anchors, and the seed's anchor is the file's first line — so a note the
  account wrote at another anchor is a note of its own and does not stand in for the seed's. The
  seed's note and the note the account wrote are the same note only when the text and the span
  agree, and the same seed run twice asks for the same note at the same place, so it is written
  once. The check for a note that is already there and the take-back of a note this run wrote go by
  that one rule, so a take-back never takes the account's note away with the seed's.
- **A seeded file is typed as the text it holds.** The seed writes text and nothing else — the bytes
  of a seeded file are a name and a sentence — so the row says text: a name the app knows is typed
  the way the app types it, as long as that type is a text type, and a name the app does not know is
  `text/plain`. A name the app reads as an image or as a document is refused before the first
  write, together with the other rules the name has to hold: a fixture that cannot be opened as
  asked writes nothing at all, and the seed says why.
- **The quote of a note is the text the file holds, and it is checked before the first write.** The
  quote is a *copy* of the text the note points at: the range the note is written against starts
  at the beginning of the file, so the quote has to be the text the file holds there. A quote the
  file does not hold is a note that is stale the moment it is written, and a note that resolves to
  nothing is not a fixture. So the quote is checked against the file's own bytes — together with
  the rules of the link, before anything is written. The seed's anchor is the beginning of the
  file; a seed that wants a note somewhere else has to say so in the vocabulary, and not by
  changing the meaning of `start = 0` quietly.
- **The moment of the row is the moment the store keeps.** The take-back tells the row the seed
  wrote from the moment the row carries, from the path of the file and from the checksum of its
  bytes. The row is written in milliseconds, so the moment the seed writes is the moment it
  reads back, and the comparison is made in that precision: a moment finer than the store keeps
  would never match, and a take-back that decided the row it wrote was somebody else's would
  leave it behind pointing at a file that is not there. The rule is proved against a real Room
  database — a fake repository keeps the moment it was given and cannot show the difference.
- **A path on the disk has one owner.** Every path under the attachment directory belongs to
  exactly one attachment row — the row that names it — and the seed keeps its copy of a file
  under `.scratch`, where the path carries the name of the write that took the copy. Two writes
  therefore never share a path, and one write cannot take away the copy another one is about to
  put back. A file no row names is litter, and a row that names a file that is not there is worse
  than a file that is not there — so the row is taken away before the file.

## Rationale

- **A fixture is a promise, and the promise has to be writable down.** The round trip is proved by
  what comes back; the bytes that come back are the bytes the seed wrote. That only works if the
  seed can write bytes — which is why `attachment=` names a file whose content is fixed and known
  rather than a file the fixture author has to bring along.
- **The deep link is the fixture surface the app already has.** A second one would be a second
  way into the database, and the repository has one rule about the seed: it is handled where it
  arrives (`2026-11-17-a-seed-link-is-handled-where-it-arrives.md`).
- **A name is what a link can carry.** Ids are generated; titles and names are not. The project
  key already names a project by name for this reason (`2026-11-13-the-seed-parent-contract.md`),
  and the tag key follows it — with the difference that a tag is created when it is missing,
  because a tag is a word the profile learns rather than a row the profile must have.
- **A note that points at nothing is not a fixture.** The annotation needs the file it is written
  against, exactly as the parent project needs the parent it hangs below. Where the fixture cannot
  be written as asked, the seed fails — it does not write something else and mention it in a log.
- **Many tasks, one owner.** A bulk fixture has many tasks and the content keys name one. Guessing
  would put the content on a task the flow does not know about, and a fixture that is not what the
  link asked for is a fixture that tests something else.

## Consequences

- `SeedContentWriter` (`core/seed/SeedContentWriter.kt`) writes the four kinds of content against a
  task, and `SeedContentWriterTest` holds the contract: a tag that is created, a checklist step, a
  file whose bytes and checksum are written, and an annotation that is anchored at the file's
  first line.
- The seed link vocabulary has four more keys, and they are documented where the vocabulary
  lives: `SeedLinkKeys` says what each key means, `DebugSeedActivity` says what each key does,
  and `Maestro/flows/backup/07-seeded-content-round-trip.yaml` says what they are for.
  `Maestro/helpers/seed.yaml` is deliberately left alone: a byte change there changes every
  seeded flow's fingerprint, and 114 flows would lose their admission for a comment.
- A link that names a note and no file fails the seed, with the reason on the seed's own screen,
  and nothing is written: the rules are checked before the first write.
- The file of a seeded attachment and the row that points at it are two operations, and the row
  is the one that says the file exists. A file that was written for a row that could not be
  written is taken away again. A file that was there before is *put back the way it was*: the
  bytes the account had are kept aside before the write and restored when the row cannot be
  written, so the row and the file never disagree about the bytes.
- The content is written by two writers behind one face: `SeedRelationWriter` (the tags and the
  checklist steps — rows in the database, which a failure can take back by writing the opposite
  thing) and `SeedAttachmentWriter` (the file, the row and the note — a row *and* a file, which a
  failure cannot take back by writing the opposite thing). `SeedContentWriter` is the face they
  are both reached through, and it is the only one the debug activity knows.
- The content is written as a whole, by `SeedContentWriter.writeContent`, and the description of
  it is `SeedContentSpec` — a description and not a request format: it is what the library writes,
  not what a link carries. The call is what owns the take-back of the whole content, so the debug
  activity holds one call and not four, and the four calls it held before could only take back
  their own failures. Each writer hands back what it made — the tags it created and the filing it
  added, the steps it created, the row and the file it wrote — and the content call takes those
  back when a later write did not land. The filing the seed added comes off the task as an undo
  rather than as a user's edit: the user did not take the tag off, the seed never finished putting
  it on, and a tag the user never removed must not be recorded as one.
- The MIME type of a seeded file is the one the app's own registry gives its name, and a name the
  registry does not know is a text file — the seed writes text, and nothing else.
- The seed files a task under the tag the profile has, whatever the spelling of the name is, and the
  take-back leaves that tag alone: the account's tag is not the seed's to take away.
- A bulk seed that names content keys writes the tasks and logs that the keys were ignored.
- A second seed of the same task leaves the same rows: the steps the task already carries, the
  file it already has under that name (with the fixture's bytes again) and the note that file
  already carries.
- The seeded attachment's checksum is written by the same code path the production save uses, so
  the archive carries a checksum of bytes the fixture knows — the restore's `isIntact` check has
  something real to check.

## Links

- Issues: #1470 (the backup round trip on a device this decision makes writable down)
- Decisions: `2026-11-13-the-seed-parent-contract.md` (a fixture that cannot be written as asked
  fails the seed), `2026-11-17-a-seed-link-is-handled-where-it-arrives.md` (one surface for the
  seed), `2026-10-21-a-seeded-task-needs-a-due-date-to-be-on-the-today-tab.md`
- Code the decision names: `core/seed/SeedContentWriter.kt`, `core/seed/SeedLinkKeys.kt`,
  `core/seed/SeedContentRules.kt`, `core/seed/SeedContentSpec.kt`, `core/seed/SeedRelationWriter.kt`,
  `core/seed/SeedAttachmentWriter.kt`, `core/seed/SeedCancellation.kt`,
  `androidApp/src/debug/.../DebugSeedActivity.kt`,
  `Maestro/flows/backup/07-seeded-content-round-trip.yaml`
- Tests: `shared/src/commonTest/.../core/seed/SeedContentWriterTest.kt`,
  `shared/src/commonTest/.../core/seed/SeedContentRulesTest.kt`,
  `shared/src/commonTest/.../core/seed/SeedContentSpecRulesTest.kt`,
  `shared/src/commonTest/.../core/seed/SeedContentAggregateTest.kt`,
  `shared/src/jvmTest/.../core/seed/SeedAttachmentRoomTest.kt` (the take-back of an attachment,
  against a real Room database and a real file)
