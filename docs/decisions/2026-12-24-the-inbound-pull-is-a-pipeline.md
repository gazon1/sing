---
title: "The inbound pull is a pipeline, and the cursor policy is a table"
date: 2026-12-24
status: accepted
tags: [sync, pull, cursor, testing]
---

# Context

The inbound pull was one loop that did four things: it asked the transport for a page,
read the page's position to decide whether to ask again, decided which of the page's
events could be applied, and applied them — deciding for each event what the cursor
does and how the event is counted.

The last of those was spread across the loop's own `when`: the fact about the event
(the event was applied, or superseded by the snapshot, or unreadable, or unusable) was
the same thing as the effect on the cursor and on the counts. A classification that
was not in that `when` had no behaviour at all, and a rule about the cursor could only
be tested by running a whole pull and reading the cursor afterwards — which says that
the pull stopped, and not which rule stopped it.

# Idea

The stages of the pull are named, and each stage answers one question: fetch asks the
server for a page, validate says which of the page's events may be applied, apply
classifies and applies them, and the cursor is committed once, at the end. The fact
about an event and the effect of that fact on the cursor are separate things, and the
effect is a table with one row per fact.

# Decision

**The pull classifies each event and asks a cursor-policy table what the classification means for the cursor and for the counts.**

- `PullClassification` says what happened to an event: `Applied`, `Superseded`,
  `SafeSkip`, `TransientFailure`, `Unsupported`, `Corrupt`, `ScopeGone`.
- `PullCursorPolicyTable` says, for each classification, whether the cursor may pass
  it (`Advance` or `Hold`) and how it is counted (`Applied`, `Dropped` or
  `NotCounted`). The table is the only place that says it.
- The fetch stage is `PullPageFetcher`, the validate stage is `PullPageValidator`, and
  the pagination arithmetic is `PullPagination` — all separately testable, without a
  pull.
- The cursor is committed once, after the loop: a page that applied cleanly must not
  leave a cursor behind if the next page stops the pull, because the events of the
  first page would then be delivered again for nothing.

The table, row by row:

| Classification   | Cursor  | Counted as  |
|------------------|---------|-------------|
| Applied          | Advance | Applied     |
| Superseded       | Advance | Applied     |
| SafeSkip         | Advance | Dropped     |
| TransientFailure | Hold    | Dropped     |
| Unsupported      | Hold    | Not counted |
| Corrupt          | Hold    | Not counted |
| ScopeGone        | Hold    | Not counted |

# Rationale

- The fact and the effect were one thing, so a new fact had to be added in three
  places at once, and missing one of them produced a pull that stopped where it
  should not have, or that passed where it should not have. The second of those loses
  data without a word.
- A rule that can only be tested through the whole pull cannot be told apart from any
  other rule. Naming the stages makes each of them assertable on its own terms.
- The cursor is committed at the end because a per-page commit would move the cursor
  past events the pull never applied — the events of a page that applied cleanly are
  applied, but the events of a page that stopped the pull are not.

# Consequences

- A new classification is a row in the table, and the compiler says when the row is
  missing.
- The stages are testable apart: the position arithmetic, the validation and the
  policy table each have their own tests.
- The behaviour of the pull is unchanged. The pull stops where it stopped, counts what
  it counted and commits the cursor where it committed it — the change is in where
  those rules are written down, not in what they say.

# Links

- `docs/architecture/sync.md` — how the pull, the cursor and the shadow fit together.
- `docs/decisions/2026-12-24-the-sync-engine-is-assembled-in-one-place.md` — the
  other assembly in the sync cycle.
