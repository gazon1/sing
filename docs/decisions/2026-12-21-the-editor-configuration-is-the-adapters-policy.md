---
title: "The editor's configuration is the adapter's policy"
date: 2026-12-21
status: accepted
tags: [architecture, editor, notes, ui]
issue: "#3836"
---

# The editor's configuration is the adapter's policy

## Context

Compose Rich Editor 1.3.0 replaced the editor's input implementation with a
state-based `BasicTextField` and, with it, gave the library a configuration
surface of its own: `RichTextConfig`. It holds the selection policy, the
auto-linking, the typing shortcuts, the appearance of headings, list markers
and code blocks, and the set of features the editor accepts.

Each of those is a decision about how the app behaves, and each of them is
cheap to set in the wrong place. Two surfaces use the editor — the Notes editor
and the Task description field — and a feature that set the options itself
would have to know the library's configuration type. That would break the
boundary the adapter exists to hold: `RichTextVendorBoundaryTest` fails on any
production file outside `core/richtext` and `core/ui/rich` that names the
library, and a feature passing a `RichTextConfig` around is the same breach
with one more hop.

So the options had to be set somewhere. The question was where, and what they
would be set to.

## Idea

Three ways to answer it:

1. **Each surface sets what it wants.** `RichTextSurfaces.kt` grows a parameter
   per option, and every caller fills it in.
2. **A public configuration type of the app's own**, mirroring the library's
   field by field and letting a feature choose each value.
3. **One adapter-owned policy**, applied to every state the adapter creates,
   with the decisions written down.

## Decision

**Option 3.** `core/ui/rich/RichTextEditorPolicy.kt` holds the policy and
applies it to every `RichTextState` the adapter creates — the editable
surfaces and the read-only one alike:

| Option | Value | Why |
|---|---|---|
| `preserveSelectionOnFocusLoss` | **on** | The formatting bar is a row of buttons. A button that takes the focus collapses the text field's selection, and a toolbar that cannot see the selection cannot say whether the text under the caret is bold — or format it. |
| `autoLinkEnabled` | **on** | The library links `http://`, `https://` and `www.` only, so the app's own `note://` and `task://` links stay app-owned and keep being routed by the app. |
| `listTypingShortcutsEnabled` | **off** | A typed `-` and a space would change the text under the caret without the user asking for a format. |
| `headingTypingShortcutsEnabled` | **off** | Same: a typed `#` and a space would turn a line into a heading behind the user's back. |
| `inlineTypingShortcutsEnabled` | **off** | Same, and worse: `2 * 3 = 6` would come back as `2 3 = 6`. |
| `features` | **the library's own** (`RichTextFeature.All`) | The set decides what may *enter* the editor — a load, an import, a paste. A narrower set would silently strip formatting that is already in a stored note, and no inventory proves such a set safe. |

The appearance of headings, list markers and code blocks is the library's
default, except for the code block, which the adapter paints in the app's
theme (`ApplyRichTextTheme`) so a note reads in the app's colours in both
themes.

The policy is applied **before** the document is loaded. A policy that rewrote
the document would be a change of the document, and the session would hear
about it as an edit.

## Rationale

Option 1 was rejected because it makes every option a question every caller
has to answer, and the answers would drift: two notes would disagree about
what a typed `-` and a space means, and nobody would know which of them was
right.

Option 2 was rejected because it is the framework the issue warns against: a
field-by-field mirror of the library's configuration is a second copy of the
library's contract, and it grows a field every time the library grows one. The
feature does not need to choose; it needs the app's editor.

The typing shortcuts are off because they are *hidden transformations*: the
user types text and the text that comes back is different. That is a decision
the user makes, not one the library makes for them. The one exception — the
list shortcut — was never on in 1.2.1 either, and the product behaviour of the
Notes editor is that what is typed is what is stored.

`preserveSelectionOnFocusLoss` is on because the toolbar needs it. The bar's
buttons are focusable, and a selection that collapses when the button takes
the focus makes every format action a guess.

`features` stays open because it is the one option that can lose data. A
restriction would have to be proved against every stored, imported and pasted
format, and the app has no such inventory.

## Consequences

- **No feature names `RichTextConfig`.** The policy lives in the adapter, and
  the vendor type does not leave `core/ui/rich`.
- **The policy is one place, applied to every state.** The Notes editor, the
  Task description and the read-only preview behave alike.
- **The decisions are pinned.** `RichTextEditorPolicyTest` holds the values, and
  `RichTextEditorPolicyUiTest` holds the behaviour they produce.
- **The library's own behaviour is still the library's.** The policy does not
  wrap the configuration in a public type, so a new library option is not an
  API change in the app.
- **The appearance of a code block is the app's.** `ApplyRichTextTheme` paints
  it in the app's colours, in both themes.

## Links

- Issue #3836 — the configuration seam.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/rich/RichTextEditorPolicy.kt`
  — the policy and its reasons.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/rich/RichTextSurfaces.kt`
  — where the policy is applied.
- `shared/src/commonTest/kotlin/com/singularity/todo/core/ui/rich/RichTextEditorPolicyTest.kt`
  — the pin.
- `desktopApp/src/jvmTest/kotlin/com/singularity/todo/core/ui/rich/RichTextEditorPolicyUiTest.kt`
  — the behaviour the policy produces.
- `docs/decisions/2026-12-13-the-rich-text-conversions-live-below-the-ui.md`
  — where the editor's boundary sits.
