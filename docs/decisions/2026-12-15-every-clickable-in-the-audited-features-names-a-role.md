---
title: "Every clickable in the audited features names a semantics role"
date: 2026-12-15
status: accepted
tags: [accessibility, semantics, ui]
---

## Context

A Compose `clickable` without a role is announced as a bare "clickable": the
user is told the element can be activated but not what activating it does. In
the features the accessibility issues #2104 and #2105 cover, almost every
clickable was silent — a settings tab named `Role.Tab`, and nothing else.

The role is not decoration. A screen reader reading a list of rows has to say
"button" for a row that opens something and "checkbox" for a control that
toggles a value; a row that contains its own switch must not also announce
itself as a button, or the user is offered two competing controls for one
gesture.

## Idea

Two ways to hold the line.

1. **A review convention.** "Name a role in every clickable" is a line in a
   checklist. It is forgotten in the composable nobody was looking at.
2. **A source scan.** The rule becomes a gate: in the audited features, every
   `clickable`/`combinedClickable` call names a role. The composable that
   forgets it fails a test instead of a review.

## Decision

1. **Every clickable in the calendar, calendar-sync, settings, time-tracking,
   notes, projects, tags, search, statistics, profile, checklist, attachments,
   agenda and generated-UI features names a role** — in the call itself
   (`Modifier.clickable(role = Role.Button) { … }`), not in a `semantics { }`
   block somewhere else in the file.

2. **The role says what the control does.** A navigation control, a day cell, a
   tappable card or chip, and a picker entry are `Role.Button`. A control that
   toggles a value — the project detail's "show completed" / "show blocked"
   links, a tag row in the picker sheet — is `Role.Checkbox`. A row that merely
   contains such a control keeps no role of its own, so the row and the control
   it holds do not both answer to a tap.

3. **The rule is a scan, not a convention.** `ClickableRoleConventionTest`
   reads the production sources of those features and fails when a clickable
   call names no role. The comments and the string literals are blanked first,
   so a KDoc that mentions `.clickable(` is prose, not a call.

4. **The roles that reach the accessibility tree are proven by a mounted
   composition.** `SemanticsRoleTest` mounts one representative of each kind —
   a navigation control, a tappable chip, a picker entry, a value toggle — and
   asserts the role in the semantics tree, so removing a role fails a test
   rather than a review.

## Rationale

**Why the scan and not the checklist.** The scan and the review answer the same
question; only one of them is exhaustive. The features are large, the clickables
are small, and the defect is invisible in review because a clickable without a
role looks exactly like a clickable with one.

**Why the role goes in the call.** A role set in a separate `semantics { }`
block reaches the same node, but the scan cannot see it, and the two spellings
of the same thing are how a rule stops being checkable. Putting the role in the
call keeps one spelling.

**Why a checkbox and not a button for a toggle.** A toggle answers a yes/no
question about a value; a button announces an action. The project's own
"show completed" link toggles a value, so it is a checkbox — and the row it
sits in does not become a button, because a tap on the row and a tap on the
toggle are different gestures.

## Consequences

- The audited features' clickables are announced as "button" or "checkbox"
  instead of "clickable".
- A new clickable in one of these features needs a role to pass the gate.
- The features outside the audit (the tasks feature, `core/ui`) are unchanged;
  the scan's scope is the list above, and the list is the issue's list.
- The role does not name the control. Accessible names for icons and rows are a
  separate audit (#2105 explicitly puts them out of scope).

## Links

- Issue [#2104](https://github.com/gazon1/sing/issues/2104)
- Issue [#2105](https://github.com/gazon1/sing/issues/2105)
- `shared/src/jvmTest/kotlin/com/singularity/todo/arch/ClickableRoleConventionTest.kt`
- `desktopApp/src/jvmTest/kotlin/com/singularity/todo/feature/accessibility/SemanticsRoleTest.kt`
