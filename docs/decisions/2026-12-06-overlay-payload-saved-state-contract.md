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

The rule is strict, and it is strict in one direction only: **the name of a class is the
encoding of a variant that carries nothing, and it is not an encoding for a variant
that carries something.** A payload-bearing variant saved by the name of its class does
not come back at all — the restore looks for the singleton instance of that class, and
a `data class` has none, so the entry restores nothing at all. That is not a degraded
restore; it is a silent loss, and it is the reason a codec with a payload-bearing
variant may not answer with `OverlayEncoding.ClassName`. The test that covers every
variant says so: a variant that carries a payload does not come back by the name of its
class, and a variant that carries nothing does.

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
| a payload with a **required** field missing | no sheet |
| a payload with an **optional** field missing | the variant, with that field empty |
| an entry that belongs to another hierarchy (an id of another hierarchy) | no sheet |
| a payload whose saved entry is longer than the limit | no sheet — the entry is not written at all |
| an entity that no longer exists | no sheet — the screen closes the dialog |
| an entity that is not loaded yet | the overlay waits |
| no sheet open | no sheet |

A field is **required** when the variant cannot exist without it: the id of the tag to
rename, the id of the backup to push, the id of the view to copy. A field is
**optional** when the variant is meaningful without it: the name of the view to delete,
the parent a picker starts from, the size and the timestamp of a bucket listing entry.

A required field that is missing is a payload of another shape, and the overlay does
not come back. An optional field that is missing is read as empty — which is why every
optional field of a payload DTO carries a default: `PickParentPayload.current = null`,
`SavedAgendaDeletePayload.viewName = null`, `CloudRestorePayload.updatedAtEpochMillis = null`,
`CloudRestorePayload.sizeBytes = null`.

The rule has a price, and the price is the point: an optional field may be **added** to
a payload without a new variant id, because the older build's payload still decodes — it
decodes with the new field empty. A required field may not be added without a new
variant id, because the older build's payload would decode into a variant the person
never chose.

None of these throw: the holder reads the envelope inside `runCatching`, and a codec
that throws is caught the same way. A dialog with an empty payload is never shown.

An optional field that names a row is a **fallback**, not the truth. The saved agenda
delete dialog carries the name of the view it is about, because the dialog is about a
view and a dialog that says "this view" says less than one that names it. But the view
may have been renamed while the composition was away, so the name the screen shows is
the one the list gives the view now, and the saved name is what the screen falls back
to when the list has not been read yet. The same split the entity references make —
loaded, empty, still loading — is the split the name follows.

### An unresolved entity

A payload that names an entity — a tag, a backup, a saved agenda view — is a
reference, and a reference goes stale: the row is deleted while the dialog is open, or
before the screen reads it back. Three kinds of payload answer that differently.

| What the payload carries | Kind | What the screen does when the entity is gone |
|---|---|---|
| the four fields of a bucket listing entry | snapshot | restores it as it was — the dialog is about that listing, not about a row that may vanish |
| an id that names a row of the list the screen has loaded | entity reference | closes the overlay: the person deleted the row, and a dialog about a row that is not there is worse than no dialog |
| an id that names a context of the screen | context reference | restores the overlay without that context — the picker opens on the parent it had, and nothing is preselected |

The bucket listing is the one payload that is a snapshot rather than a reference, and
the difference is deliberate. The cloud archives live in the bucket, not in the
person's database: another device may push one and another may delete one, and the
listing the screen shows is read on demand — the person presses "Load cloud
backups" — rather than kept in step with the bucket. A bucket object is therefore
not a row of a list the screen owns, and a listing that does not carry it is not
proof that it is gone. The restore dialog is also a window of its own, so the
listing cannot be asked for again while the dialog is open. The dialog therefore
restores the listing entry as it was, and if the archive has really gone the
restore fails and says so: the person gets an answer, not a silent nothing. A
dialog that disappeared on its own would say the archive is gone, and it may not
be. The mounted test `BackupStaleArchiveUiTest` pins this: the restored cloud
dialog still carries the archive it names.

