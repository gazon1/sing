---
title: "A code block travels through the document as HTML"
date: 2026-12-21
status: accepted
tags: [architecture, editor, notes, ui]
issue: "#3837"
---

# A code block travels through the document as HTML

## Context

Compose Rich Editor 1.3.0 adds code blocks: a paragraph type the library holds,
colours with its own tokenizers, and reads out of a document as a `<pre>` with
the language in the class of the code inside it.

The Notes body is HTML — canonical, stored, synced — and Markdown is a
projection of it. The library also has a JSON representation (schema v2) that
it uses for its own persistence; that representation is not the app's format,
and adopting it would be a new format and version contract for the database,
the backups and the sync.

The library's code-block paragraph type is `internal`: a caller cannot set it,
and cannot read it out of the paragraph tree. The public way in and out is the
HTML — `<pre><code class="language-kotlin">` — and Markdown's fences.

So the question is what the adapter writes into the document when a person asks
for a code block.

## Idea

1. **Write the block's HTML by hand.** The adapter builds
   `<pre><code class="language-x">…</code></pre>` and hands it to the library's
   HTML insertion.
2. **Store the library's JSON.** Keep the document in the library's own schema
   so a code block is a first-class object rather than markup.
3. **Do not support code blocks.** The 1.2.1 document format carries them only
   as text.

## Decision

**Option 1 — the block travels as HTML, in the document's own format.**

- `EditorAction.CodeBlock` is a new action with a new `Target.CODE_BLOCK`. The
  target says the language is the caller's business, the way the address of a
  link is: the toolbar offers the action, and the screen that owns the note asks
  which language the block is written in. `EditorAction.Code` stays inline and
  keeps its meaning.
- `EditorSession.insertCodeBlock(language, code)` writes the block into the
  document and dispatches it. The code is escaped: the markup characters in a
  block of code are code, not markup.
- The language is the library's own name (`kotlin`, `python`, …), and a name
  the library does not know is not written: a block that claims a language it
  does not have would never be coloured.
- `CodeBlockLanguageDialog` and `CodeBlockLanguages` are the adapter's: the
  list of languages the app offers, and the dialog that asks. The library knows
  sixteen; the app offers those sixteen and plain, in the app's order.
- The code block is painted in the app's theme (`ApplyRichTextTheme`), so a
  note reads in the app's colours in both the light and the dark theme.
- The read-only surface renders code blocks too: it is the same editor with a
  different job.

### How the block is put into the document

The library inserts HTML by reading it into paragraphs and putting those
paragraphs between the two halves of the paragraph the caret was in. Its
insertion and history rules determine how the adapter puts a block there.

**A one-paragraph insertion is merged into the text around it.** The code of a
block inserted on its own would end up in the paragraph as plain text, and the
block would not be a block. A paragraph after the block makes the insertion a
*pair*, and a pair is inserted as two things: the block stays whole, and the
text around it stays where it was. The trailing paragraph carries the text that
was after the caret, so it does not show up in the document as an extra empty
paragraph — except at the end of a note, where an empty paragraph after the
block is what lets the person carry on writing below the block.

**A successive block must start in the following paragraph.** When the caret
is at the end of a code block, the library treats an HTML insertion as more
lines of that block. A different language in the inserted markup is lost,
and the old block acquires unwanted lines. The adapter reads the library's
public document projection to recognize an ordinary paragraph that follows the
existing block and moves the insertion there. Documents that end in code when
loaded receive the same empty paragraph that the insertion normally leaves.
This is part of the loaded baseline and does not dispatch an edit. The movement is
inside the history group, so undo restores the original document and selection.
The projection identifies the boundary. HTML remains the canonical saved
document.

**The library's history records what a person types and what the formatting
buttons do; it does not record a programmatic insertion.** A block inserted
that way would be a change the undo button cannot take back. So the insertion
ends with an edit the history does record — a marker character that is written
into the paragraph after the block and taken out of it again — and the whole
insertion is one group of that history. One undo takes the block away; one redo
puts it back.

**The marker is not in the code.** The library takes a block away when its last
character is deleted, and a block emptied at the very top of the document is
turned into an ordinary paragraph besides. A marker written into the code took
the empty block with it — and the empty block is the block a person asks for
before they type the code into it. The paragraph after the block carries the
text that was after the caret, so the marker sits at the start of that
paragraph and is gone from the document when the insertion is over.

The marker does a third job: it says where the code ends, so the caret can go
there, inside the block, at the end of the code. That is where the person
types the code of a block that was asked for without one.

**The marker is in neither the note nor the code.** The marker is
found by looking for it in the text of the document, so a marker that the code
of the block holds is found in the code first — and the marker taken out of
it is characters of the person's own code. So the marker is computed for every
insertion: a run of zero-width characters long enough to be in neither the note
nor the code. The code is never changed to make room for it — the code of a
block is taken literally, and a block that lost characters of its own would be
a block that is not the code the person wrote.

Option 2 was rejected: the library's JSON is not the app's format, and the
canonical body is HTML by decision. Storing the JSON would put a second format
into the database, the backups and the sync for no gain — the HTML round trip
already carries the block, its language and its content.

Option 3 was rejected: the library renders and reads the blocks, and the HTML
round trip preserves them, so there is nothing to build to keep the document's
format.

## Rationale

The HTML is the document. A block written as HTML is a block in the document
like any other content: it is stored, it is synced, it is projected to Markdown
as a fence, and it comes back out of a reload unchanged. A block kept in a
parallel representation would be a block with two truths, and the second truth
is the one that is not in the document the user edits.

The library's paragraph type being `internal` is not an obstacle but the
boundary: the adapter writes the HTML, the library reads it, and no feature ever
touches the paragraph tree. The library's own encoder writes the same shape —
`<pre><code class="language-x">` — so a block written by the adapter and a
block written by the library are the same block.

The language is asked of the caller rather than decided by the toolbar because
the toolbar has no business choosing a language, and the app — not the library —
decides which languages a note about work is likely to hold. The list is the
adapter's for the same reason.

The copy affordance of the library's code block is not exposed: the issue asks
for a small UX, not an IDE, and a copy button on a block is a product decision
that has not been made.

The paragraph after the block and the marker in it are both
invisible in the document that comes out, and both are there for a reason that
is written down here.

## Consequences

- **The document format does not change.** HTML stays canonical, Markdown stays
  a projection, and no JSON schema enters the database, the backup or the sync.
- **Inline code stays inline.** `EditorAction.Code` is a span over the text
  under the caret, and nothing turns it into a block.
- **The block survives the round trip.** The code, the language and the text
  around it come back out of a load unchanged — pinned by
  `EditorSessionCodeBlockTest` and `RichTextCodecTest`.
- **The action is offered only where it can be performed.** A surface that has
  no way to ask for a language passes `null`, and the action is not offered —
  the same rule the link actions follow.
- **Only Notes have it.** The Task description is out of scope for this issue.
- **The copy affordance is not there.** The library can draw one; the app does
  not ask for it yet.

## Links

- Issue #3837 — first-class code blocks in Notes.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/rich/EditorSession.kt`
  — `insertCodeBlock` and the escaping.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/rich/CodeBlockLanguages.kt`
  — the languages the app offers.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/rich/CodeBlockLanguageDialog.kt`
  — the dialog that asks.
- `shared/src/commonTest/kotlin/com/singularity/todo/core/ui/rich/EditorSessionCodeBlockTest.kt`
  — the pins.
- `docs/decisions/2026-12-21-the-editor-configuration-is-the-adapters-policy.md`
  — the configuration the block is painted with.
