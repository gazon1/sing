---
change: desktop-app-commands-and-command-palette
verdict: pass
date: 2026-12-27
pr: https://github.com/gazon1/sing/pull/4047
reviewed: 46b1455db69fda5ca642e9f21bef673c12b6fe6f
documents: sha256:ee3d635cc9853cac6863e30e6551d989c1ae351499e63b2a6fb8e8a5303f1cdc
---

## What was reviewed

A separate read-only agent reviewed the change's code and ADR: the command
model in `core/commands/`, the task commands the task detail publishes, the
Desktop keyboard adapter, the command palette, the window seam, the focus
helpers, and the two documents the change is judged by — the ADR and the
shortcut table. The reviewer did not run Gradle and did not change the
repository. The review is on the pull request as a comment that opens with
`<!-- agent-review -->`.

## Findings and resolution

The first pass raised two blocking claims. That the screen under the palette
still receives clicks was checked against the code and against the desktop
cases: the scrim is a node of its own that takes the click, and the case
`the screen under the palette does not answer the click` says so. That the
global commands bypass the dispatcher was a misreading: the action closure is
the execution path, and the shortcut reaches it through the dispatcher while
the palette row reaches the same closure. Both claims were withdrawn in a
second round.

What survived is two should-fix items and two nits: the window's shortcut
handler is never taken back when the shell leaves the composition, and the
surface of the command scope is the last publisher rather than the topmost
screen. Neither is a defect in what the change claims to deliver; both are
left for a later change, where the seam gains a way back to its no-op handler
and the holder orders its entries by the composition rather than by the first
publish.

The reviewer returned a passing verdict on the head commit of the branch.

## The second round — the focus the palette borrowed

The first round read the change as a keyboard adapter and a palette. The
second round read the contract of the focus, and found that the change did not
keep it: the palette took the focus and did not give it back.

The restore ran after the palette had left the composition. The control the
person came from was no longer the focus owner, so the registry did not see it
as attached, and the fallback — `focusManager.moveFocus(FocusDirection.Enter)`
— moved the focus into a tree that had no focused node to begin with: the
person was left with no focus at all. The second defect was in the same seam:
the shell stood down for every shortcut while a text field owned the keyboard,
so the control the palette was opened from could never be a text field, and
the focus the palette was to give back was never the focus of a field.

Both are fixed in `fix(desktop): the palette gives the focus back to the
control it came from`. The hand-back now happens while the palette is still on
screen — the request is made first, and the palette leaves afterwards — and
the fallback is the shell's own menu button, which is on every screen and
always focusable. The stand-down exempts exactly one shortcut, the palette's
own chord: it opens an overlay, it takes no keystroke away from the person
typing, and a palette that could not be opened from the field the person was
typing in would be a palette for the moments when nothing is typed.

The field under the overlay keeps its editing state while the overlay is up —
the shell tells the screens under it that the focus was borrowed, through
`LocalFocusOverlayHolder` — and the contract says so in
`REQ-CMD-005` and `REQ-CMD-007`, in the ADR, and in the shortcut table.

The two should-fix items of the first round are still open and are still not
defects in what the change claims to deliver: the window's shortcut handler is
never taken back when the shell leaves the composition, and the surface of the
command scope is the last publisher rather than the topmost screen. The two
nits stand as they were.

The reviewer returned a passing verdict again, on the head commit of the
branch.
