---
title: "A tag row is the switch it draws"
date: 2026-12-16
status: accepted
tags: [accessibility, semantics, ui]
---

## Context

The tag row of the picker sheet drew a Material3 checkbox and made the whole
row clickable at the same time. Both answered the same question — "is this tag
chosen?" — and both acted on the same gesture:

```kotlin
Row(modifier = Modifier.clickable(role = Role.Checkbox) { onToggle() }) {
    Checkbox(checked = isSelected, onCheckedChange = { onToggle() })
    // …
}
```

The merged semantics tree — the tree a screen reader reads — therefore held two
checkbox nodes per tag: the row, which had a role but no state, and the box
inside it, which had the state and its own click. A person hearing "checkbox"
twice for one tag could not tell which of them was chosen, or which of them a
tap would press.

The role was added by the audit of #2104 and #2105, which made the row say
"checkbox" but left the box underneath speaking for itself.

## Idea

1. **Two owners.** The row owns the toggle and the box is passive; the box
   draws the answer the row already gives.
2. **The box owns the toggle.** The row is only a label and the box is the
   control; a tap on the text does nothing.
3. **A switch of its own.** The box is a control with a state, and the row is
   announced as a plain row.

## Decision

**The row is the switch, and the box only draws it.** The row carries
`Modifier.toggleable(value = isSelected, role = Role.Checkbox)`, so it holds the
state a screen reader reads and answers a tap on the whole row; the Material3
checkbox is left with `onCheckedChange = null` and its semantics cleared, so it
draws the checked and unchecked states without becoming a second control.

The same house pattern already exists in the task list, where `TaskCheckbox`
uses `toggleable` rather than `clickable` for exactly this reason: a clickable
leaves the node without a `ToggleableState`, and assistive technology cannot
read whether the box is checked.

**A toggle is a role-bearing control too.** `ClickableRoleConventionTest` now
scans `toggleable` calls in the audited features beside the `clickable` ones: a
toggle without a role is announced as a bare switch that does not say what it
switches.

## Rationale

**Why the row and not the box.** The row is what a person points at: the name
of the tag is what they are choosing, and the box is one character of it. Making
the row the control keeps the whole row a target and keeps the answer attached
to the text that names the tag.

**Why the box keeps its look.** The drawn box is how the choice is read at a
glance; a row without it would answer the same question with less. Clearing its
semantics costs the drawing nothing.

**Why `toggleable` and not `clickable`.** `clickable` gives a node a click
action and, with a role, a name — but no state. A checkbox without a state
cannot be read as checked, and a row that says "checkbox" without saying
whether the tag is chosen is the half-answer that made the pair ambiguous in
the first place.

## Consequences

- A tag row is one control in the accessibility tree, and it carries the
  checked or unchecked state a screen reader announces.
- A tap on the row, on the box or on the name toggles the tag exactly once.
- The drawn box no longer reacts to a pointer on its own; the row handles it.
- The gate that keeps roles on interactive nodes now covers `toggleable` as
  well as `clickable`.

## Links

- Issue [#2104](https://github.com/gazon1/sing/issues/2104)
- Issue [#2105](https://github.com/gazon1/sing/issues/2105)
- `docs/decisions/2026-12-15-every-clickable-in-the-audited-features-names-a-role.md`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tags/components/TagsPickerSheet.kt`
- `desktopApp/src/jvmTest/kotlin/com/singularity/todo/feature/tags/components/TagsPickerSheetSemanticsTest.kt`
- `shared/src/jvmTest/kotlin/com/singularity/todo/arch/ClickableRoleConventionTest.kt`
