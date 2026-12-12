---
name: singularity-todo-rich-editor
description: The shared rich-text (WYSIWYG) editor for Kotlin Multiplatform, built on com.mohamedrejeb.richeditor:richeditor-compose 1.2.1 and exposed through core/ui/rich. Use when adding or modifying the Notes editor, the Note preview, the Task description field, EditorSession, EditorAction, EditorToolbar, the internal-link picker, the external-link dialog, wikilink extraction from HTML, or markdown-to-HTML conversion.
---

# Skill: The Rich-Text Editor (Notes and Task Description)

## When to Use This Skill

Two features use the editor today:

- **Notes** — the note editor (`feature/notes`), the note preview, and the note's
  canonical body (`NoteBody`).
- **Task description** — the description field of the task detail and create editors
  (`feature/tasks/.../detail/TaskDescriptionField.kt`).

Both go through one shared package. This skill is that package's contract: what a
feature may call, what a feature still owns, and where the library is not allowed to
appear.

## The Boundary

The editor library (`com.mohamedrejeb.richeditor:richeditor-compose`) is a stateful
document model: a mutable tree, an undo history, a serialiser, and a set of
`internal` classes. Exactly one package names it:

```
shared/src/commonMain/kotlin/com/singularity/todo/core/ui/rich/   ← the adapter
        │
        ├── EditorSession.kt      the state, the baseline, the dispatch
        ├── EditorAction.kt       the formatting vocabulary
        ├── EditorToolbar.kt      the bar, and the apply/isActive tables
        ├── RichTextSurfaces.kt   RichTextEditor / RichTextEditorField / RichTextContent
        ├── RichTextCodec.kt      HTML ⇄ Markdown
        ├── LinkUrlDialog.kt      the external-link dialog
        ├── InternalLinkPickerSheet.kt  the generic note+task picker
        └── LinkResult.kt         LinkResult, LinkKind, LinkKind.urlFor

feature/notes ──┐
                ├──▶ core/ui/rich ──▶ com.mohamedrejeb.richeditor
feature/tasks ──┘
```

