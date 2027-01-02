# periodical-recap

## What

Add a place where the user reads what they did in a period that has closed: the
tasks they completed, the notes they wrote, the time they tracked, and the
titles of some of the tasks they finished.

The recaps are written when the user reads them, and the period the user is
living in is shown on top of the list without being written.

## Why

The application keeps a record of every task, every note and every tracked
minute, but it never says what those records add up to. The user who wants to
know "what did I actually do last week" has to open three screens and count
things by hand.

The information is there. What is missing is the summary.

## Scope

### In scope

- A summary of one closed period: the counts, and the titles of up to five
  completed tasks.
- The period the user is living in, shown but not written.
- Two ways of reading the recaps: by day and by week.
- The recaps of the current profile only, and their removal when the profile is
  reset.
- The catch-up that writes the recaps of the periods that closed while the
  device was off.

### Out of scope

- Sending the recaps anywhere. A recap is a local summary; it is not synced and
  is not part of a backup.
- Editing a recap, or writing one by hand. A recap is derived from the work it
  describes.
- A recap for a period that has not closed.
- Recapping anything other than tasks, notes and tracked time.

## Why a spec and not a change

This adds a screen the user has never seen, with rules about when a period
becomes a record and what a record says. The observable behavior worth
specifying is exactly those rules; the rest is plumbing that follows from them.

## References

- `docs/decisions/2026-12-29-the-recap-is-written-when-the-user-reads-it.md`

## Status

**Proposed.** The implementation follows this proposal.
