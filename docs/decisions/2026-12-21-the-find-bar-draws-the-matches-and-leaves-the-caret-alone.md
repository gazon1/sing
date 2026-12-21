---
title: "The find bar draws the matches and leaves the caret alone"
date: 2026-12-21
status: accepted
tags: [architecture, editor, notes, ui]
issue: "#3838"
---

# The find bar draws the matches and leaves the caret alone

## Context

Compose Rich Editor 1.3.0 added presentation-only highlight ranges to
`RichTextState`: a list of ranges with a style, applied when the document is
drawn. They are not part of the document — the HTML, the Markdown and the undo
history do not know about them.

The Notes editor had no way of finding a word in the note being written. The
issue asks whether the highlights can serve as the presentation layer of such a
find bar, and it asks for a small adapter-owned API rather than a vendor type in
a feature.

The risk is the one the issue names: a search that rewrites the note is a
search that loses work. The other risk is quieter — a search that moves the
caret while the person is typing would put the characters somewhere they did
not ask for.

## Idea

1. **Highlight by selection.** Move the selection to each match and let the
   editor's own selection painting show it.
2. **Highlight by markup.** Wrap the matches in a span and let the document
   carry them.
3. **Highlight by the library's ranges.** The adapter takes ranges and a colour
   and hands them to the library; the feature decides which ranges.

## Decision

**Option 3 — the library's ranges, behind a small adapter API, with the caret
left alone.**

- `EditorSession.setHighlights(ranges)` and `clearHighlights()` take the
  adapter's own `EditorHighlight(range, color)`, and `highlights` reads back
  what is drawn over the document right now. No vendor type leaves
  `core/ui/rich`. The read-back is what lets the screen that owns the search
  see that the ranges it asked for are the ranges that are drawn — a search
  whose ranges were left over from an older text would be a search drawing
  over the wrong words, and nothing else would say so.
- The adapter draws the ranges and nothing else. The query, the match list and
  the current match belong to the Notes presentation (`NoteFindBar`), which is
  where the issue puts them.
- **The caret does not move.** The matches are drawn over the text; the
  selection stays where the person put it. Navigating to the next match changes
  which match is drawn in the accent colour, not where the caret is. A search
  that steals the caret from a person who is typing would put the next character
  in the wrong place, and the document would be wrong in a way that looks like
  the editor's fault.
- **The ranges are recalculated from the text.** The Notes screen reads the
  document's text through `session.text` and recomputes the matches; the
  highlights follow the text, not the other way round.
- **A rewrite clears them.** `replaceContent` clears the highlights: the ranges
  were ranges in the text that was there before, and a range that meant one
  thing would mean another thing in a different text.
- The matches do not overlap, and the comparison is case-insensitive while the
  offsets are the text's own.

Option 1 was rejected because the selection is the person's, not the search's:
the editor's own selection painting is the caret, and a search that moves it
changes where the next character goes. It also does not distinguish the current
match from the others — one selection cannot be two colours.

Option 2 was rejected because it is the thing the issue is against: the
matches would become part of the document, would be dispatched to the owner,
would enter the undo history, and would be stored in the note.

## Rationale

The library's ranges are exactly the thing the issue is looking for: they are
applied when the document is drawn, so the document, its Markdown projection and
its history are untouched. The adapter's job is to say *what* to draw; the
feature's job is to decide *which* ranges and in what colour. That split keeps
the vendor type inside the adapter and keeps the search state inside the
feature that owns the note.

The current match is distinguished by colour rather than by position: the other
matches are drawn in a quieter shade of the theme's accent, and the current one
in the accent itself. The count in the bar says which one it is.

The clear-on-rewrite rule is not a nicety. A highlight that outlives the text it
was computed from is a highlight over the wrong words, and a range that reaches
past the end of the text is a range the editor draws as far as the text goes —
the app cannot let a stale range sit over unrelated words.

## Consequences

- **A search never changes the note.** The HTML, the canonical body, the
  Markdown projection, the outgoing links and the persisted data are untouched,
  and the undo history does not grow a step.
- **The owner is not told about a highlight.** `onHtmlChange` does not fire for
  one, so an autosaving note does not save a search.
- **The caret stays the person's.** Neither the matches nor the navigation
  moves it.
- **The API is small and vendor-free.** Two calls, one read-back and one data
  class.
- **The library's API was checked.** `RichTextState.highlights` is public in
  1.3.0, the ranges are offsets in the drawn text, and they are applied at
  render time — the document is not rewritten when they change.

## Links

- Issue #3838 — the highlights as the presentation layer of an in-note search.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/rich/EditorSession.kt`
  — `setHighlights`, `clearHighlights`, `text`.
- `shared/src/commonTest/kotlin/com/singularity/todo/core/ui/rich/EditorSessionHighlightTest.kt`
  — the pins.
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/notes/presentation/components/NoteFindBar.kt`
  — the bar and the match search.