The library is declared as `implementation` in `:shared`, so no other module can
import it — the compiler refuses. `:desktopApp` declares it for its **tests** (its
tests drive the library's surfaces; its production sources name nothing of it).
The architecture gate `RichTextVendorBoundaryTest`
(`shared/src/jvmTest/.../arch/`) holds the rule inside `:shared`: **in production,
only `core/ui/rich` may name the library.** Tests may name it — a test of the
adapter's behaviour has to.

The session keeps the library's state **private**: nothing hands it out, and no
feature can read or write the document as a library object. Kotlin's `internal` is
module-wide, so the gate — not a visibility modifier — is what keeps feature code
out of the adapter.

**A feature must not:**

- import `com.mohamedrejeb.richeditor.*`;
- build a `RichTextState` of its own;
- call `setHtml` / `toHtml` / `setMarkdown` / `toMarkdown` on its own;
- reach into the paragraph tree to read a document (it is `internal` — read the HTML);
- reach for the session's state (it is private — ask the session).

**A feature must:** ask the session for the document's HTML, ask the codec for a
projection, and render through the shared surfaces.

## The Public API

### The session

```kotlin
val session = rememberRichTextSession(key = noteId, initialHtml = bodyHtml) { html ->
    viewModel.onIntent(NotesEditorIntent.EditBody(html))
}
```

| Call | What it does |
|---|---|
| `rememberRichTextSession(key, initialHtml, onHtmlChange)` | the session for one document |
| `session.html` | the document as the editor renders it |
| `session.isEmpty` | the document holds no text |
| `session.canUndo` / `session.canRedo` | the library's history |
| `session.replaceContent(html)` | the content was rewritten from outside |
| `session.flush()` | dispatch the document now |
| `session.apply(action)` | apply a formatting action and dispatch |
| `session.insertLink(url, text)` | put a link in the document |
| `session.select(range)` | move the caret or select a range |
| `session.undo()` / `session.redo()` | the history |

### The surfaces

```kotlin
RichTextEditor(session = session)              // the editable surface, with a container
RichTextEditorField(session = session)          // the editable surface, in the caller's text style
RichTextContent(html = html)                   // the read-only surface
```

### The toolbar and the actions

```kotlin
EditorToolbar(
    session = session,
    onLinkClick = { showExternalDialog() },        // null hides the action
    onInternalLinkClick = { showPicker() },       // null hides the action
    trailingAction = { /* the feature's own action, e.g. the Notes AI button */ },
)
```

`EditorAction` is the vocabulary (`Bold`, `Italic`, `Underline`, `Strike`, `Code`,
`H1`–`H3`, `Bullet`, `Ordered`, `Quote`, `AlignLeft`/`Center`/`Right`,
`ExternalLink`, `InternalLink`, `RemoveLink`). Each action carries a `Target` —
`DOCUMENT`, `EXTERNAL_LINK`, `INTERNAL_LINK`, `REMOVE_LINK` — and the toolbar
switches on that: the link actions are the caller's business, everything else lands
on the document. A new action says what it needs.

### The links

```kotlin
LinkUrlDialog(onConfirm = { url -> session.insertLink(url = url, text = url) }, onDismiss = {})

InternalLinkPickerSheet(
    onSearch = { query -> notes + tasks },        // the caller merges its own sources
    onSelected = { result ->
        session.insertLink(url = result.kind.urlFor(result.id), text = result.title)
    },
    onDismiss = {},
)
```

`LinkKind.urlFor(id)` produces `note://<id>` or `task://<id>` through
`core/links/InternalLinkSchemes` — the app's link vocabulary. Read such a link back
with `InternalLinks.parse`; do not parse the scheme by hand.

### The codec

```kotlin
RichTextCodec.markdownToHtml(markdown)   // Markdown → the editor's canonical HTML
RichTextCodec.htmlToMarkdown(html)       // the editor's canonical HTML → Markdown
```

## The Session's Four Rules

These are the rules the shared session holds, and they are the reason the session
exists. They are pinned by `EditorSessionTest` and `RichTextSessionUiTest`.

1. **Identity.** The session is keyed to the document (`key = noteId`). A different
   key is a different document: a fresh state and a fresh history. A *new callback*
   is not a new document — the callback is read through `rememberUpdatedState`, so
   the selection and the history stay where they were.
2. **Baseline.** The loaded content is the baseline, normalised through the editor.
   The load is therefore never dispatched back as an edit. There is no "skip the
   first emission" guard: a positional guard (`drop(1)`) would drop a real edit made
   before the flow's first emission, along with the phantom.
3. **Replacement.** A rewrite from outside the editor — a proposal, a sync, a
   restored draft — reaches the editor as `replaceContent(html)`. The baseline moves
   with it, so the replacement is not echoed back as a user edit, and the next
   keystroke dispatches the *new* content, never the stale one.
4. **Flush.** The dispatch is observed, so it lands a beat after the edit. A save or
   a close issued in the same frame as the last keystroke would write the text from
   before it: `flush()` closes that gap, and it is a no-op when the dispatch has
   already happened. **Flush before every save, and before every close that keeps
   the document.** A close that *discards* the draft must not flush it: the create
   editor saves or throws the draft away, and a dispatch on the way out would hand
   the upstream the text of a draft the person threw away — see the Task
   Description below (`flushOnDispose = false`).

One more, easy to get wrong: the session observes the document's **snapshot-backed
state** and dispatches its **HTML**, not the text alone. A change that leaves the
text alone — an alignment, a list — is still a change the owner has to hear about,
and watching the text would not have shown it.

## Who Owns What

The adapter owns the *mechanics*: the state, the baseline, the observation, the
dispatch, the formatting, the link insertion, the conversions.

The feature owns the *policy*, and the two features' policies differ:

| | Notes | Task description |
|---|---|---|
| The document | `NoteBody` — HTML is canonical | the task's `description` HTML |
| The save | the editor autosaves; `Close` writes the draft | the detail autosaves into the row; create saves explicitly |
| The draft | the ViewModel's draft, written on close | `TaskDraftSlot` (detail) / `DraftStore` (create) |
| The navigation | back *writes* the draft and leaves | back flushes the draft, then navigates |
| The rewrite | `bodySource.revision` → `replaceContent` | `source.revision` → `replaceContent` |
| The URI routing | the app's URI handler (`rememberAppUriHandler`) | the app's URI handler, installed around the read-only surface |

The adapter is deliberately ignorant of all of it: it never saves, never writes a
draft, never navigates and never decides where a link leads.

## Notes

### The editor screen

`feature/notes/presentation/screen/NoteEditorScreen.kt` holds the session **at the
screen entry**, not in the content: the back gesture has to flush the editor's last
keystrokes into the draft before the draft is written, and only the screen entry
holds both the session and the ViewModel.

```kotlin
val session = rememberEditorSession(editorState.draft) { html ->
    viewModel.onIntent(NotesEditorIntent.EditBody(html))
}
```

`feature/notes/EditorSession.kt` is the Notes-facing wrapper over
`rememberRichTextSession`. It adds one thing: the reconciliation of a rewrite. The
body's `revision` says "the content was replaced rather than typed" — a proposal
applied to the note, a sync from another device — and the wrapper calls
`session.replaceContent(...)` when it moves.

Two flushes in that screen, both of them load-bearing:

```kotlin
titleFlush.flush()
session.flush()
onSaveNow()
```

The same pair runs on back (`onBack`). The regression test for the whole chain is
`NoteEditorFieldFlowTest.the_body_typed_in_the_editor_reaches_the_note` (desktopApp).

### The canonical body

`feature/notes/domain/model/NoteBody.kt` holds the canonical **HTML**. Every other
representation is a projection:

| Projection | Computed | Stored |
|---|---|---|
| `plainText` | on write | as the `wordCount` / `charCount` columns |
| `markdown` | on demand | never |
| `outgoingLinks` | on write | as the `outgoing_links` column |

`NoteBody.fromMarkdown` and `NoteBody.toMarkdown` delegate to `RichTextCodec`; the
file itself names no vendor type. `NoteContentMapper` (`feature/notes/domain/`) is
the Notes-facing façade over the same codec — the AI tools, the seed writer and the
rewrite watcher all ask it.

### Outgoing links

`feature/notes/domain/logic/OutgoingLinksExtractor.kt` parses the editor's HTML for
anchors whose `href` uses the app's schemes (`note://`, `task://`), and returns the
targets in order, each once. It knows the *shape* of the editor's output — a link is
an anchor with an `href` — and it knows nothing about what a scheme is: that is
`core/links/InternalLinks`' job.

## Task Description

`feature/tasks/presentation/components/detail/TaskDescriptionField.kt` uses the
same session, with two rules of its own:

- **Two sources.** `OwnedText` (the detail: the value can be rewritten by the owner)
  and `StaticText` (the create screen: the value is loaded once and the field owns it
  afterwards). Which one a screen uses is a compile-time property of the parameter,
  not a runtime question.
- **Document style.** In the detail the description is text until it is tapped. That
  is what makes links work: the read-only surface hands a tap on a link to the app's
  URI handler, while the editable surface has no link tap.

The field binds a `TextFieldFlush` handle so the screen can ask for the dispatch to
happen *now* — the create screen saves through it, and the detail flushes it on the
way out. `flushOnDispose = false` is what the create editor uses: it saves or
discards, and a dispatch on the way out would hand the upstream the text of a draft
the person threw away.

## The Gate

`shared/src/jvmTest/kotlin/com/singularity/todo/arch/RichTextVendorBoundaryTest.kt`
reads every production source set that can name the library — `:shared`'s commonMain
and platform sets, and `:desktopApp`'s main — and fails on any file outside
`com.singularity.todo.core.ui.rich` that names it. It reads the **declared**
package, not the path, and it reads the session's state seam as well: a
production file outside the adapter may not name the state either. The roots it
scans are the task's inputs, so a change to one of them runs the gate again.

It runs in `:shared:archTest`, which CI and `./check.sh` both run. A new file that
reaches for the library fails the build; the fix is to go through the adapter.

## Limitations of the Library

### What the Desktop harness does not cover

The Desktop Compose harness types into the editor's own text field. It is not the
Android IME, and it does not stand in for it:

- **Composition** — a dead key, an autocorrect, a candidate window and the
  composing text that is not yet a character are the IME's business, and the
  harness does not have them.
- **Paste** — the clipboard is the platform's, and pasting rich content (an
  anchor, a list, a heading) into the editor is not the same as typing text.

