---
title: "A payload-bearing overlay is restored by a stable variant id and a per-variant codec"
date: 2026-12-06
status: accepted
tags: [ui, compose, state-restoration, architecture]
issue: "#2263"
---

# A payload-bearing overlay is restored by a stable variant id and a per-variant codec

## Context

[#2263](https://github.com/gazon1/sing/issues/2263) asks for the gap that
[the holder consolidation](2026-12-05-overlay-state-and-dialog-state-are-one-holder.md)
left open: `rememberOverlayState<S>()` saves the active sheet by the name of its class,
so a `data object` comes back and a payload-bearing `data class` does not. A rotation
closes the dialog silently.

The inventory of payload-bearing variants was revalidated against the tree at the base
commit of this change. All of them are still live:

| Hierarchy | File | Payload-bearing variants |
|---|---|---|
| `BackupDialog` | `feature/backup/BackupScreen.kt` | `Push(backupId)`, `CloudRestore(remote)` |
| `TagDialog` | `feature/tags/TagsScreen.kt` | `Rename(tag)` |
| `SearchDialog` | `feature/search/SearchScreen.kt` | `Rename(pair)` |
| `SavedAgendaDialog` | `feature/agenda/presentation/screen/SavedAgendaListScreen.kt` | `Copy(viewId)`, `Delete(viewId, viewName)` |
| `ActiveSheet` | `feature/projects/presentation/components/ActiveSheet.kt` | `PickParent(current)` |
| `NoteEditorSheet` | `feature/notes/presentation/screen/NoteEditorSheet.kt` | `InternalPicker(query)` |

Every other hierarchy the app owns — `TaskEditorSheet`, `NotePreviewSheet`,
`EditorSheet`, `ActiveDialog`, `QuickAddSheet` — is made of `data object`s only and
keeps the name-based restore untouched.

The constraints the issue sets:

- the restore path is synchronous: it may not read Room, call the network, or launch a
  coroutine;
- only the minimum UI state is saved; a domain object is saved as its id and resolved
  through the path the screen already has;
- the identifier of a variant is explicit and stable — not a class name;
- the contract is evolvable: a build that meets a version it does not know must not
  crash, and must not show a dialog with a fabricated payload;
- no new serialization library, no new framework, no reflection serializer.

## Idea

Three ways to make a payload come back:

1. **Make the variant serializable** — put `@Serializable` on the sealed hierarchy and
   on the domain types it carries, and let the holder save the whole variant.
2. **Save a small DTO per variant, behind an explicit variant id** — the holder writes
   *which* variant and *what* it carries; the variant's owner says what those fields
   are.
3. **Save the entity and re-read it** — save an id, resolve the entity in the screen.

Option 1 is the smallest change on paper and the largest in practice: `Tag` is a
domain model with timestamps, a group, an owner and sync fields (`serverVersion`,
`hlc`), and `RemoteBackup` is a listing value that is not a domain model at all. It
would put a serialization format on the domain, in a project whose domain has none.

Option 3 is the only one that can work inside a synchronous restore, but only if the
resolution is *deferred*: the restore writes the id down, and the screen resolves it
after the composition is back.

## Decision

**Option 2, with option 3's deferral where the payload names an entity.**

### The contract

`core/ui/components/OverlayCodec.kt` adds one interface:

```kotlin
interface OverlayCodec<S : Any> {
    fun encode(sheet: S): OverlayEncoding
    fun decode(variantId: String, payload: JsonObject?): S?
}

/** How a variant is saved: by the name of its class, or by an id and a payload. */
sealed interface OverlayEncoding {
    data object ClassName : OverlayEncoding
    data class Payload(val variant: OverlayVariant) : OverlayEncoding
}

data class OverlayVariant(val id: String, val payload: JsonObject? = null)
```

The encoding is a sealed result rather than a nullable variant. A nullable result
cannot say two different things apart: a variant that carries no payload and a
codec that forgot a variant both come back as `null`, and the second one is a bug
that reads like the first. The sealed result says which of the two it is, and it is
exhaustive over the variant hierarchy — a variant that is added does not compile
until its codec says how it is saved, so the case that was forgotten cannot be
written down as "no payload".

The holder writes a payload-bearing sheet as a **versioned envelope**:

```
overlay:{"version":1,"variant":"<stable id>","payload":{…}}
```

- the **marker** (`overlay:`) tells a payload entry from a class name — a class name
  cannot start with `{`;
- the **version** is written by the holder, so a codec never has to think about it;
- the **variant id** is a stable string the codec chooses, and it names the hierarchy
  that owns it (`tags/rename`) — see
  [The variant id names its hierarchy](#the-variant-id-names-its-hierarchy);
- the **payload** is JSON, encoded with the `kotlinx.serialization` the project
  already depends on.

A variant that carries no payload — a `data object` — is still saved by the name of
its class, and comes back the way it always has. The two paths are told apart by the
marker, so the behaviour of every existing singleton is unchanged.

### The per-variant contract

| Hierarchy | Variant | Variant id | Saved payload | Comes back as |
|---|---|---|---|---|
| `BackupDialog` | `Push` | `backup/push` | `{"backupId":"…"}` | `Push(BackupId(…))` |
| `BackupDialog` | `CloudRestore` | `backup/cloud-restore` | `{"ref":…,"name":…,"updatedAtEpochMillis":…,"sizeBytes":…}` | `CloudRestore(RemoteBackup(…))` |
| `BackupDialog` | `Authorize` | — (class name) | — | `Authorize` |
| `TagDialog` | `Rename` | `tags/rename` | `{"tagId":"…"}` | `RenamePending(TagId(…))`, resolved by the screen |
| `TagDialog` | `Add` | — (class name) | — | `Add` |
| `SearchDialog` | `Rename` | `search/rename` | `{"id":…,"name":…}` | `Rename(SavedSearchId(…) to name)` |
| `SavedAgendaDialog` | `Copy` | `agenda/copy` | `{"viewId":"…"}` | `Copy(SavedAgendaViewId(…))` |
| `SavedAgendaDialog` | `Delete` | `agenda/delete` | `{"viewId":"…","viewName":…}` | `Delete(SavedAgendaViewId(…), viewName)` |
| `ActiveSheet` | `PickParent` | `projects/pick-parent` | `{"current":"…"}` or null | `PickParent(ProjectId(…))` or null |
| `NoteEditorSheet` | `InternalPicker` | `notes/internal-picker` | `{"query":"…"}` | `InternalPicker(query)` |

Every payload is bounded: an id, a name, a query, or the four fields of a bucket
listing entry. `CloudRestore` saves the small listing value rather than a reference
that would have to be reloaded, because the dialog reads exactly those four fields and
the bucket path is a path and not a credential.

The bound is also stated once, for every payload: the saved entry may not be longer than
`OVERLAY_ENTRY_MAX_LENGTH` (4096 UTF-16 units), and an entry that is longer is not written
at all.
See [Why the saved entry has a size limit](#why-the-saved-entry-has-a-size-limit).

### The payload never carries a secret

The payload names what the dialog is about: an id, a name, a query, a listing. It
never carries what a person typed into a secret field, and that is a rule of the
contract rather than an accident of the variants that happen to exist today.

The password field of the backup dialog is remembered with a plain `remember`
(`rememberSecretTextFieldState`), not with `rememberSaveable`. A saveable field
writes its text into the saved-instance-state bundle, and the platform writes that
bundle to disk; a password in it is a password *kept*, which is the opposite of
what the backup dialog promises. The dialog itself comes back — the overlay is
saved — and it asks for the password again.

So the rule for a codec is: a payload carries what the dialog can be rebuilt from,
and never anything that would have to be un-typed. A secret is never rebuilt from —
it is typed again.

### What the payload carries, and what the form carries

The overlay is *what is open*. A form is *what the person is typing into it*. The two
are saved by two different mechanisms, and each of them saves its own half:

- the overlay is saved by the holder, as the variant id and the fields that say
  **what the overlay is about** — which entity, which listing, which scope it acts on;
- the form's own state is saved by the field itself, through the platform's own
  saveable mechanism: a text field comes back with the text that was in it.

So a payload never carries the text of a form field, and a form field is never
rebuilt from a payload. The picker's query is the one value that looks like an
exception, and it is not one: the query says *which* notes the picker shows, so it
is what the picker is about, and it travels in the payload. The text of the field the
picker is composed with is that field's own state.

A secret is the case the rule exists for: a secret field is not saveable, so there is
nothing for a payload to carry even if a codec wanted to.

### How a payload evolves

The envelope's version is the version of the **envelope**: the marker, the fields, the
order they are written in. It is one number for the whole app because the envelope is
written in one place, and there is nothing a second number would buy.

The payload's own shape is versioned by the **variant id**, not by that number. The
rules for a codec are:

- a field that is **added** and may be missing: the codec reads it as absent, and a
  payload written by the older build still restores;
- a field that is **renamed or removed**: a payload written by the older build no
  longer fits, the codec reads nothing out of it, and the overlay does not come back —
  a lost dialog, never a dialog about something the person never chose;
- a field whose **meaning changes**: the meaning is the codec's contract, so it does
  not change under a live id. A new meaning is a **new variant id**, and the codec
  knows both ids until the app's oldest supported build no longer writes the old one.

That last rule is what keeps the ids stable: an id names one shape, so a payload
written by an older build is still read by the build that wrote it, and a build that
meets an id it does not know restores nothing at all.

### The variant id names its hierarchy

The envelope carries the variant id and the payload, and no hierarchy of its own. The
id is therefore namespaced by the hierarchy that owns it: `tags/rename`,
`search/rename`, `backup/push`, `backup/cloud-restore`, `agenda/copy`,
`agenda/delete`, `projects/pick-parent`, `notes/internal-picker`. A codec that
meets an id of another hierarchy does not know it, and the entry comes back as no
sheet — which is what the row \"an entry that belongs to another hierarchy\" of the
failure table has always meant.

The namespace is part of the id, not a separate field: one string says both which
variant it was and which hierarchy it belonged to, and a codec is still a codec of one
hierarchy rather than a registry.

### Every way of failing

| Saved entry | Restored as |
|---|---|
| a variant id no codec knows | no sheet |
| an envelope version this build does not know | no sheet |
| a malformed entry | no sheet |
| a payload with a required field missing | no sheet |
| an entry that belongs to another hierarchy (an id of another hierarchy) | no sheet |
| a payload whose saved entry is longer than the limit | no sheet — the entry is not written at all |
| an entity that no longer exists | no sheet — the screen closes the dialog |
| no sheet open | no sheet |

A field that may be null — `current`, `viewName`, `updatedAtEpochMillis`, `sizeBytes` —
is still a field the payload has to have: an absent field is a payload of another shape, and
reading it as null would restore a variant the person never opened.

None of these throw: the holder reads the envelope inside `runCatching`, and a codec
that throws is caught the same way. A dialog with an empty payload is never shown.

### An unresolved entity

`TagDialog.Rename` is the one variant that carries a domain entity. The restore may
not read anything, so the saved state holds the tag's id and comes back as
`TagDialog.RenamePending(tagId)`. The screen resolves it from the list it has
already loaded:

- the tag is in the list → the rename dialog opens, pre-filled with the tag's name and
  colour;
- the list is loaded and the tag is not in it → the overlay is closed: the person
  deleted the tag, and a rename dialog with nothing in it is worse than no dialog;
- the list is still loading, or the load failed → the overlay waits. A failed load is
  not an empty list: an empty list is an answer, and a rename closed on it is a rename
  that never comes back.

### The picker's query

`NoteEditorSheet.InternalPicker` carries the query the person typed. That query lives
in the sheet's own field while the sheet is open — the field is the only place that can
hold it while the person types — and the screen keeps a copy in the overlay holder.
The sheet that comes back is seeded with that copy.

The copy is not a second owner. The field stays *local*: the seed is applied once, when
the sheet is composed, and nothing writes the text while the sheet is open, so the
field never has to take a value back. That is the condition the text-field contract
sets for a seeded local field — the sheet is composed fresh each time it opens.

## Rationale

### Why stable ids and not class names

A class name is not a contract: it changes when the class is renamed, when the file is
moved, and it is not stable across an obfuscation pass on Android. The variant id is
a string the owner of the variant chooses, and it survives all of that — which is the
same reason the issue asks for it.

The singletons keep their class names because the name of a `data object` *is* its
identity, and the existing contract already documents what a rename of such a class
costs. Changing that path would buy nothing here.

### Why the id names the hierarchy

`TagDialog.Rename` and `SearchDialog.Rename` were both written as `rename`, and
the envelope cannot tell the two apart: it carries the variant id, the payload and the
version, and nothing else. What kept them apart was the shape of the payload — the
tag's entry has a `tagId`, the saved search's has an `id` and a `name` — which is
a coincidence, not a contract. A codec that read the other hierarchy's id would have
found a payload of the wrong shape and dropped it, but a payload that happened to fit
would have restored a dialog of the wrong screen. Namespacing the id removes the
coincidence: the id says which hierarchy wrote it, and a codec of another hierarchy
does not know the word at all.

### Why the saved entry has a size limit

The saved state is not a database. The platform hands the saved state over in a
transaction of its own, and that transaction has a size limit of its own — this change
does not measure that limit and does not promise what it is; a platform that allows
more than the holder does is fine, and a platform that allows less is a platform
question, not a contract this holder can keep. What the holder can keep is narrower,
and it is the part that matters here: the entry it writes is bounded, so a payload that
carries free text (the picker's query, a saved search's name, a saved agenda view's
name) cannot grow without anyone noticing.

The limit is therefore one barrier in the core, not a field limit per codec: every
payload passes through the same encoder, so a payload nobody thought of is bounded
too. It counts UTF-16 units, not bytes and not characters: the entry travels as a
string, and a character outside the basic multilingual plane is two of those units. An
entry over the limit is **not written** — the overlay does not come back. It
is not truncated: a truncated payload would restore a dialog about something the
person never chose, which is the one outcome worse than losing the overlay.

The alternative — a limit per field, per codec — would have to be added to every codec
that will ever exist, and would leave the next free-text field unbounded until someone
remembered it.

### Why the envelope carries a version

The payload of a variant will change — a field is added, a name is spelled differently.
A version makes that a decision instead of an accident: a build that meets a version it
does not know drops the entry and shows no sheet, and the next build can write the
newer one. The alternative — decoding whatever is there — is how a saved state from
the future turns into a dialog with a half-read payload.

### Why a DTO per variant, and not the domain model

`Tag` is `id + name + color + createdAt + updatedAt + group + owner + serverVersion +
hlc`. Saving it means saving timestamps and sync bookkeeping into a saved-instance-state
bundle, and making the domain serializable to do it. The dialog needs two of those
fields, and the screen already has the entity in its state — so the saved state holds
the id, and the entity is read where it is read everywhere else.

### Why the pending variant, and not a fabricated tag

The restore cannot know the tag's name and colour, and it may not read them. The
alternatives are worse: a `Rename` variant holding an empty `Tag` shows a dialog
that invites the person to save an empty name over a real tag; dropping the dialog
loses the fact that the person was renaming something. The pending variant says
exactly what is known — *this tag* — and lets the screen, which does have the list,
decide.

### Why a payload carries no secret

A saved entry is not a private notebook: it goes into the platform's
saved-instance-state bundle, and the platform writes that bundle to disk, where it
outlives the process. A payload is a small description of what a dialog is about —
an id, a name, a query — and every one of those is written down somewhere else
already: in the database, in the list the screen shows. A secret is the opposite:
it exists nowhere else, and the person typing it expects it to be gone when the
field is gone.

So the payload carries the description and never the secret — and the two are not
separated by a convention but by the state of the field: a secret field is
remembered with a plain `remember`, so there is nothing for a codec to encode even
if it wanted to.

### Why the codec is per hierarchy, and not a registry

The variants of a hierarchy are private to the screen that owns them — four of the six
hierarchies are `private sealed interface`s in their own file. A registry would need
those hierarchies to be visible to a central place, and the payloads to be described
there; a codec keeps the description next to the variant it describes, and lets the
hierarchy stay where it is. The price is that the hierarchy has to be `internal`
rather than `private`, so that the codec and its test can name it. That is a
visibility change inside one module, and it is the only one this decision makes.

## Consequences

- Every payload-bearing overlay listed above now survives a configuration change.
- The saved state of a payload-bearing overlay is a small JSON string; the saved state
  of a singleton is still a class name. Both are strings, so both fit the platform's
  saved-state registry unchanged.
- A saved entry may not be longer than `OVERLAY_ENTRY_MAX_LENGTH` (4096 characters).
  An entry that is longer is not written at all: the overlay does not come back, and
  the save of the whole screen is not taken down with it.
- The restore does no I/O and launches nothing: the codec is a pure function of the
  saved bytes.
- Every variant id is namespaced by its hierarchy, so two hierarchies never answer to
  the same word, and the format version stays at `1`.
- Four sealed hierarchies moved from `private` to `internal` (`BackupDialog`,
  `TagDialog`, `SearchDialog`, `SavedAgendaDialog`), because a codec that can be
  tested has to be nameable. Nothing outside the module sees them.
- A screen that owns a payload-bearing overlay and wants it restored has to write a
  codec and hand it to `rememberOverlayState`. That is the price of an explicit
  contract, and it is one codec per hierarchy, not per variant.
- A payload never carries a secret, and the password field of the backup dialog is
  remembered with a plain `remember`: the password is not written into the
  saved-instance-state bundle, so it is not kept on disk either. The dialog comes
  back and asks for the password again.
- The holder tests prove the contract; a mounted screen test proves that a real screen
  wires its codec in — that is
  [#2264](https://github.com/gazon1/sing/issues/2264). It ships in this pull request:
  `TagsOverlayRestorationUiTest` mounts the real tags screen, opens the rename
  dialog the way a person opens it, saves the state, rebuilds the composition, and
  checks that the dialog comes back with the tag that was pressed.

## Links

- [#2263](https://github.com/gazon1/sing/issues/2263) — the issue this record answers
- [#2264](https://github.com/gazon1/sing/issues/2264) — the mounted-screen test
- [2026-12-05-overlay-state-and-dialog-state-are-one-holder](2026-12-05-overlay-state-and-dialog-state-are-one-holder.md)
  — the consolidation this builds on
- [2026-11-28-a-sheet-is-restored-by-the-name-of-its-class](2026-11-28-a-sheet-is-restored-by-the-name-of-its-class.md)
  — the name-based contract that still governs the singleton variants
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/components/OverlayCodec.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/components/OverlayState.kt`