The restore may not read anything, so a reference is saved as its id and the screen
resolves it after the composition is back. `TagDialog.Rename` comes back as
`TagDialog.RenamePending(tagId)`, and the tags screen resolves it from the list it
has already loaded.

A screen that resolves a reference has to tell **loaded** from **empty**, because the
two answer the question differently:

- the row is in the list → the dialog opens;
- the list is loaded and the row is not in it → the overlay is closed;
- the list is still loading, or the load failed → the overlay waits. A failed load is
  not an empty list: an empty list is an answer, and a dialog closed on it is a dialog
  that never comes back.

That is why the screens that own a reference carry a loaded flag and not only a list:
`BackupUiState.backupsLoaded` says "the list has been read", `SavedAgendaListState.Loaded`
says the same for the saved agenda views, `SearchUiState.savedSearchesLoaded` says it
for the saved searches, and the tags screen has `loadedTags` for the same reason. A
screen that cannot tell "not loaded yet" from "empty" restores its overlay and lets the
action itself handle the stale id safely — but that is the last resort, not the rule: a
dialog that names a row nobody has any more is a dialog about nothing, and the person
is asked to act on something that cannot happen. The search screen used to be that
last resort; it now carries the flag like the others and closes the overlay when the
saved search it names is gone.

### The picker's query

`NoteEditorSheet.InternalPicker` carries the query the person typed. While the sheet is
open, the text lives in the sheet's own field — it is the only place that can hold it
while the person types — and every change is written back into the overlay, so the
payload never lags behind the field. The sheet that comes back is seeded with the
payload's value.

There are therefore two places that hold the same string, and they are not two owners of
one value: the field is the live one while the sheet is open, and the payload is the
one the contract relies on. The payload is what the overlay's own entry carries, and
the overlay's entry is saved by the holder on every configuration change — so the
query comes back even when the field's own saveable state does not (the sheet is
composed in its own window, and the field's entry is the field's business, not the
holder's).

The field stays a *seeded local field*: the seed is applied once, when the sheet is
composed, and the field never has to take a value back. The mounted test that pins this tells the two ways back
apart: the field writes its own text into the same registry, under its own key,
so a test that handed the whole registry back would pass with an empty payload —
the field would bring the query back on its own. The test therefore restores the
**overlay entry alone**, and the text the restored field shows can then only have
come from the payload (`NoteEditorPickerRestorationUiTest`). That is the condition the
text-field contract sets for a seeded local field — the sheet is composed fresh each
time it opens. Making the payload read the live field instead would break that
classification, because a field whose value is passed in from the outside is no longer
a field the file owns.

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

### Why the coverage is checked by an inventory, and not by a scan

The contract says that a variant that is added does not compile until its codec says how
it is saved. That is a property of the code, so the check is a property of the code
too: every codec encodes its variants in an exhaustive `when` — there is no `else` —
and the test enumerates the variants of every hierarchy from the hierarchy itself and
compares that list with the variants the codecs actually handle. A variant that is
added and not described is a failing test, not a silent gap.

The earlier check scanned the source text of the codec files with a regular expression.
It said nothing about the variants that were not in the file, and it broke when the
codecs moved. The inventory is built from the sealed hierarchies themselves, so it
cannot fall behind them — and it checks the parts a scan cannot: that a variant that
carries nothing comes back by the name of its class, that a variant that carries a
payload does not, that a payload with a missing required field comes back as no sheet,
and that a payload with a missing optional field comes back with that field empty.

### Why the hierarchy set is checked against the tree

The inventory lists the hierarchies it covers, and that list was written by hand. The
variants inside a hierarchy cannot fall behind it — the inventory is built from the
sealed hierarchies themselves — but the *hierarchies* could: a hierarchy added later,
with a codec of its own, could be left out of the list, and every gate would stay
green, because the variant-level checks walk the hierarchies the inventory names.

