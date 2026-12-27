---
change: desktop-app-commands-and-command-palette
verdict: pass
date: 2026-12-27
pr: https://github.com/gazon1/sing/pull/4047
reviewed: eb5b162d973834d2b0cecda0fab9b07535de16c5
documents: sha256:373da1371282ee82833bf10bfab7ddc71b64856ed9f48dd15191e88aa51f0893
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
