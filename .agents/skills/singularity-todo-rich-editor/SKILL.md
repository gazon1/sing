---
name: singularity-todo-rich-editor
description: The shared rich-text (WYSIWYG) editor for Kotlin Multiplatform, built on com.mohamedrejeb.richeditor:richeditor-compose 1.3.0 and exposed through core/richtext (the conversions) and core/ui/rich (the Compose adapter). Use when adding or modifying the Notes editor, the Note preview, the Task description field, EditorSession, EditorAction, EditorToolbar, the editor configuration policy, code blocks, presentation-only highlights, the internal-link picker, the external-link dialog, wikilink extraction from HTML, or markdown-to-HTML conversion.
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
`internal` classes. Exactly two packages name it, and the split is by what a
caller needs:

```
shared/src/commonMain/kotlin/com/singularity/todo/core/richtext/   ← the engine
        │
        └── RichTextCodec.kt      HTML ⇄ Markdown — a DOMAIN may ask for this

shared/src/commonMain/kotlin/com/singularity/todo/core/ui/rich/     ← the adapter
        │
        ├── EditorSession.kt      the state, the baseline, the dispatch
        ├── EditorAction.kt       the formatting vocabulary
        ├── EditorToolbar.kt      the bar, and the apply/isActive tables
        ├── RichTextSurfaces.kt   RichTextEditor / RichTextEditorField / RichTextContent
        ├── RichTextEditorPolicy.kt  the app's configuration of the editor (1.3)
        ├── CodeBlockLanguages.kt the languages a code block may be written in
        ├── CodeBlockLanguageDialog.kt  the dialog that asks for one
        ├── LinkUrlDialog.kt      the external-link dialog
        ├── InternalLinkPickerSheet.kt  the generic note+task picker
        └── LinkResult.kt         LinkResult, LinkKind, LinkKind.urlFor

feature/notes/domain ─────▶ core/richtext ──▶ com.mohamedrejeb.richeditor
feature/notes/presentation ┐
feature/tasks/presentation ┴▶ core/ui/rich ──▶ com.mohamedrejeb.richeditor
```

The library is declared as `implementation` in `:shared`, so no other module can
import it — the compiler refuses. `:desktopApp` declares it for its **tests** (its
tests drive the library's surfaces; its production sources name nothing of it).
The architecture gate `RichTextVendorBoundaryTest`
(`shared/src/jvmTest/.../arch/`) holds the rule inside `:shared`: **in production,
only `core/richtext` and `core/ui/rich` may name the library.** A test inside the
adapter's own packages may name it; a test outside them goes through the session
or the codec, like any other caller.

The gate holds two more directions too: **a production file in a `domain` or a
`data` package may not reach `core/ui/rich`**, and **a file in `core/richtext`
may not reach it either.** The model does not depend on the screens — a
conversion is asked of `core/richtext`, and a session belongs to a screen. That
rule is what keeps the domain out of the UI package; the Notes domain once
imported `core/ui/rich.RichTextCodec` for a serialiser, and the import was
invisible to the library rule because it named no library type. The fourth rule
keeps the engine *below* the UI, so the two packages cannot form a cycle.

Both layer rules watch **both doors** into the package: the import list, and the
fully qualified use that needs no import at all.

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
projection, and render through the shared surfaces. **A domain must not import
`core/ui/rich`** — it asks `core/richtext` for a conversion.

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
| `session.insertCodeBlock(language, code)` | put a block of code in the document |
| `session.setHighlights(ranges)` / `session.clearHighlights()` | draw over the text, without changing it |
| `session.text` | the document's text, as the editor draws it |
| `session.select(range)` / `session.selection` | move the caret, and read where it is |
| `session.undo()` / `session.redo()` | the history, and the owner hears the step at once |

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
`CodeBlock`, `H1`–`H3`, `Bullet`, `Ordered`, `AlignLeft`/`Center`/`Right`,
`ExternalLink`, `InternalLink`, `RemoveLink`). Each action carries a `Target` —
`DOCUMENT`, `EXTERNAL_LINK`, `INTERNAL_LINK`, `REMOVE_LINK`, `CODE_BLOCK` — and the
toolbar switches on that: the link actions are the caller's business, everything
else lands on the document. A new action says what it needs.

`Code` is **inline** code — a span over the text under the caret. `CodeBlock` is a
block of its own. They are different things and neither is converted into the
other.