So the hierarchy level is checked against the tree by a gate of its own
(`OverlayCodecRegistrationTest`): it reads the production sources, finds every
declaration that implements `OverlayCodec` for a hierarchy, and compares that set
with the inventory — in both directions. A codec the inventory does not cover fails
the gate, and a covered hierarchy that carries a payload but has no codec fails it
too. A hierarchy served by two codecs fails it as well: only the codec a holder names
is used, and the other one is dead weight.

The gate reads the *registrations*, not the variants. That is the line the decision
draws: a variant is a thing the code says, and the sealed hierarchy is the code's own
answer; a registration is a declaration in a source file, and the source is what a
scan can read.

What the registrations cannot say is who *carries* a payload, because a hierarchy with
no codec has no registration at all. So the gate reads that from the sources too: the
hierarchies the app holds through the holder, and the variants of those hierarchies
that have fields — a `data object` has none, and comes back by the name of its class.
A hierarchy that carries a payload and has no codec fails the gate, so it is not a
defect a reviewer has to see but one a gate does.

One thing the reading does not reach is named rather than left implied: a variant that
carries its payload through a secondary constructor only. Every hierarchy the app owns
that has no codec is made of `data object`s only, and the table above says so.

### Why the reading is the syntax tree, and not the text

The reading used to be a regular expression over the sources. A regular expression
cannot tell a call from a mention, and the rule that matters most here is exactly a
question about a call: which codec does this holder really pass? The text of the
arguments names a codec, and the argument that is really there may be another one — a
choice between two codecs, a variable, a value from a function. A text scan that
looks for the codec name in the text of the arguments says yes to a call that passes
something else, and the gate that was meant to catch a forgotten codec would have
passed it.

So the reading is the compiler's own syntax tree (`KotlinPsi`), which the test
classpath already carries for the Koin guard. The tree holds the argument as an
expression: a reference names a codec, and anything else is not a reference the gate
can check — so the gate refuses the call instead of passing it. The same tree answers
the other two questions the rules ask: which variants a hierarchy has (its sealed
subclasses, not the words near its name), and whether a variant carries a payload (the
parameters of its constructor and the properties of its body, not the lines between
its braces).

The cost is a parse of the production tree, once per test run; the compiler is already
there, so the cost is the parse and nothing else.

Two rules of the reading were tightened when the gate was first reviewed. A variant
carries a payload when it has fields, and a field is a parameter of the primary
constructor **or a property of the class body**: a variant that stores its payload in
the body carries it just as much as one that takes it in the constructor, so the
reading reads both. And the candidates of the "nobody holds" rule are not taken from
the holder calls — a rule whose candidates are the things it looks for can never find
one of them, and the rule was reporting green over a set it had built itself. A
hierarchy with a codec is an overlay hierarchy even when no holder holds it, so the
candidates are the hierarchies that are held *or* that have a codec. Both rules have
fixtures: a variant whose payload is a property of the class body has to be found, a
hierarchy nobody holds has to be found, and the well-formed sources have to be found
by none of them.

### Why a codec in the tree is a codec in use

A codec that exists is not a codec that runs. The holder takes the codec as an
argument, and a holder created without one falls back to saving the sheet by the
name of its class — so a payload-bearing hierarchy whose holder forgot the codec is
saved by class name and comes back as no sheet, while every codec test still passes,
because the codec itself is fine.

So the gate reads the holder calls as well. For every payload-bearing hierarchy there
is a production call that creates its holder, and every such call names the codec of
that hierarchy. The call is found by the type argument it names, and its arguments
are read to the matching parenthesis — so what the gate checks is what the call
really passes, not what the line looks like.

The check names the codec rather than asking whether *some* codec is passed, because
the codec is per hierarchy: passing another hierarchy's codec would compile and
would restore nothing.

A holder call that names no hierarchy — `rememberOverlayState()`, with the type left
to the compiler — says nothing about what it holds, so the gate cannot see whether
it passes a codec. Such a call is refused rather than skipped: a payload-bearing
hierarchy held that way would be saved by the name of its class and come back as no
sheet, and every other gate would stay green. A holder call therefore has to name
the hierarchy it holds, and the production calls all do.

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

