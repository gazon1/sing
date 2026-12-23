---
title: "The switch signs in before it erases"
date: 2026-12-23
status: accepted
tags: [auth, sync, database]
issue: '#3807'
---

# The switch signs in before it erases

## Context

Replacing an account is one operation with three steps: deliver the departing account's
queued work, sign in to the incoming account, and erase the departing account's local
rows. The order of the last two was wrong, and the wrongness was invisible in the code:
the switch validated the *shape* of the credentials, erased the departing account's rows,
and only then asked the provider whether the password was any good.

`AuthDomain.validateEmail` and `AuthDomain.validatePassword` check that the address looks
like an address and that the password could be one. They do not check that the account
exists, that the password opens it, or that the provider can be reached. The check that
could — `AuthRepository.signIn` — ran after the erase.

So the switch had a reachable outcome in which the user was signed in to their old
account with its local data gone: a wrong password, a provider that was down, or a
network that was not there. The user was left in the account they had asked to leave,
holding an empty one, and the work they had not yet sent was gone with it.

## Idea

1. **Keep the order, add a preflight.** Ask the provider whether the credentials work
   before the erase, and ask again for the sign-in. Two provider calls, and the second
   one can still fail after the first succeeded.
2. **Sign in first, erase after.** The provider decides whether the new credentials work
   before anything is destroyed; the erase happens only once they do.
3. **Erase into a scratch area and commit later.** Keep the departing account's rows
   until the whole switch is done, and drop them at the end. Nothing is destroyed early,
   and a failure leaves everything.

## Decision

**The switch signs in before it erases.** The order is delivery, sign-in, erase.

The delivery stays first: the queued work belongs to the departing account and has to go
out under the session that owns it. A session that has already been replaced cannot send
it.

The sign-in comes before the erase because the erase is the only irreversible step. A
sign-in that fails after an erase leaves the user with an emptied account and no way
back; a sign-in that fails before it leaves them exactly where they were.

The owner that is erased is the one captured **before** the sign-in. After the sign-in the
current session is the incoming account, so an erase that read the session at that point
would remove the wrong account's rows.

The erase is the one step whose failure is not a clean refusal: the sign-in has already
happened by then, so the device is signed in to the new account and the departing
account's rows are still on disk. That outcome is reported as a failure whose message says
so — a message claiming the user was still signed in to the old account would be false —
and the erase runs in one transaction, so nothing is half erased.

## Rationale

Option 1 was rejected because it asks the provider twice and the second answer is the one
that counts: the preflight can succeed and the sign-in can still fail, and by then the
erase has happened. It buys a narrower window for the same loss.

Option 3 was rejected because it is a second storage design — a scratch area, a commit
step, a recovery path for a half-finished switch — for an operation whose difficulty is
the ordering, not the atomicity. The erase is already one transaction over one owner's
rows; the only thing it needed was a step in front of it.

The order is not "sign-in, delivery, erase". The delivery is the departing account's
work and it goes out under the departing account's session; a session that has already
been replaced cannot push it.

## Consequences

- A refused switch — no network, wrong password, provider down — leaves the device exactly
  as it was: the same session, the same local data. This is the ordinary case on a plane,
  and it now costs nothing.
- The format check is what it says it is: a cheap local check that keeps nonsense off the
  network. It is not, and never was, a substitute for authenticating.
- The erase can fail after the sign-in, and the switch cannot undo that. The failure says
  what is true, and the rows are still there — the user can be told, and the cleanup can
  be retried.
- `AccountSwitcherTest` pins the refusal: the departing account's data is still there
  after a rejected sign-in. `AccountSwitcherEraseFailureTest` pins the half-failed switch
  against a real database: the transaction rolls back, and the failure names the state it
  leaves behind.

## Links

- Issue #3807
- [Switching users delivers, then erases](2026-10-05-switching-users-delivers-then-erases-the-departing-user.md)
- [The account switch holds the sync cycle still](2026-12-22-the-account-switch-holds-the-sync-cycle-still.md)
