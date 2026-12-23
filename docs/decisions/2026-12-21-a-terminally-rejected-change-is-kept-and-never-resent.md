---
status: accepted
title: "A change the server refused for good is kept, and never sent again by itself"
date: 2026-12-21
tags: ["sync", "ux"]
---

# A change the server refused for good is kept, and never sent again by itself

## Context

There are two reasons a change of the user's does not reach the server, and they
are not the same reason.

- **The retry budget ran out.** The server was unreachable or busy, the same bytes
  may well be accepted next time, and the change waits in the queue or on the
  shelf. The shelf row returns to the queue by itself when a cycle reaches the
  server (ADR `2026-12-18-the-user-sees-what-is-stuck-and-it-returns-itself`).
- **The server refused the change for good.** The protocol has codes for this:
  `too_old`, `not_found`, `shadow_mismatch`, `too_large`, `field_not_writable`,
  `row_unavailable` — the server says that this change, as it stands, will not
  be accepted. Re-sending the same bytes cannot change that answer, so the
  change is not retried (`SyncProtocol.TERMINAL_ERRORS`).

The first case had a home: the dead-letter shelf, from which the change returns
by itself. The second case had none. A terminally refused patch was **deleted**
from the queue, the local copy of the change was the only thing left, and the
refusal itself left no record: the cycle reported one failed patch, the status
said «the server did not accept your change» for that cycle, and the next cycle
— which had nothing pending — reported a healthy sync. The user was told once,
in a state they had to be looking at, and then the fact was forgotten.

That is the one outcome the specification forbids in words: *«Молча выбросить
его — значит потерять изменение без следа»* (`specs/017-reliable-calendar-sync/spec.md`,
section 6). The change was not lost from the device — the document still holds
the user's edit — but the *refusal* was lost, and with it the answer to the only
question the user has: «why is this not on my other device?».

## Decision

**A terminally refused change is kept, is never sent again by itself, and waits
for the user.**

- **It is a state of its own, not a flavour of a retry.** The shelf holds three
  kinds of row and the key tells them apart: an outbound patch whose budget ran
  out (returns by itself), an inbound event this device could not read (never
  returns), and an outbound patch the server refused for good (never returns,
  waits for the user).
- **The data is kept.** The payload, the owner, the profile, the document the
  change belongs to and the reason the server gave travel with the row. The
  user's change is not thrown away, and the refusal is not forgotten.
- **The same bytes are not offered again.** A refused change does not go back to
  the queue — not by the cycle, not by a backoff, not by the automatic return of
  the shelf. The server already gave its answer; asking again changes nothing.
- **The user is told, and the telling lasts.** The refusal counts as unsent work:
  the document carries the «waiting to be sent» mark, the sync status says the
  server did not accept the change, and it keeps saying so across restarts,
  because the record is in the database.
- **The user resolves it by acting.** A newer edit of the same document replaces
  the refusal — the user changed their mind about what the document should say,
  and the newer edit is the one the server gets. Nothing else clears a refusal:
  a successful cycle does not, and a network that comes back does not.

## Rationale

**Why not keep the change in the queue and let the backoff decide?** Because a
backoff says «ask later», and the server has already said «not like this». A
patch parked in the queue with a distant `next_attempt_at` is a promise the
system cannot keep, and the queue would have to grow a second notion of
«never». The shelf already exists for work that is not on the server, and the
kind-by-key convention is already there — a third kind is one more prefix, not a
second mechanism.

**Why not let the refused change return to the queue, like the exhausted one?**
That would turn a refusal into a delay. The server refused the *content* — the
base version is behind, the row is gone, the field is not writable. The next
cycle would send the same bytes and get the same answer, and the user would
watch their change bounce while the status says «trying again».

**Why keep the change at all?** Because the user still owns it. The local
document holds their edit, and the next edit re-diffs from what the server
really holds and carries the fields again — that part already worked. What was
missing was the *record*: which change was refused, why, and to whom. Without
it, the app cannot say «this is what the server would not take», and the user
cannot tell «the server refused my change» from «my change never left the
device».

**Why is the removal the user's action and not a cleanup?** Because the refusal
is information about the user's own work, and only the user knows whether that
work still matters. A cycle that quietly deleted the record on the next success
would erase the answer to «why did this not sync?» exactly when the user is
about to ask it — and would make the state depend on network timing. The newer
edit is the user's decision, and it is the decision the contract names: the
user fixed the change and sent it again, or the user left it alone.

**Why is this not a screen and a button?** The screen was rejected by the
previous decision: the mark belongs on the document, in the list the user reads
the work in. This decision adds no new place to look — it adds a third kind of
row to the shelf that already exists and a state the status already had.

## Consequences

- The dead-letter shelf has a third kind of row, told apart by the key
  (`reject:`), and the automatic return of the shelf skips it.
- A cycle that reaches the server does not probe it for a shelf that holds
  nothing but refusals: there is nothing to return, so there is nothing to ask.
- A terminally refused patch is **not** deleted from the queue any more. It is
  moved to the shelf in one transaction, so there is no state in which the
  change is in neither place.
- The local document keeps the user's edit, and the shadow marker is released,
  so the next edit re-diffs from what the server holds and carries the fields
  again.
- The refusal is visible: the mark on the document, the sync status, and the
  pending count — and it survives a restart, because it is a row in the
  database.
- A newer edit of the same document that the server accepts clears the refusal.
- The user's other work is untouched: another owner's or profile's refusals stay
  where they are, and the owner's erase takes them with the rest of the owner's
  sync metadata.

## Links

- Specification: `specs/017-reliable-calendar-sync/spec.md` (the reliable sync
  architecture, in Russian)
- Previous decision: `docs/decisions/2026-12-18-the-user-sees-what-is-stuck-and-it-returns-itself.md`
- OpenSpec change: `openspec/changes/2026-12-18-the-user-sees-what-is-stuck/`
- Pull request: #3807