The overflow menu is not one flat list: `EditorAction.overflowGroups` declares the
families — headings, inline formatting, lists, code blocks, alignment, links — and
the menu draws a divider between them. `EditorAction.overflow` is that list flattened, for
callers that want the rows without the dividers. A family whose actions are all
hidden is dropped whole: a divider with nothing between it and the next one reads
as an accident. Every action's name is a resource (`Res.string.editor_*`), never a
literal — the toolbar is read in the language the device is set to.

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

The codec lives in `core/richtext`, not in `core/ui/rich`. A conversion is not a
screen's business, and the Notes domain asks this package for its projections
without importing a UI package to get them. `core/ui/rich` holds no conversion
of its own: the document it owns is HTML — the editor's own format — and a
conversion a screen ever needs is asked of `core/richtext`, not written beside
the toolbar.

## The 1.3 Surface

The library grew in 1.3.0. Three things came with it, and all three are behind
the adapter: the configuration, code blocks, and presentation-only highlights.

### The configuration is the adapter's policy

`RichTextEditorPolicy.apply(state)` configures every state the adapter creates,
and the decisions are written down in the policy itself:

| Option | Value | Why |
|---|---|---|
| `preserveSelectionOnFocusLoss` | on | The formatting bar is a row of buttons; a selection that collapses when a button takes the focus makes every format action a guess. |
| `autoLinkEnabled` | on | The library links `http://`, `https://` and `www.` only, so the app's own `note://` and `task://` links stay app-owned. |
| `listTypingShortcutsEnabled` | off | A typed `-` and a space would change the text under the caret without the user asking for a format. |
| `headingTypingShortcutsEnabled` | off | Same: a typed `#` and a space would turn a line into a heading behind the user's back. |
| `inlineTypingShortcutsEnabled` | off | Same, and worse: `2 * 3 = 6` would come back as `2 3 = 6`. |
| `features` | the library's own (`RichTextFeature.All`) | The set decides what may *enter* the editor — a load, an import, a paste. A narrower set would silently strip formatting that is already in a stored note. |

**A feature never names `RichTextConfig`.** The policy is applied before the
document is loaded, so a policy can never be heard as an edit. The appearance of
a code block is painted in the app's theme by `ApplyRichTextTheme`, in both the
light and the dark theme. ADR
`docs/decisions/2026-12-21-the-editor-configuration-is-the-adapters-policy.md`.

### Code blocks

A code block is a block of its own — several lines, kept as they are — and it
travels through the document as HTML:

```html
<pre><code class="language-kotlin">val x = 1</code></pre>
```

That is the shape the library's own encoder writes and its parser reads, so a
block written by the adapter is a block like any other content: it is stored, it
is synced, and it is projected to Markdown as a fence.

```kotlin
session.insertCodeBlock(language = "kotlin", code = "val x = 1")
```

The language is the caller's business, the way the address of a link is: the
toolbar offers the action (`onCodeBlockClick`) and the screen that owns the note
asks which language the block is written in. A surface that has no way to ask
passes `null`, and the action is not offered.

- `CodeBlockLanguages` is the app's list of languages; the library knows the
  same sixteen, and the app offers them and plain, in the app's order.
- `CodeBlockLanguageDialog` is the dialog that asks.
- The code is escaped: the markup characters in a block of code are code.
- An empty block stays a block: the library takes a block away when its last
  character is deleted, so the mark of the insertion is written into the
  paragraph *after* the block and not into the code. A mark in the code took an
  empty block at the top of the note with it.
- The mark of the insertion is computed for every insertion: it is a run of
  zero-width characters long enough to be in neither the note nor the code. A
  fixed mark is found in the code of a block that holds it, and the marker taken
  out of it is characters of the person's own code. The code is never changed to
  make room for the mark.
- The library's own copy button on a code block is **not** exposed — the issue
  asked for a small UX, not an IDE.

ADR `docs/decisions/2026-12-21-a-code-block-travels-as-html-pre-code.md`.

### Highlights

`RichTextState.highlights` is a list of ranges the library draws over the text
at render time. The document does not know about them: the HTML, the Markdown
projection, the undo history and the owner are all untouched.

```kotlin
session.setHighlights(listOf(EditorHighlight(TextRange(0, 5), Color.Yellow)))
session.clearHighlights()
```

`session.highlights` reads back what is drawn over the document right now — the
screen that owns a search uses it to see that the ranges it asked for are the
ranges that are drawn.

`EditorHighlight(range, color)` is the adapter's own type; no vendor type leaves
`core/ui/rich`. The ranges are offsets in `session.text` — the text as the editor
draws it.

The Notes find bar is the client of this: the query and the matches belong to the
Notes presentation (`NoteFindBar`), the adapter only draws the ranges it is
asked for. **The caret does not move** — a search that stole the caret from a
person who was typing would put the next character in the wrong place.
`replaceContent` clears the highlights, because the ranges were ranges in the
text that was there before.

