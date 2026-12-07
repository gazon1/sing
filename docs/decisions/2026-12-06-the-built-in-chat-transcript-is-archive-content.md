---
title: "The built-in chat transcript is archive content"
date: 2026-12-06
status: accepted
tags: [backup, chat]
---

# The built-in chat transcript is archive content

## Context

`AppDatabase` schema 56 carries two profile-scoped tables: `chat_conversations`
and `chat_messages`. They were added by the 55 → 56 migration, after the
archive format was last shaped.

The portable archive did not follow them. `BackupExporter` was never given the
two DAOs, `BackupPayload` had no field for them, and `BackupImporter` had no
branch that wrote them. The consequence was not a failure anybody saw: the
archive was written, it was restorable, and it was missing the transcript. A
person who moved to a new phone got their tasks, their notes, their projects
and their attachments — and an empty chat, because that was what the archive
had been carrying all along.

The transcript is the one part of the app where the user's own words are the
content. It is also the part the app writes most often, and the part a restore
has to be careful with: a message can be half-written when the archive is
made.

## Idea

1. **The transcript stays out.** The archive carries content, and the chat is a
   cache of a conversation with a language model.
2. **The transcript travels as it is.** Everything the row holds travels, and
   the restore refuses to write over a row that belongs to another profile.
3. **The transcript travels as it can be read.** The values are named by the
   format, not by the name of the Kotlin constant, and a turn that was still
   running comes back as a turn that did not finish.

## Decision

**The chat transcript is archive content, and payload v9 carries it.**

- **Two fields, two lists.** `BackupPayload` gains `chatConversations` and
  `chatMessages`, and `EntityCounts` gains the two counts, so the manifest says
  how much transcript an archive holds. A transcript nobody can account for is
  a transcript nobody can tell is missing.
- **The values are named by the format.** A role travels as `user` or
  `assistant`, and a status as `completed` or `interrupted` — the lower-case
  contract names v8 established for the task's own values, and for the same
  reason: renaming the Kotlin constant must not rename the format under the
  user's feet. A name this build does not know is **refused**, in both
  directions: a role is either a question or an answer, and reading an
  unknown name as an answer would put words in the user's mouth that they did
  not say there; a status is the end of a turn, and reading an unknown name as
  `interrupted` would hide a corrupted transcript behind a plausible row. The
  refusal holds on the way out as well as on the way in, so the archive is not
  written rather than written with a value nobody chose.
- **The archive carries the end of a turn, and nothing else.** A generation
  that was still running when the archive was made is a turn that did not
  finish, and it travels as `interrupted`. The running state of a generation
  is not the archive's business — it is the state of the machine that was
  answering — so the format has no name for it, and the archive is independent
  of the internal states of a generation. The restore never replays a turn: a
  replay would put a second answer under a question the user had already seen
  answered.
- **The ownership is checked, not stamped.** The ids of the two chat tables are
  the primary key on their own, so an id does not say whose row it is: a row
  of another profile can stand where the archive's row wants to be. The restore
  reads the owner of every id the chain carries — the base and every change,
  inside the transaction and before the first write — and refuses the restore
  when an id belongs to another profile. A refusal leaves the account as it
  was: no row of another profile is moved into this one, and none of this
  profile's rows is taken away. The writes themselves are scoped to the
  profile being restored into, so a row of another profile is never the row
  that is written, even if the check were to miss it.
- **The owners are read in batches.** The check asks one question of every id
  the chain carries, and the transcript is the one kind of row that grows
  without a bound: asked id by id, a thousand messages are a thousand queries
  about one thing. The ids are therefore read as lists, and a list is longer
  than one SQLite statement may bind, so it is read in pieces under that
  limit, and the answers of the pieces are put together into one map. The
  refusal still names the row it names when the question is asked one id at a
  time.
- **The kinds follow the tables.** `CHAT_MESSAGES` is removed before
  `CHAT_CONVERSATIONS` — the messages hang off the conversation by a foreign key
  — and the removal order stays a declaration in `BackupEntityKind`.
- **A payload that contradicts itself is refused.** The transcript of one
  payload holds one row per id and one message per place, and the importer
  resolves a collision by taking the row that stands in the way out — the right
  thing to do for a transcript the account already holds, and the wrong thing
  to do for a transcript the archive carries twice: the second message would
  delete the first and the restore would succeed without saying that a message
  of the archive was lost. The database does not catch it — the unique index
  holds, because the row was taken out before the next one was written. So the
  payload is checked before the first row of it is written, and refused rather
  than repaired. The check is over one payload at a time: the same id in two
  payloads of one chain is a change, not a contradiction.
- **A change of the chain reaches the transcript.** A restore that keeps the
  rows the account already holds leaves those rows alone — and the rows of the
  account, not the rows an earlier payload of the same chain wrote. A change
  carries the rows the base carries, and a chat row that travels twice is
  written twice: the writer of a chat row puts the archive's row where the
  account's row stands, so the second write is the update the change carries.
  The filter that keeps the account's rows therefore lets the chat rows of a
  later payload of the chain travel, and drops the update only for the kinds
  whose writer cannot write the same row twice.
- **A conversation is taken out only when nothing of another profile hangs off
  it.** The messages hang off the conversation by a foreign key, and that key
  carries a cascade — taking the conversation out takes its messages with it.
  The key checks the id and not the owner, so a message of another profile
  that hangs off the conversation would go with it, and the words of another
  profile would be taken away by a restore that was only asked to take a
  conversation out. So the restore looks before it takes the conversation out
  and refuses when another profile has a message in it.
