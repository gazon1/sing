---
title: "The blockquote action is removed, not kept as a no-op"
date: 2026-12-14
status: accepted
tags: [architecture, editor, notes, ui]
issue: "#2340"
---

# The blockquote action is removed, not kept as a no-op

## Context

Issue #2340 asks for the editor's overflow menu to be grouped with dividers
between the families, and asks what the blockquote row should be.

`EditorAction.Quote` existed. It was a member of the sealed vocabulary, it was
mapped in `RichTextState.apply` (to nothing), in `RichTextState.isActive` (to
`false`) and in `toolbarButtonFor` (to a `FormatQuote` icon and the label
"Blockquote"). It was never rendered: neither `EditorAction.primary` nor
`EditorAction.overflow` listed it, so the row a person could see did not exist —
only the code that would have drawn it.

The reason it was not rendered is a fact about the vendor library.
`com.mohamedrejeb.richeditor` 1.2.1 has no blockquote toggle: there is no
`toggleBlockquote()`, and no state property that says whether the selection is a
blockquote. Blockquotes survive the HTML round trip as `<blockquote>`, but only if
something writes that HTML by hand.

So `EditorAction.Quote` was a no-op with a name: an action a person could not
trigger and that the library could not perform.

## Idea

Three ways to answer the question the issue asks:

1. **Implement it.** Write the blockquote into the document's HTML by hand when
   the action is applied, and detect it when the selection is on one.
2. **Keep it hidden.** Leave `EditorAction.Quote` in the vocabulary, keep the
   no-op branches, and let the grouping work around it.
3. **Remove it.** Delete the action and its branches, so the vocabulary is the
   set of things the editor can actually do.

## Decision

**Option 3 — the action is removed.** `EditorAction.Quote` is gone, together with
its branches in `apply`, `isActive` and `toolbarButtonFor`.

The vocabulary of formatting actions is now the set of actions that reach the
document. There is no action in it that a tap does not do.

The grouping that came with the removal is declared once, next to the split
between the bar's own row and the menu:

```kotlin
val overflowGroups: List<List<EditorAction>>
    get() = listOf(
        listOf(H1, H2, H3),                                  // headings
        listOf(Strike, Code),                                // inline formatting
        listOf(Bullet, Ordered),                             // lists
        listOf(AlignLeft, AlignCenter, AlignRight),         // alignment
        listOf(ExternalLink, InternalLink, RemoveLink),     // links
    )
```

`EditorAction.overflow` is that list flattened — the view of it that has no
dividers in it — so a caller that wants the rows keeps working.

## Rationale

The seam that matters here is `when` exhaustiveness. `EditorAction` is sealed, and
every `when` over it that maps an action to a glyph, a label or a document
operation is exhaustive — a new action cannot be added without giving it a home in
each of them. That is the property worth protecting, and it argues for the
vocabulary being the set of real actions: a member that is mapped to "nothing"
is a member that every one of those mappings must carry a lie about.

Implementing the blockquote was considered and rejected on cost. Writing
`<blockquote>` into the HTML by hand means the action is not a formatting toggle
but an HTML editor: the state has to be read back out of the HTML to know whether
the selection is inside a blockquote, the toggle has to find the element
boundaries, and the result has to survive the Markdown conversion that the Notes
domain stores. That is a feature, not a row in a menu — and issue #2340 asks about
the menu.

Keeping it hidden was rejected for the same reason, in a smaller form: the no-op
branches are what a future change has to read to understand why one action is not
offered. The reason belongs in the decision record, which is this file, and in
the skill that documents the editor's limits — not in a `when` branch that maps an
action to nothing.

## Consequences

- **`EditorAction.Quote` no longer exists.** Any caller naming it fails to
  compile; the exhaustive `when`s make that visible rather than silent.
- **The vocabulary is the set of real actions.** An action that a tap does not do
  has no place in it.
- **The overflow menu is grouped.** The families are declared once in
  `EditorAction.overflowGroups`, and the menu draws a divider between the visible
  families. A family whose actions are all hidden is dropped whole — a divider
  with nothing between it and the next one reads as an accident.
- **The document format does not change.** No HTML, no Markdown, no persisted
  note changes: the blockquote was never written.
- **The skill is updated.** `singularity-todo-rich-editor` names the families, the
  divider and the absence of a blockquote action, so the next reader of the
  editor does not look for the row that is not there.

## Links

- Issue #2340 — the grouped overflow menu and the blockquote question.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/rich/EditorAction.kt`
  — the vocabulary and the families of the menu.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/rich/EditorToolbar.kt`
  — the menu that draws the dividers.
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/ui/rich/EditorActionGroupsTest.kt`
  — the pin that an action cannot be added without a home.
- `.agents/skills/singularity-todo-rich-editor/SKILL.md` — the editor's contract.
- `docs/decisions/2026-12-13-the-rich-text-conversions-live-below-the-ui.md` —
  where the editor's boundary sits.
