---
title: "The notification routing has one owner, and it is not the composable"
date: 2026-12-22
status: accepted
tags: ["ui", "architecture", "notifications"]
---

# The notification routing has one owner, and it is not the composable

## Context

`NotificationHost` is the widget every screen that wants to say something to
the user hands its events to. It holds one notification at a time and answers
two questions about it:

1. **what is on screen after an event arrives** — the event replaces the open
   notification, unless the event carries no notification of its own;
2. **how a notification is shown** — a dialog, an error dialog, a toast, an
   undo offer, a navigation, or nothing.

Both answers were `when` blocks inside the composable. That put a rule about
*what the user is allowed to keep reading* behind a `@Composable`: the only way
to exercise it was to mount the host in a window. The rule was worth a test —
an event that carries no notification of its own must not close the dialog the
user is reading — and the test that pins it was a desktop Compose test that
costs a window and a device-less UI harness to say one sentence about a
function.

The second answer had a worse property. A new variant of `Notification` that
nobody gave a rendering to was not a compile error: the host's `when` had an
`else`, the notification rendered nothing, and the app was silent about it. The
build stayed green and the user was told nothing — the failure mode the
accepted change `notification-routing-must-be-total` names.

## Idea

- The routing lives in a plain object, `NotificationCenter`, next to the
  notification vocabulary it routes.
- The center answers both questions, and its answers are reachable from a
  plain JVM test.
- The presentation table is exhaustive over the variants of `Notification`, so
  a variant nobody decided how to show does not compile.
- The host keeps what only it can do: it draws.

## Decision

- **`NotificationCenter` owns the routing.** `route(current, next)` answers
  what is on screen after an event; `presentationOf(notification)` answers how
  a notification is shown.
- **The presentation is a sealed hierarchy, not an enum of strings.** The host
  switches over `Presentation`, so the drawing code carries the values it
  draws (a dialog's title and body, a toast's message) instead of casting a
  notification back into a variant it just left.
- **`presentationOf` is exhaustive over `Notification`.** There is no `else`.
  A new variant is a compile error in the center until somebody says how it is
  shown, and the error names the file that owes the answer.
- **The host asks; it does not decide.** The host calls the center and draws
  what the center returns. It keeps the two effects it alone can have — the
  snackbar queue, and the popup that puts the toast above the shell.

## Rationale

**A rule about routing is not a rule about pixels.** The composable is where
the drawing belongs and it is the worst place to keep a decision: the decision
can only be tested by rendering. Moving it out buys a test that needs no
window, and the window test that remains ("the open dialog survives an event
with no notification of its own") stays as the end-to-end proof that the
drawing follows the routing.

**Totality is a compile error, not a review.** The accepted change asks for
every notification to produce exactly one visible response, and asks that the
property be pinned by a test that fails when a variant is added without a
branch. A test that enumerates the variants is a snapshot: it fails when
somebody remembers to update it. An exhaustive `when` fails when somebody
does not. The compiler holds the property; the test only states it.

**One owner, two questions.** The host and the center would answer the same
question twice if the center were only a copy of the host's `when` blocks. So
the center holds the answers, and the host asks. The host's rendering block
switches over the center's `Presentation`, so there is one place where a
variant becomes pixels and one place where a variant becomes a decision.

## Consequences

- The routing rules are pinned by plain JVM tests; the Compose test remains as
  the proof that the drawing follows.
- A new `Notification` variant cannot be added without deciding how it is
  shown. The compiler says so, in the file that owes the answer.
- The centre is the place to look for "what happens when two events arrive" —
  there is no second answer hiding in a composable.
- The host grew a `Presentation` hierarchy instead of a `when` over
  notifications. The drawing code is longer by a few lines and says the same
  thing.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/components/NotificationCenter.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/components/NotificationHost.kt`
- `openspec/changes/notification-routing-must-be-total/` — the accepted change
  that asks for the routing to be total