The helper that holds that state (`rememberSecretTextFieldState`) is public, and
that is a deliberate exception to the module's own default. The only production
consumer is the backup dialog, but the test that proves the contract lives in the
desktop shell — another module — and `shared` has no Compose UI test capability of
its own: giving it one would add a test framework dependency, and
[#2264](https://github.com/gazon1/sing/issues/2264) forbids that. The helper stays
in core UI, next to the text-field contract it belongs to, and the desktop test
mounts the same field shape the production screen mounts. `shared` is internal to
this application, so this is an entry point between the app's own modules and not
an API of the product.

### Why the platform's own bundle is not exercised here

The contract is proved on the desktop: a mounted Compose test drives a real
`SaveableStateRegistry`, saves it, throws the composition away and builds it
again from what a rotation would hand it.

What the desktop suite cannot observe is the trip the Android platform makes: the
activity is destroyed, the platform writes the saved-instance-state bundle, and
the next instance reads it back. A value that is not bundle-safe dies on that
trip, quietly.

[#2264](https://github.com/gazon1/sing/issues/2264) asks for the desktop test and
lists "Testing Android UI instrumentation in addition to the JVM Desktop
integration test" as out of scope. The platform's transport is therefore not
proved in the pull request that carries the contract: it has a harness of its
own, a host activity of its own, and an issue of its own —
[#3393](https://github.com/gazon1/sing/issues/3393). The scope line is read as
*the deliverable is the desktop test*, and the platform's transport is a second
piece of work rather than part of this one.

The gap is named rather than hidden: a contract observed only on the desktop is
a contract whose trip through the platform's bundle is still open, and the issue
that tracks it says so.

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
- A holder call has to name the hierarchy it holds, so that the gate can check which
  codec it passes. `rememberOverlayState()` with the type left to the compiler is
  refused by the gate.
- A payload never carries a secret, and the password field of the backup dialog is
  remembered with a plain `remember`: the password is not written into the
  saved-instance-state bundle, so it is not kept on disk either. The dialog comes
  back and asks for the password again.
- Every optional field of a payload DTO has a default, so an optional field may be
  added to a payload without a new variant id, and a required field may not be added
  without one.
- A payload that names a row of a loaded list is resolved by the screen that owns the
  list, and the screen closes the overlay when the row is gone — but only after the
  list has been read: an unread list is not an empty list, so the overlay waits.
  `BackupUiState.backupsLoaded`, `SearchUiState.savedSearchesLoaded` and
  `SavedAgendaListState.Loaded` are what say "the list has been read".
- The search screen is no longer the exception to that rule: it reads the saved
  searches into `SearchUiState.savedSearchesLoaded`, and a restored rename dialog
  that names a saved search which is gone closes itself. The branch is covered by a
  mounted screen test (`SearchStaleSavedSearchUiTest`), the backup one by
  (`BackupStaleArchiveUiTest`), the saved-agenda one by
  (`SavedAgendaStaleDialogUiTest`): it mounts the real saved-agenda screen, opens the
  delete dialog the way a person opens it, saves the state, rebuilds the composition
  without the view, and checks that the dialog closes itself — and that it stays while
  the view is there. The flag the screen waits for is raised by the production
  collector, and a viewmodel test says so (`SearchViewModelSavedSearchesTest`): the
  flag comes from the repository the screen reads, not from a state put together by
  hand. The backup flag is asserted the same way (`BackupViewModelTest`): the
  collector that reads the archives is the one that raises `backupsLoaded`, and the
  screen waits for it before it shows a dialog about an archive.
- The holder tests prove the contract; a mounted screen test proves that a real screen
  wires its codec in — that is
  [#2264](https://github.com/gazon1/sing/issues/2264). It ships in this pull request:
  `TagsOverlayRestorationUiTest` mounts the real tags screen, opens the rename
  dialog the way a person opens it, saves the state, rebuilds the composition, and
  checks that the dialog comes back with the tag that was pressed. A failed load
  postpones the dialog rather than cancelling it, and the same mounted test says so:
  after the load has failed, the list comes back and the restored rename comes back
  with it.
- The coverage of the contract is proved by an inventory that is built from the sealed
  hierarchies themselves, so a variant that is added and not described is a failing
  test. The earlier scan of the codec sources — the one that read the *variants* out
  of the codec files' text — is gone.
- The set of hierarchies the inventory covers is checked against the tree itself
  (`OverlayCodecRegistrationTest`): every codec registration in the production
  sources is compared with the inventory, in both directions, so a hierarchy that is
  added with a codec of its own cannot go unchecked. The overlay hierarchies are
  read out of the sources as well, with the payload their variants carry, so a
  hierarchy that is added with a payload-bearing variant and no codec of its own
  cannot go unchecked either. The gate reads the holder calls too: every
  production holder of a payload-bearing hierarchy has to pass that hierarchy's
  codec, so a codec that is written and never wired is a failing test rather
  than a codec that quietly does nothing. The gate reads the syntax tree of the
  sources, so the codec it checks is the codec the call really passes — a codec
  passed through a variable is not a codec the gate can check, and it fails the
  call rather than passing it. The gate's own reading is proved by fixtures
  (`OverlayCodecScanFixtureTest`): synthetic sources with a missing codec, a wrong
  codec, a codec the gate cannot read, a holder call without a hierarchy name, a
  payload that is a property of the class body and a hierarchy nobody holds each have
  to be found, and a well-formed source has to be found by none of them — a gate that
  cries into the void is not a gate.
- The name-based restore keeps its own coverage, and the holder's own suite says so:
  a name this build does not know comes back as no sheet, and the holder does not
  throw while it says so (`OverlayStateRestorationTest`).
- The trip through the platform's own saved-instance-state bundle is not proved
  here. [#2264](https://github.com/gazon1/sing/issues/2264) asks for the desktop
  test and puts Android UI instrumentation out of scope, so the device proof
  lives on its own: [#3393](https://github.com/gazon1/sing/issues/3393). It needs
  a host activity of its own, because the instrumented harness' host does not
  create its composition in `onCreate` and would key the platform's
  saveable-state registry differently on the two sides of a recreation.

## Out of scope

Three things were raised while this contract was reviewed, and are deliberately not
part of it:

- **The names of the holder's API.** The holder calls its overlay `sheet` and closes
  it with `dismissSheet()`, and this decision does not rename them. The names were
  fixed by
  [the consolidation decision](2026-12-05-overlay-state-and-dialog-state-are-one-holder.md),
  and a rename would touch every screen that owns an overlay for no gain in behaviour.
- **Where a codec and its payload live.** The codec of a hierarchy sits in the file of
  that hierarchy, next to the variants it describes, and so do the payload DTOs. Moving
  them into files of their own would be a large mechanical diff that changes no
  behaviour and makes the codec and the variant it describes harder to read together.
- **The picker's query.** The query is carried by the payload, and the field that
  holds it is a seeded local field — see
  [The picker's query](#the-pickers-query). The two are not two owners of one value,
  and the field is not made to read the payload while the sheet is open.

## Links

- [#2263](https://github.com/gazon1/sing/issues/2263) — the issue this record answers
- [#2264](https://github.com/gazon1/sing/issues/2264) — the mounted-screen test
- [#3393](https://github.com/gazon1/sing/issues/3393) — the platform's own bundle, out of scope for the issues this record answers
- [2026-12-05-overlay-state-and-dialog-state-are-one-holder](2026-12-05-overlay-state-and-dialog-state-are-one-holder.md)
  — the consolidation this builds on
- [2026-11-28-a-sheet-is-restored-by-the-name-of-its-class](2026-11-28-a-sheet-is-restored-by-the-name-of-its-class.md)
  — the name-based contract that still governs the singleton variants
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/components/OverlayCodec.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/components/OverlayState.kt`