A defect in either needs an Android device test. A green Desktop test says that
the session's dispatch, the baseline and the flush hold — it does not say that the
IME behaves.

That device test is **not** part of the shared-editor change: the gap is recorded,
not closed. Report it as a gap, and never report a Desktop run as IME or paste
coverage.

- **Quote/blockquote** — the library has no blockquote toggle, so `EditorAction.Quote`
  is a no-op and the toolbar does not offer it.
- **Tables and images** — the HTML ⇄ Markdown round trip is lossy.
- **Keyboard shortcuts** — `RichTextEditor` has no `onKeyEvent`; undo and redo are
  buttons.
- **The paragraph tree** — `RichParagraph` and its children are `internal`. Read the
  HTML, never the tree.
- **`setHtml` does not create history.** An edit does (`addTextAfterSelection`), so
  the undo button reflects the edits and not the load.

## Files Reference

| File | Purpose |
|---|---|
| `core/ui/rich/EditorSession.kt` | `EditorSession`, `rememberRichTextSession` — the state, the baseline, the dispatch |
| `core/ui/rich/EditorAction.kt` | the formatting vocabulary and each action's `Target` |
| `core/ui/rich/EditorToolbar.kt` | the bar; the pure `apply()` / `isActive()` tables |
| `core/ui/rich/RichTextSurfaces.kt` | `RichTextEditor`, `RichTextEditorField`, `RichTextContent` |
| `core/ui/rich/RichTextCodec.kt` | `markdownToHtml`, `htmlToMarkdown` |
| `core/ui/rich/LinkUrlDialog.kt` | the external-link dialog |
| `core/ui/rich/InternalLinkPickerSheet.kt` | the generic note+task picker |
| `core/ui/rich/LinkResult.kt` | `LinkResult`, `LinkKind`, `LinkKind.urlFor` |
| `feature/notes/EditorSession.kt` | the Notes wrapper: the rewrite reconciliation |
| `feature/notes/presentation/screen/NoteEditorScreen.kt` | the Notes editor screen |
| `feature/notes/presentation/screen/NotePreviewScreen.kt` | the read-only note view |
| `feature/notes/domain/model/NoteBody.kt` | the canonical HTML body and its projections |
| `feature/notes/domain/NoteContentMapper.kt` | the Notes-facing façade over the codec |
| `feature/notes/domain/logic/OutgoingLinksExtractor.kt` | the anchors the editor wrote |
| `feature/tasks/.../detail/TaskDescriptionField.kt` | the task description field |
| `shared/src/jvmTest/.../arch/RichTextVendorBoundaryTest.kt` | the boundary gate |