- **A change that removes a conversation removes its messages.** The cascade
  is the database's contract, and the archive follows it: a change says which
  conversation is gone, and the messages that hang off it go with it. The
  change does not have to name every message of the conversation it removes.
  The merged state of a chain says the same, so the count the restore reports
  names the messages the account holds and not the ones the cascade took away.
- **An archive that cannot carry the transcript is not written.** A message
  hangs off a conversation by a foreign key, so a message whose conversation is
  not among the conversations of the profile being exported has nothing to hang
  off — and an archive that carries it cannot be restored. The two tables are
  read in one snapshot, so the transcript is a picture of one moment and not of
  two: read apart, a message written while the export runs is missed — a word
  of the account that the archive does not carry, and nobody is told — and a
  conversation created while the export runs can leave a message hanging off
  nothing. The export checks the transcript before it writes it: an export says
  so rather than writing an archive that lies about what it holds.
- **The payload version moves to 9.** A payload that *can* say what the
  transcript holds is a shape the older client does not know, and an older
  client that met one would restore a transcript it cannot place. The v8 → v9
  step writes the two lists empty: a v8 archive has no transcript, and says so.

## Rationale

**A transcript is the user's words.** Every other kind in the archive is
something the user made — a task, a note, a tag, a saved search. The chat is
where the user's own sentences live, and it is the kind of row that cannot be
rebuilt: nothing re-derives what a person asked an assistant three weeks ago.
Treating it as a cache would be defensible only if the model were the content,
and it is not.

**A half-written turn must not be replayed.** The chat lifecycle already has a
name for a turn that was cut off: `Interrupted`. The restore reuses it, so the
transcript reads the way the app reads it — a question, an answer, and a turn
that did not finish. Replaying it would put two answers under one question,
which is the one thing a transcript cannot be.

**The version moves because the shape moved.** The archive's version is a
contract with the older clients: a v9 payload is one a v8 client cannot read
correctly, and the archive refuses to be read by a client that would restore it
wrongly. Writing the transcript into v8 without moving the version would have
meant an older client silently restoring a transcript it had nowhere to put.

**A restore may not take another profile's words.** The chat tables carry a
profile-scoped `user_id`, but their primary key is the id alone — so a row of
another profile can stand under the id an archive carries. An upsert resolves
that collision by the id alone, and the row it writes carries the profile being
restored into: the row of another profile would move into this one, and the
transcript of one profile would come back as the transcript of another. Taking
the row out instead would take the other profile's words away. Neither is a
decision a restore may make on its own, so the restore refuses — fail-closed,
before the first write, over the whole chain, and the account is left as it
was.

**An archive that says the same thing twice is an archive that cannot be
written.** The importer resolves a collision by taking the row that stands in
the way out, and that resolution is invisible: the restore succeeds, and a
message of the archive is gone. Nothing else in the archive says it. So the
payload is checked first, and refused with a reason of its own — a damaged
archive and a foreign row are two different things, and the person restoring
has to be able to tell them apart.

## Consequences

- The archive carries the transcript, and the manifest counts it.
- A v1…v8 archive still restores: the chain reaches v9, and the transcript of
  an old archive is empty because an old archive had none.
- The wire names are lower case, so the Kotlin constants may be renamed without
  changing the format.
- A restore writes the messages under the profile being restored into: a
  message that stands in the way of an archived one gives way, and the one that
  gives way is the one this profile owns. The archive's transcript is written
  over the account's transcript; the account's own words that the archive does
  not mention stay — and so does the account's message that stands at the place
  the archive's message wants: the place is the account's, and the archive's
  message does not take it. A restore that keeps the rows the account holds
  therefore keeps the place as well, not only the id.
- A restore refuses a chain that carries an id owned by another profile, and
  refuses an unknown role or status in the archive — on export as well as on
  import.
- A restore refuses a payload whose transcript contradicts itself — the same
  message id, the same place in a conversation, or the same conversation id
  twice — and a message that hangs off a conversation nobody holds.
- A restore that keeps the rows the account holds still writes the changes of
  the chain over the transcript: a change that carries a message the base also
  carried lands, and the transcript ends with the change's words.
- A restore refuses to take a conversation out when another profile has a
  message in it, and an export refuses to write an archive whose transcript has
  a message with no conversation to hang off.
- `ChatMessageDao` and `ChatConversationDao` grew the statements the importer
  needs: the owner reads, the scoped writes and the insert-if-absent. The
  global `REPLACE` upsert of a message is gone: the chat feature inserts its
  own messages, and the restore is the only thing that needed the collision to
  be resolved silently. The question of whether a word of another profile
  hangs off a conversation is asked of the conversation's own dao, because it
  is what the conversation carries, not what the message table is.
- `core-database` grew a `ReadSnapshot` port, and the exporter reads the two
  tables through it. The export of a transcript is a picture of one moment, and
  the port is how that moment is asked for; the guarantee itself is asserted
  against a real database, in the test that has one. The port promises that
  the reads inside one block see one state of the database, and no more: the
  archive's other tables are read outside it, so the archive as a whole is not
  an atomic picture of the account. Making it one would mean one transaction
  over the whole export — a decision about the archive's contract, not a
  detail this PR settles.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupChatDtos.kt`
  — the DTOs and the wire names.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupFormat.kt`
  — what v9 says.
- `docs/architecture/backup.md` — the section "Что несёт архив", what the archive carries.
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupChatRoundTripTest.kt`
  — the round trip through the real exporter, codec and importer.
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupChatOwnershipTest.kt`
  — the refusal of a restore that would take another profile's transcript.
- Issue: #3394
