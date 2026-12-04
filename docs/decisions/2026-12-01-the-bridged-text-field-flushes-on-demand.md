---
title: "The bridged text field flushes on demand"
date: 2026-12-01
status: accepted
tags: [text-field, bridge, flush, draft, persistence, navigation]
issue: "#3328"
---

# The bridged text field flushes on demand

## Context

The bridge pushes a bridged field's text upstream asynchronously — the push is
observed, so it lands a beat after the keystroke. A screen that writes what the
field holds therefore has to ask for the push to happen *now*, or it writes the
text from before the last keystroke.

The note editor was the first to ask, through a `TextFieldFlush` handle the screen
held and called before its write; the decision behind that
(`2026-11-30-the-note-editor-closes-by-writing.md`) left generalizing the flush to
the other editors that bridge a text field as a follow-up — [#3328].

The task create editor, the chat, the external agent, the project editor, the
calendar sync save, the saved agenda save and the attachment annotation were the
same shape without the ask: their save, send or submit wrote the text from before
the last keystroke, and a keystroke inside the debounce window was dropped.

## Decision

**The flush belongs to the bridge, not to the editor that happened to need it.**

- The bridge exposes it through its overloads: the one for an [OwnedText] source
  takes the handle as a required parameter (the screen writes what the field
  holds); the one for a [StaticText] source takes it as optional (the screens
  that write ask for it, the rest do not).
- The handle is the screen's to hold. The screen that writes — saves, sends,
  submits, closes that write — keeps the handle and calls `flush()` before the
  write.
- The flush is guarded by **who is ahead**. A field that holds what the upstream does
  not is ahead: its text is the pending edit, and the flush sends it. A field that
  holds less than the upstream is behind: the upstream replaced the value and the
  field has not taken it yet, and pushing what the field holds would undo the
  replacement — a cleared draft comes back. An **owned** source declares the
  replacement with its revision; a **static** source has no revision, so the bridge
  recognises replacement from the upstream's own movement and from a bounded
  generation ledger of pushes still in flight. The static-source check is still
  content-based: if upstream deliberately rewrites to a previously-pushed value,
  static sources cannot distinguish that from lag; such mutable
  externally-rewritten sources should use [OwnedText]/revision.
- **A value is delivered once.** The observed push, the on-demand flush and the
  disposal flush can all see the same field text; the bridge remembers the last
  text it handed to the upstream and does not hand it out again. An owner that
  flushes on the way out therefore cannot produce a second write through the
  bridge's own disposal.
- **The push ledger is bounded.** A push is acknowledged when the upstream echoes
  it back, so the ledger keeps the pushes still in flight, not every prefix a
  long typing session produced. When the ledger exceeds its character budget the
  oldest acknowledged pushes are forgotten first; the newest push is never
  evicted. `shortcut: an echo older than the budget is read as a rewrite, upgrade
  when a source can report acknowledgement of a specific push.`
  The budget is soft: an unacknowledged push is never forgotten, because its late
  echo would be read as an external rewrite. A hard limit therefore sits above it —
  past it the oldest unacknowledged pushes are evicted, so the ledger's memory is
  bounded even when the upstream never acknowledges. The newest push is never
  evicted.
  The hard limit is a real ceiling: a value too long to be a key is held under a
  bounded fingerprint of itself — its length and the SHA-256 of its bytes — so
  even a single oversized paste cannot put the ledger over the limit. The ledger
  still answers "did the field push this value?" for that value: the fingerprint
  stands for it. A value and a fingerprint live in separate key spaces, so
  neither can be taken for the other. The fingerprint's identity is
  probabilistic — no bounded key can stand for every value of every length
  without a collision — but a 256-bit digest makes that practically
  unreachable, and the alternative is a merged push, which the bridge reads as
  an external rewrite and which overwrites newer text.
  The ledger's order is the order of the pushes: a value that is pushed again
  becomes the newest entry. A re-pushed value is in flight anew, and an entry
  that kept its old slot could be evicted as one of the oldest while a newer
  value was still in flight — its late echo would then be read as an external
  rewrite and would overwrite the newer text.
- **The push on the way out belongs to a screen that writes on the way out.** A
  screen that writes the draft as it is left asks for the push there. A screen
  that writes at a moment of its own choosing — a save, a submit — does not: the
  push on the way out would hand the upstream the text of a draft the person
  threw away, and the draft the discard cleared would come back. The create
  editor is that screen: it saves or discards, and never writes on the way out.
  The editor closes the draft against a late edit as well: an edit that arrives
  after the discard is a delivery that was already on its way, and it must not
  be written back into the store.
- **A flush asked for on the way out is asked for by the component that owns the
  field.** The bridge unbinds a handle when the field leaves the composition, and
  Compose disposes in the reverse order of registration — a parent's `onDispose` runs
  *after* its children's. A parent that flushes on the way out therefore flushes a
  handle that is already unbound, and the flush does nothing. The component that owns
  the field asks for it in its own disposal, registered *after* the field, so it is
  disposed *before* it and the handle is still bound. The handle keeps its unbind:
  a bound callback that outlives its field is the stale callback the unbind exists
  to prevent.
- **A write that has to outlive its ViewModel needs its own ownership.** A screen
  that writes on the way out — a draft flushed as the page is left — writes from a
  ViewModel that is being destroyed at that very moment. A write on the ViewModel's
  own scope is cancelled with it, and the last edit never reaches the database. Such
  a write runs on a scope that belongs to the write (`ProjectDetailDraftWriter`, the
  same shape as `TaskDetailDraftWriter`), and the failure is reported through the
  ViewModel's crash reporter, because the screen that would have shown it is gone.
- **The flush that navigates is awaited.** A flush is not a "the write has started"
  signal; it is the write's outcome. `flushDraft()` suspends until the write has
  landed and returns `Result<Unit>`. A screen that leaves on the result leaves only
  when the edit is in the repository; a screen that gets a failure stays, and the
  failure is told to the user. The write still belongs to the writer — awaiting it
  does not make the caller its owner, and a caller that is cancelled while it waits
  does not cancel the write.
  The task detail answers with the write itself rather than with a suspended call:
  `flushDraft()` hands back the `Deferred<Result<Unit>>` it started, so the disposal
  can ask without waiting and the navigation can await it.
- **A path that can wait awaits the write; a teardown cannot.** The distinction is
  not *who* asked — the person and the system both leave the screen — but *what the
  path is*. A path that is still alive while the write runs can wait for it: the task
  detail's back button asks the fields for their push — the bridge pushes a beat
  after the keystroke — then awaits the write and navigates only when it landed; a
  refused write keeps the person on the screen with the failure told to them. A
  teardown cannot wait: the composition is torn down, the ViewModel is destroyed,
  and there is no scope left to suspend in. The system back and the predictive
  gesture are teardowns rather than decisions — they arrive as one, and the screen
  is gone before a suspending write could be awaited. That path is best-effort: the
  write rides the writer's scope and lands on its own, and a failure is reported to
  the crash reporter, because the screen that would have shown it is gone. A screen
  that *can* wait and does not is a different bug: the edit is written twice, or
  written after the screen is gone.
- **One write mechanism.** The debounced edit and the explicit flush write through the
  same path. A flush is one write — it waits for the write that is already running
  instead of writing the same draft a second time, and the debounce that wakes up
  after a flush does not write the draft the flush has already written. Disposal
  keeps at most one follow-up write when an in-flight write completes and a newer
  dirty revision remains. The values a write carries are read *inside* the lock:
  the writer's scope runs on a background dispatcher, so two writes can reach the
  lock in an order that is not the order they were started in, and a snapshot taken
  before the lock could land after a newer write and undo it.
  The task detail keeps the same mechanism, and keeps it with **one authoritative
  record of the write it started**: the record holds the values the write carried and
  whether it landed. Both triggers start their write on the writer's scope —
  the debounce's *timer* belongs to the screen and is cancelled with it, but the write
  the timer starts belongs to the writer, because the teardown that flushes the draft
  is one of the callers of that write. A flush that meets a running write of the same values waits for
  that write instead of writing the draft again; a debounce that wakes up after the
  flush finds the values already written and writes nothing; a write that was refused
  does not count as written, and the next flush tries again. One write has one
  outcome, and every caller that awaits it sees that outcome.
- **The draft write is narrow.** A project draft flush updates the name and
  description it owns, not the whole project row. A full-row read-modify-write can
  carry a stale close, colour, or parent back over a change that landed in the
  meantime; the narrow update leaves every field the draft does not own exactly as
  it is. Writes of the same project are serialized by the app-scoped
  `ProjectWriteCoordinator`; serialization is the guarantee, not stale-drop.
- **A write that was refused is not repeated behind the user's back.** The debounce
  writes what changed; a value it already tried is not tried again, because the user
  was told and a second attempt would only tell them twice. The explicit save
  (`flushDraft()`/back) and disposal are different: the user asked, or disposal is the
  last chance the edit has, so both try again. `flushDraft()` returns the write
  outcome; UI back navigates only on success.
  "The same value" means the same *edit*, not the same text: the count of the edits
  the person made is part of what identifies a write, so words typed again after a
  refusal are a new edit and are written, while the refused edit of those words is not
  tried again. The count lives where the text lives: the task detail keeps it in the
  slot that owns the write, the project detail keeps it in the draft state that owns
  the text.
- **The screen says which fields take part in its submit.** The attachment annotation
  edits its offsets only while the note is created, and shows the quoted words only
  while it is created. A submit therefore flushes the fields that take part in it:
  the quote and the offsets when the note is created, the note alone when it is
  edited. A field that is not part of the form does not take part in the submit.

### The project detail's draft

The draft owns the text while the screen is open. The rules below are the contract
between the field, the draft and the repository.

- **Who owns the text.** The draft (`ProjectDetailDraftState`) owns the name and the
  description from the first keystroke until the repository accepts them. The field
  is a view of the draft; the repository holds the copy that survives the screen.
- **Who may rewrite the upstream.** The repository may — a sync from another device, a
  rename made on another screen. The draft takes such a rewrite only while it holds
  no unsaved edits. A rewrite that arrives while the user is typing waits, and the
  next write carries the user's text over it.
- **What happens on conflict.** The user's unsaved edits win, on every path: a dirty
  draft is never re-seeded.
- **What the flush guarantees.** That the write has landed, or that it has not. The
  result says which.
- **What dispose does.** It asks for the write and does not wait: it is not a
  suspending context, and the screen it tears down is the thing that asked. The write
  belongs to the writer, so it lands whether or not the screen is still there.
- **Who is responsible for the write completing.** The writer's scope. The ViewModel
  starts the write and remembers it; the writer owns it; only the writer's scope can
  cancel it.
- **The draft counts the edits the person made.** The count of the replacements — the
  revision of the name and of the description — says how often the text was rewritten
  from outside; the count of the edits says how often the person touched the field. A
  write is identified by the edit it carries, so the same text typed again after a
  refused write is a new edit, and it is written. The count travels with the values of
  a write, so the debounce — which drops a value it has already seen — does not fold
  the new edit into the refused one.

## Consequences

- A keystroke inside the debounce window is written by the screen's flush before
  the write, and the write carries what is on screen.
- Editors that do not write what the field holds never ask and never hold a
  handle.
- The create editor's fields do not push on the way out, and the create editor
  ignores an edit that arrives after the discard: the thrown-away text stays
  thrown away, and the next editor starts empty.
- `TextFieldStateBridgeUiTest` pins that the flush pushes what the field holds —
  on an owned source and on a static one.
- A static upstream that is replaced from the outside is recognised by its own
  value, so a flush in the window before the field has taken the replacement
  declines instead of pushing the field's stale text back. The window is the
  reason the recognition lives in the bridge: the upstream→field pull is an
  effect, and a screen's write can land before it runs. `a_flush_does_not_push_a_cleared_static_upstream`
  pins it.
- The recognition cannot tell an upstream that replaced the value with a text the
  field pushed *earlier* from an upstream that lags behind. The lagging case wins,
  the same trade-off the owned source solves with its count.
- A flush that is asked for in a disposal is asked for by the field's owner. The
  project detail's hero owns its two fields, so the hero asks for the flush when it
  leaves the composition — and the page's own disposal asks the ViewModel for the
  write. `ProjectHeroFlushTest` pins the order: the upstream in that test accepts a
  delivery only while the composition is torn down, so a delivery there can only be
  the flush the hero asked for.
- The project detail's flush write runs on the writer's own scope, so it survives the
  ViewModel's destruction. `the flush write survives the destruction of the ViewModel`
  pins it: the ViewModel is closed right after the flush, and the repository still
  receives both edited fields.
- The project detail's flush is awaited, and the screen's back button navigates on the
  result: the write lands before the screen goes, and a refused write keeps the user
  on the screen with the failure told to them.
- The task detail's back button waits for the write the same way. The system back and
  the predictive gesture are teardowns rather than decisions: they cannot wait, so their
  disposal asks for the write and lets it land on the writer's scope.
- One flush is one write. The flush waits for the write that is already running, the
  debounce that wakes up after it does not write the same draft again, and the
  disposal that follows a flush does not write it a second time. The rules of the
  matrix are pinned by `ProjectDetailDraftFlushTest`: the awaited flush, the flush
  that meets the debounce, the disposal that follows it, the refused write, the edit
  made after the flush, and the cancelled write.
- A refused write is reported once and is not reported as a saved draft. The debounce
  does not try the same value again; the explicit save and the disposal do. A value the
  person typed again after the refusal is a new edit, and the debounce writes it.
  `a new edit of a refused value is written` pins it for the project detail, and
  `a value the person types again after a refusal is written` for the task detail.
- Project writes going through `UpdateProjectUseCase` can be coordinated by an
  app-scoped `ProjectWriteCoordinator` (per-project lock). The coordinator
  serializes writes; it does not stale-drop a write on a generation barrier,
  because dropping a full-row snapshot write can discard an independent field
  change. This covers coordinated project-detail/editor/update paths, but it is
  not a repository-wide optimistic version check for every possible project write
  path.

## Links

- Issue [#3328](https://github.com/gazon1/sing/issues/3328) — this decision.
- ADR `2026-11-30-the-note-editor-closes-by-writing.md` — the note editor's flush;
  the follow-up generalized it.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/textfields/TextFieldStateBridge.kt`
  — the handle and the overloads that fill it in.
