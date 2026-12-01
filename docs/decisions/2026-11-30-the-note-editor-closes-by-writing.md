---
title: "The note editor closes by writing"
date: 2026-11-30
status: accepted
tags: [notes, draft, navigation, back, persistence]
issue: "#2724"
---

# The note editor closes by writing

## Context

The note editor autosaves *into the note itself*: the draft is the note, and a
keystroke is written to the same row the editor is editing. There is no separate
draft store behind it — the note's title and body columns are the draft.

Leaving the editor was nevertheless a discard. `NoteEditorScreen` asked
"Discard changes?" whenever the draft was dirty, and `NoteEditor.closeEditor()`
called `discard()`, which reverted the draft to the last checkpoint and left the
repository alone.

Two things went wrong with that, and they compounded:

1. The question was asked about text that was about to be written anyway. The
   editor autosaves; the only thing the question protected was the *window*
   between the last keystroke and the debounce.
2. The discard did not merely skip a write — it armed one. The pending
   autosave still held the *old* draft, and it landed after the discard: the
   repository got the old body over the new one, and the note came back with
   the text the user had replaced. Closing the editor inside the debounce
   window therefore *lost* the body instead of keeping it (#2724).

The body has a second home for a moment: the editor widget's own state object.
`rememberEditorSession` forwards it to the ViewModel through a `snapshotFlow`,
which is asynchronous — the last keystrokes may still be on their way to the
ViewModel when the back press arrives. The Save button already closes that gap
by dispatching the HTML synchronously before it asks for the write.

The **title** has the same shape, one layer further down. It is a bridged text
field: the field owns the text, and the bridge pushes it to the ViewModel
through a `snapshotFlow` of its own. A back press in the same frame as the last
keystroke therefore wrote the title from *before* that keystroke — the body was
safe and the title was not, which is the same bug in a different field.

And a write is not the only thing that can be lost. The draft's `isNew` flag is
cleared by the *save hook*, which runs after the write gave the writer's lock
back: a close that queued behind that write read a draft that still said "new"
and **created the note a second time** — an upsert that overwrites whatever the
note holds and enqueues a second sync for the same row.

## Idea

The note editor's editor *is* the note. There is nothing to discard that is not
also the note's content, so a discard question in front of the back press is
the wrong shape: it asks the user to decide about a write the editor is going
to make anyway.

And the write does not have to outlive the screen. The earlier shape of this
decision — write on an application-lifetime scope, then pop — made the failed
write unrecoverable: the screen was already gone, so the only thing left to do
with a failure was to log it, and the text was gone with the screen. Writing
*before* leaving keeps the user in front of their own text while the write is
being decided.

## Decision

**Closing the note editor writes what is on screen, and the editor is left only
after that write succeeded. The discard question is gone from this screen.**

- `NoteEditor.closeEditor()` no longer calls `discard()`. It writes the draft
  and stops the rewrite watcher **when it actually leaves** — a write that fails
  leaves the editor open, and the watcher keeps running so a note rewritten from
  outside is still noticed.
- The write happens **before** the screen leaves. On success the ViewModel emits
  `NotesUiEvent.NavigateBack`, the screen's notification mapper turns that into
  `Notification.NavigateBack`, and the screen's existing
  `onNavigateBack = { navigator.back() }` pops. On failure the ViewModel emits
  `NotesUiEvent.CloseFailed`, the editor **stays open** with the text still on
  screen, and the next back press writes again.
  - The failure has its own event, and not `SaveFailed`. A failed *autosave* says
    nothing about the *close*, and the surfaces around the editor answer the two
    differently: the proposal card opens again when the close failed (the editor is
    still there) and stays closed when an autosave failed (the close is still
    running, and a change applied in that window would race the closing write).
- The editor's **input closes with the close _request_, not with the write**. The
  close has two steps, and they are not the same moment: the **request** is the back
  press, and the **write** follows it — after the screen has waited for the
  proposals' writes to settle. That wait is a window the user can type in, and a
  keystroke in it is text no store holds: the title's push lands *after* the closing
  write settled, and the writer is sealed by then, so the text is dropped exactly
  like the one #2724 is about.
  - So the screen makes the editor read-only **before it waits** — the title field
    and the rich editor — and opens the input again when the write fails, because
    the editor stays open then and the user has to be able to type and retry.
  - **The two facts are two flags.** "The input is closed" says whether the editor
    still accepts input; "a closing write is running" says whether a write may
    start. The request sets the first and the write sets the second, and a guard
    that read the first would refuse the very write the request asks for.
  - The closing write **repeats until the draft stops changing**:
    the repeat is the safety net for the dispatch that was already on its way when
    the input closed. The repeat lives in the base class, next to the lock it needs:
    `writeNowAndClose(isSettled)` writes, asks the caller whether the draft it
    wrote is still the draft on screen, and writes again while the answer is no.
    A successful write clears `isNew`, so the repeat is an UPDATE and not a second
    CREATE of the same note.
- **The formatting bar closes with the rest of the input.** The bar does not type
  into the editor: it applies the action to the rich text state and dispatches
  the result. A read-only editor does not stop it, so a Bold pressed while the
  editor was closing would change what the editor shows without changing what
  the store holds — the same silent loss as the keystroke, reached through a
  different surface. `EditorToolbar` therefore takes an `enabled` flag, and the
  note editor passes `enabled = !readOnly`. The link and AI sheets take no change
  either while the editor is closed: they insert a link into the content and
  start an AI action, and both reach the content the same way the bar does.
  `NoteEditorClosingInputTest.the formatting bar cannot change the content while
  the editor closes` pins it.
- **The AI proposal cards close with the editor, and a write that was already
  running finishes before the editor writes.** A proposal card applies a change by
  writing the **same note row** the editor's closing write writes:
  `ProposalDispatch.writeNoteRow` writes the note, not the draft, and it does so
  under the proposal's own lock — not under the editor's writer lock. Two locks,
  one row: a change confirmed while the editor is on its way out lands *after* the
  editor's write and puts the note back to what the card said, so the text the
  user just wrote is gone — the defect #2724 is about, reached through the card
  instead of through the keyboard.
  - So the card is **closed** while the editor closes. `ProposalCardsSection` takes
    an `enabled` flag — the way `EditorToolbar` does — and the note editor passes
    `enabled = !closing && !proposalsState.isFrozen`. A closed card does nothing.
  - And a write that was **already running** is not thrown away: the user asked
    for it, and it has already claimed its change. `NoteProposalsViewModel` counts
    the writes it has in flight, and the back press waits for that count to fall to
    zero (`settle()`) before it asks the editor to close. The editor's write is then
    deterministically the last one.
  - The freeze and the count are **one step**: a write either starts before the
    freeze — and is counted — or it is refused. Nothing slips in between.
  - **A close that failed opens the card again.** The freeze belongs to the close
    *attempt*: the editor stays open when the closing write failed, and a card that
    stayed closed would leave the user in an editor that cannot answer a proposal
    any more — the user could type and retry the save, but not answer the card. So
    the card's ViewModel takes the editor's events (`onEditorEvent`) and opens on
    `CloseFailed`. The card is the surface that knows whether it is closed, so the
    decision lives with it; the screen only forwards the event.
  - The card's closing is the editor's closing, so the **screen** coordinates it:
    it holds both ViewModels, freezes the card synchronously on the back press,
    and sends `NotesEditorIntent.Close` after the settle.
  - `NoteEditorClosingProposalTest` pins the closed card (a click on it does
    nothing), and `NoteProposalsViewModelTest` pins the coordination: a frozen card
    applies nothing, the close waits for the write that was already running, the card
    opens again when the close failed, and a failed autosave does not open it while
    the editor closes.
- **A settled writer takes no more edits.** The closing write *settles* when the
  draft it wrote is still the draft on screen. The navigation event is queued, not
  delivered, so the editor is still on screen in the window between the settle and
  the pop — and a keystroke there would carry a revision the seal refuses to
  write: the session is closed, so no write of it can land. Accepting the edit
  would leave the draft describing text that no store holds, and the keystroke
  would be lost exactly like the one #2724 is about. The draft therefore stops
  accepting changes once its writer settled: it keeps what was written, and the
  store holds it. The freeze belongs to the *session* that settled, so a writer
  that moved on to another entity keeps accepting edits.
  - `DraftMviViewModelClosingWriteTest.an edit after the closing write settled is
    refused` pins it, and `NoteEditorClosingWriteTest.an edit after the closing
    write settled is not accepted` pins it for the note: the note keeps what the
    closing write stored, and the draft does not describe anything else.
- **The editor leaves once.** The navigation event is queued, not delivered, so a
  back press can reach the editor between the write that succeeded and the pop
  that follows it. The `closing` flag that stops a second close while the first
  write is running therefore goes back only when the editor **stays open** — a
  failed write, where the next back press is the retry. An editor that leaves
  keeps the flag: a second back press in that window must not queue a second
  navigation, or the screen pops twice and the user falls two entries back
  instead of one. `NoteEditorClosingWriteTest.a second back press after a
  successful close does not leave the editor twice` presses back twice after a
  successful close and counts the navigation events.
  - The settle question is a **content** question, and the base class cannot
    answer it: a write clears the flags, so comparing whole drafts would read
    every write as a change. The caller supplies the predicate — the note
    editor compares the title, the body **and the note's id**.
  - The identity is part of the answer. Two notes can hold the same text — the
    user opened a second note with the same title and body while the first one
    was being written — and a comparison that only looked at the text called the
    second note *settled*: the closing write stopped without writing it, and the
    editor left with that note's text unwritten. "Same text" is not "same note".
- The write is the same writer the autosave uses, under the same lock. The base
  class gained one `protected` seam for it — `writeNowAndClose()` — which takes
  `writeLock` and reads the draft *inside* the lock: a write already in flight
  may have changed what the draft says (the note this editor created now
  exists), and a write built from the copy taken before the lock would create
  that note a second time. `writeNowAndClose()` returns an `Either`, never an
  exception: `persist` is an open function and may fail by throwing, and a
  throw that escaped would cancel the caller's coroutine and fail the write
  silently. Its `Right` carries the draft that was written, so the caller can
  tell what the store holds.
- **The closing write is the last write.** A write that is queued behind it —
  the autosave the debounce had already emitted, or an explicit save that
  captured its draft before the close — carries an **older** snapshot, and
  landing it after the close would put the older text back into the store with
  the editor already gone. The base class therefore keeps an explicit writer
  state: the closing write sets it, and every writer reads it inside the lock
  hold of its own write. A write that is already running lands before the
  closing write (the lock makes them take turns); a write that starts
  afterwards sees the state and refuses. The guarantee does not rest on the
  order in which the queued writers happened to ask for the lock.
  - The state is a **session number**, not a flag. One ViewModel outlives one
    editing session — the note editor's route reuses a single ViewModel for
    every *new* note — and a flag that `open()` cleared would be cleared while
    a write of the closed session was still queued. That write would then land
    with its older snapshot, which is the very defect the state exists to
    prevent. `open()` starts a new session, and a write is refused when the
    session it captured is not newer than the newest closed one.
  - **The session travels with the snapshot.** A write carries the draft it
    wrote, and a draft belongs to the session that produced it: the snapshot
    itself carries the session number, so a queued write knows whose text it
    holds. A session read at write time cannot tell two sessions apart — by
    then the editor may already hold another entity, and the queued snapshot
    would pass for the current session's and land after the closing write.
    `DraftState` therefore compares **content**, not whole snapshots: moving to
    another session does not make the draft dirty.
  - **The seal goes up with the request, not with the last write.** The close
    is a request, and the request seals the writer for the session it belongs
    to — so the writes queued behind it cannot land, not even when the editor
    moves on to another entity while the write runs. A seal raised only at the
    *end* of the write would leave that window open.
  - **A failed close rolls the seal back.** A write that stored nothing leaves
    the editor open with the text on screen, and the autosave of that text has
    to be allowed to run: a seal that outlived the failure would refuse it for
    the rest of the editor's life, and the edits would be lost one debounce at
    a time — the very defect #2724 is about.
  - A session that was **never** closed is not refused: the editor may have
    moved on to another entity without closing this one, and that session's
    write still has to reach the store. Only a session a closing write closed
    is sealed.
  - **The session seal alone is not enough: the snapshot also carries a
    revision.** The closing write stores the *live* draft, and the live draft
    may belong to a **later** session — the editor can move on to another entity
    while the write runs — and that later session is not sealed. A write queued
    behind the closing write would therefore pass the session check and put an
    older snapshot of that later session back into the store. The session
    answers *which* session produced a snapshot; it cannot answer *how old* the
    snapshot is. The revision does: it grows with every change of the draft, the
    closing write records the revision it stored, and a write may land only when
    it carries a **newer** revision — whatever session it belongs to. A
    snapshot that is newer still lands, because it carries text the closing
    write never stored.
    - The revision grows only on a **real change** of the draft: an edit that
      changes nothing keeps the revision, so the draft flow does not emit and
      no write is scheduled for it.
    - The revision seal is raised and rolled back **with** the session seal: a
      failed closing write stored nothing, and the autosave of the text the user
      still sees has to be allowed to run.
      - The watermark does **not** go back below what the closing write already
        committed. The closing write repeats until the draft stops changing, so it
        can commit one repetition and fail on the next — and the committed
        repetition is in the store. Rolling the watermark back to where it was
        before the close would let the write that is queued behind the closing
        write — carrying an older snapshot — pass the check and put the older text
        back over the text that was committed. The **session** seal goes back (the
        editor stays open); the **revision** watermark stays where the last
        committed repetition left it.
      - `DraftMviViewModelClosingWriteTest.a failed closing write does not roll the
        committed revision back` pins it: the closing write commits one repetition,
        the next one fails, and the older snapshot that was queued behind it does
        not reach the store.
    - `DraftMviViewModelClosingWriteTest.a stale autosave of a later session
      does not land after the closing write` pins it: the editor closes, another
      entity is opened while the closing write is suspended, the debounce fires
      with an older snapshot of that later session, and the stale snapshot does
      not reach the store after the closing write.
  - **The closing write is atomic.** The writer's lock is held for the whole
    closing write, not for one repetition of it. A write that is queued while
    the closing write runs used to slip in *between* two repetitions and put an
    older snapshot into the store — the closing write then stored the newest
    text again, so the store ended up right, but the older text had been written
    (and synced) in between. With the lock held for the whole write, no other
    write lands before it, and a write that is still queued when it ends lands
    after it — where the revision seal refuses it if it carries an older
    snapshot.
- The screen's back press flushes the editor's last keystrokes **before** it
  asks the ViewModel to close: `session.dispatchHtml()` then
  `NotesEditorIntent.Close`. Both the header's back button and the system back
  press go through that one function. The editor session is therefore created in
  the screen's entry point, not in its content — only the entry point holds both
  the session and the ViewModel.
- The **title** is flushed the same way, through the shared bridge instead of a
  note-editor-local copy of it. `rememberBridgedTextFieldState` gained an
  overload that takes a `TextFieldFlush` handle: the screen holds the handle,
  the bridge fills it in, and `flush()` pushes what the field holds *now* —
  before the write reads the draft. The handle is asked, not awaited, because
  the write cannot wait for a frame.
  - The push is declined in one case: when the upstream replaced the value and
    the field has not taken it yet. The field is then *behind*, and pushing what
    it holds would undo the replacement. The owned source's replacement count is
    what tells the two cases apart.
  - The handle is filled by the bridge and released when the field leaves the
    composition, so a flush after the screen is gone pushes nothing.
  - **The scope of #2724 is expanded here, deliberately.** The issue named the
    title field as out of scope ("it is saved by the same path and behaves the
    same way"). The closing write writes the note's **title** as part of the
    note, so a title that was not flushed is written stale: the body would be
    right and the title would be the text from before the last keystroke. The
    flush is therefore part of the closing write itself, not an unrelated
    improvement, and the scope of the issue is expanded to cover it. What stays
    out of scope is *generalising* the flush to the other editors — the task,
    project and tag editors still push their fields asynchronously — and that is
    a follow-up issue of its own.
- The writer owns the fact that the note **exists**. `AutosaveContext` carries the
  ids of the notes this writer created, set under the writer's lock right after a
  successful create, and a write creates the note only when the draft says "new"
  *and* the writer has not created it yet. The draft's `isNew` flag is cleared
  later, by the save hook, and cannot be the truth: it is cleared outside the lock,
  so a write that queued behind the save read a draft that still said "new".
  - The bookkeeping is keyed by the note's id, not a single flag. One writer can
    hold two editing sessions in turn — a new note, then another — and a creation
    that completes late must mark *its own* note. A single flag would let the first
    note's late creation mark the second note as created, and the second note's
    write would then update a row that was never created.
  - The bookkeeping is set when the **one** write succeeds. The creation and the
    outgoing links are a single repository call now, so there is no second
    operation that can fail between them: a failed write stored nothing, the
    writer does not know it created the note, and the retry creates it — and the
    write that follows updates the row the retry created.
    `NoteEditorCreationTest.a failed outgoing-links write stores nothing and the
    retry creates the note once` pins it.
- **A note write is one transaction.** The note's text and its outgoing links are
  written by one repository call — `updateContentAndLinks`, and
  `createWithContentAndLinks` for a note that does not exist yet — inside one
  `unitOfWork.write`. They were two calls, and a failure of the second left the
  first committed: a *failed* write had stored something after all.
  - That breaks the rule the seal rollback rests on. "A failed write stored
    nothing" is what lets a failed close roll its seal back and let the autosave
    of the text the user still sees run. A write that stored half of itself makes
    that rollback unsound: a write queued behind the closing write can then put
    an older text over a text that had been committed. One transaction makes the
    rule true again — either the note holds the new text **and** its links, or it
    holds neither.
  - The links are written with the text because they are one fact: a note whose
    text is stored and whose links are not has dead backlinks. They are not
    synced — no `DocType` describes them — so a failure here loses the column
    locally and nothing reconciles it later.
  - The accepted behaviour change: a failed write now stores **nothing at all**.
    For a *new* note, a failing links write means the note row is not created
    (it used to be created without its links). The editor reports the failure,
    stays open, and the retry creates the note.
  - The transaction is **opt-in**: it is the note editor's write that has to be
    one transaction, because the seal rollback rests on it. Other repositories
    that write content and links keep their two-call shape — making it a
    universal contract is a wider change than this decision takes. The human
    owner confirmed that scope on 2026-12-01.
- The save hooks speak about the note they wrote. `onSaved` and `onAutosaved` clear
  the live draft's `isNew` and `isDirty` only when the live draft is the note the
  write was about; a write that finished after the editor moved on to another note
  says nothing about that note. The base class states the same rule for the hooks
  it calls: a hook may speak about the draft it was given, never about the live one.
- `NoteEditorScreen` has no dialog, no `isDirty` check and no
  `DiscardChangesDialog`. The task create editor and the project editor keep
  theirs: their drafts are *not* the entity, so there is something there to
  throw away.
- The editor's events are collected **once**. The saved pill is driven from that
  one collection (`SavedPillState.pulse()`), because the event bus is a channel:
  a second collector would take half the events, including the "the write
  succeeded, leave" one.

## Rationale

The screen cannot flush and then pop without the same scope problem the task
detail had, so both options in the issue end at the same place: the write has
to outlive the ViewModel. But that conclusion only holds if the pop comes first.
Writing first removes the problem instead of working around it: the write runs
while the draft is still alive and while the user is still looking at the text,
so a failure is something the user can see and retry, not something that can
only be logged.

The alternative — keep the question and flush on "Discard" as well — keeps a
dialog in front of a gesture whose answer is already implied, and it keeps a
second path (the dialog's "Discard") that does something different from the
gesture (leave without writing). Two ways to leave, one of which loses text, is
the shape the bug had.

## Consequences

- The note editor never drops a body again: a keystroke inside the debounce
  window is written by the close, and it is written *before* the screen leaves.
  A keystroke that lands while that write runs is written too — the write repeats
  until the draft stops changing. And a keystroke that lands after the write
  settled cannot be written at all: the editor's input is closed from the close
  *request* on, and the draft stops accepting changes once its writer settled, so
  the note holds exactly what the editor showed.
- The editor's input closes **before** the screen waits for the other writes it
  owes a turn to. That wait — the proposals' settle — was a window in which the
  user could still type into an editor that was on its way out, and a title typed
  there was dropped: its push landed after the closing write settled, and the
  writer was sealed by then.
- The editor shows what the store holds. That is the whole point of closing the
  input: a surface that could still change the content after the closing write
  settled would show text the store does not have — the same silent loss, with
  the formatting bar as the way in.
- The proposal card closes with the editor, and the editor's write is the last
  one. A change confirmed *before* the back press is applied — and, when it
  changes the body, the editor's closing write then overwrites it with the text
  that was on screen. That is the editor's rule (the user's unsaved edits win),
  but it is a change the user asked for and did not get. One writer for the card
  and the editor is a bigger change, tracked in #3280. The human owner confirmed
  this residual on 2026-12-01: the editor's unsaved edits win, and the card's
  change stays tracked rather than fixed here.
- The card is closed for the length of the close **attempt**, not for the life of
  the editor: a close that failed leaves the editor open, and the card opens with
  it. A card that stayed closed after a failed write would look like a broken
  editor — the user could type and retry, but not answer a proposal.
- The title is safe in the same way. The flush is the bridge's own push, asked
  for at the moment the screen writes the draft, so it cannot be "one frame
  late" the way the awaited push was.
- A note is created **once**. A save and a close at the same moment, or a close
  that queued behind a save, no longer creates the note a second time. The
  bookkeeping is per note, so a second note is created even while the first one's
  creation is still in flight.
- A failed write is a visible failure, not a lost text: the editor stays open,
  the user still sees what they typed, and the next back press retries.
- `NoteEditor` does **not** require a `PersistenceScope` any more, and
  `NotesDiModule` does not supply one. The scope problem is gone with the pop
  that caused it.
- `DraftMviViewModel` gains exactly one **protected** member, `writeNowAndClose()` —
  `protected`, and documented as "the write a navigation owes". The mutation path
  stays final. The class now carries 22 functions, well over detekt's per-class
  limit, so it suppresses `TooManyFunctions` the way the other big view models do.
- The closing write is the **last** write: a queued autosave or a save that
  captured its draft before the close is refused instead of landing with an older
  snapshot. The writer state lives in the base class, next to the lock that
  makes the guarantee true.
- The refusal is **per editing session and per revision**: the snapshot carries
  the session it belongs to and the revision that says how old it is, and a
  write is refused when it carries a snapshot that is not newer than the one a
  closing write stored. The seal is raised when the close is *requested* and
  rolled back when the write fails. A failed close therefore leaves the writer
  open — the editor keeps storing what the user still sees.
- The note editor's back press is still answered by the screen's own
  `ImeAwareBackHandler`, so it is still not predictive (the remaining screens
  are tracked by #3301).
- `NoteEditorTest.closeEditor clears state without saving` is replaced by
  `NoteEditorClosingWriteTest.closing the editor inside the autosave debounce
  writes the typed body`, which asserts the repository holds the typed body
  after the close **and** still holds it after the editor's own scope is
  cancelled the way the navigation pop cancels it, and by
  `NoteEditorClosingWriteTest.a failed closing write keeps the editor open and
  the next back press writes the text`.
- `NoteEditorTest` keeps the editor-wide cases: `a keystroke during the closing
  write is written before the editor leaves`, `a save and a close at the same
  moment create the note once` and `a second new note is created even when the
  first creation is still in flight` (the last one lives in
  `NoteEditorCreationTest`).
- `NoteEditorCreationTest` also holds `a failed outgoing-links write does not
  create the note a second time`: the creation succeeds, the outgoing-links
  write fails, and the retry updates the row that is already there.
- The writer's own contract is pinned by two test files:
  `DraftMviViewModelClosingWriteTest` (a save and an autosave that come after
  the closing write do not write; a keystroke during the closing write is
  written; an autosave queued behind the closing write does not land after it;
  an autosave queued behind the closing write does not land after the editor
  moved on to another entity; a stale autosave of a **later** session does not
  land after the closing write) and `NoteEditorClosingWriteTest` (an autosave
  in flight when the editor closes does not overwrite the closing write; the
  two cases above).
- The shared bridge grew one overload and one handle
  (`TextFieldFlush`); `TextFieldStateBridgeTest` pins the guard that decides
  whether an on-demand push goes out, and `TextFieldStateBridgeUiTest` pins
  that the flush pushes what the field holds — and does not push twice.
- The desktop flow test that covered the discard dialog
  (`NoteEditorDiscardGuardFlowTest`) is now
  `NoteEditorBackPersistsFlowTest`: it asserts that a back press writes the
  body and that nothing is asked, plus that it writes the **title** that was on
  screen.
- `Maestro/flows/notes/01-edit-body.yaml` leaves the editor with the back
  button instead of the save button — the path the bug lived on — and waits for
  the note's snippet to appear before it kills the process.
- `Maestro/flows/notes/04-back-persists.yaml` is the same gesture with nothing
  between the keystroke and the back press: no `hideKeyboard`, so the keyboard
  takes the first back press and the second one leaves the editor. The body is
  read back out of the note's preview after a relaunch, so what the flow
  asserts is what the repository holds.

## Links

- Issue [#2724](https://github.com/gazon1/sing/issues/2724).
- Issue [#3328](https://github.com/gazon1/sing/issues/3328) — the follow-up: the
  flush belongs to the bridge, not to the note editor alone.
- Issue [#3280](https://github.com/gazon1/sing/issues/3280) — one writer for the
  editor and the proposal card: the card writes the note row outside the editor's
  writer lock, and the close has to settle the two by hand.
- ADR `2026-11-28-the-back-swipe-is-the-navigation-s-pop.md` — `PersistenceScope`
  and why a navigation-owed write cannot ride on the screen's scope. The task
  detail still needs it; the note editor does not.
- ADR `2026-11-28-draft-mvi-stays-app-owned.md` — the draft protocol stays
  app-owned. Its inventory line "`closeEditor` reverts to the last checkpoint"
  described the note editor's contract at the time; it does not hold any more, and
  this entry is why.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/DraftMviViewModel.kt`
  — `writeNowAndClose()`, the session seal and the writer state.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/DraftState.kt`
  — the snapshot that carries its session, and the content comparator that keeps
    `isDirty` honest across a session change.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/textfields/TextFieldStateBridge.kt`
  — the flush handle and the overload that fills it in.
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/notes/presentation/viewmodel/NoteEditor.kt`
  — `closeEditor()`.
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/notes/presentation/screen/NoteEditorScreen.kt`
  — the back press.