ADR `docs/decisions/2026-12-21-the-find-bar-draws-the-matches-and-leaves-the-caret-alone.md`.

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
5. **The history tells the owner itself.** A step of the undo history rewrites the
   document from a snapshot the library kept — not through the input the person
   typed — and the observation of the document is woken by the input pipeline. A
   step that nobody can see is a step the owner would never hear about, and the
   document would be saved with the text it had before the step. So `undo()` and
   `redo()` flush by themselves: the owner hears the step at once, and the flush
   is a no-op when there was no step to take.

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
file itself names no vendor type and no UI package. `NoteContentMapper`
(`feature/notes/domain/`) is the Notes-facing façade over the same codec — the AI
tools, the seed writer and the rewrite watcher all ask it.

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
`com.singularity.todo.core.richtext` and `com.singularity.todo.core.ui.rich` that
names it. It reads the **declared** package, not the path, and it reads the
session's state seam as well: a production file outside the adapter may not name
the state either. A **domain** or **data** file may not reach `core/ui/rich`, and
neither may a file in `core/richtext` — the model does not depend on the
screens, and the engine does not depend on them either.

The roots it scans are **derived**, not written down: the gate reads the build
files to find the modules that declare the library and reads the checkout for their
production source sets. A root that is dropped from the scan fails the gate, and
a source set that appears on disk fails it too. The roots are the task's inputs as
well, so a change to one of them runs the gate again.

It runs in `:shared:archTest`, which CI and `./check.sh` both run. A new file that
reaches for the library fails the build; the fix is to go through the adapter.

## Limitations of the Library

### What 1.3.0 changed

1.3.0 replaced the editor's input implementation with a state-based
`BasicTextField`: the selection, the IME and the undo behaviour are the
library's own now, not the 1.2.1 text field's. The session's contract — the
baseline, the observation, the dispatch, the flush — was pinned against 1.3.0
(issue #3835), and the configuration it introduced is the policy above.

The library's own `RichTextConfig` is not re-exported: the policy is the
adapter's, and a feature never names the vendor type.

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

- **Quote/blockquote** — the library has no blockquote toggle, so there is no
  blockquote action at all. It was removed rather than kept as a no-op: a menu row
  that does nothing is worse than a missing row. ADR
  `docs/decisions/2026-12-14-the-blockquote-action-is-removed.md`.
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
| `core/richtext/RichTextCodec.kt` | `markdownToHtml`, `htmlToMarkdown` — the conversions a domain may ask for |
| `core/ui/rich/EditorSession.kt` | `EditorSession`, `rememberRichTextSession` — the state, the baseline, the dispatch |
| `core/ui/rich/EditorAction.kt` | the formatting vocabulary and each action's `Target` |
| `core/ui/rich/EditorToolbar.kt` | the bar; the pure `apply()` / `isActive()` tables |
| `core/ui/rich/RichTextSurfaces.kt` | `RichTextEditor`, `RichTextEditorField`, `RichTextContent` |
| `core/ui/rich/RichTextEditorPolicy.kt` | the app's configuration of the editor, and the theme it paints a code block with |
| `core/ui/rich/CodeBlockLanguages.kt` | the languages a code block may be written in |
| `core/ui/rich/CodeBlockLanguageDialog.kt` | the dialog that asks for the language |
| `core/ui/rich/LinkUrlDialog.kt` | the external-link dialog |
| `core/ui/rich/InternalLinkPickerSheet.kt` | the generic note+task picker |
| `core/ui/rich/LinkResult.kt` | `LinkResult`, `LinkKind`, `LinkKind.urlFor` |
| `feature/notes/EditorSession.kt` | the Notes wrapper: the rewrite reconciliation |
| `feature/notes/presentation/screen/NoteEditorScreen.kt` | the Notes editor screen, its find bar and its code-block action |
| `feature/notes/presentation/components/NoteFindBar.kt` | the find bar of the note editor, and the match search |
| `feature/notes/presentation/screen/NotePreviewScreen.kt` | the read-only note view |
| `feature/notes/domain/model/NoteBody.kt` | the canonical HTML body and its projections |
| `feature/notes/domain/NoteContentMapper.kt` | the Notes-facing façade over the codec |
| `feature/notes/domain/logic/OutgoingLinksExtractor.kt` | the anchors the editor wrote |
| `feature/tasks/.../detail/TaskDescriptionField.kt` | the task description field |
| `shared/src/jvmTest/.../arch/RichTextVendorBoundaryTest.kt` | the boundary gate |
