---
title: "A confirmation answers the warning that is on screen"
date: 2026-12-14
status: accepted
tags: [profiles, sync, ui]
issue: "#2685"
---

# A confirmation answers the warning that is on screen

## Context

Deleting a profile that still holds changes the server has not seen stops at a
warning: the queue is counted, and the user is told how many changes are at
stake before the profile goes.

The warning is one slot in the ViewModel's state, and the answer arrives as
`ProfileSwitcherIntent.ConfirmDelete(profileId)`.

The first implementation took that intent at its word. It cleared the warning
and deleted the profile it was given — without asking whether a warning was
standing, and without asking whether the warning was about that profile. So
the queue check the warning exists for was worth nothing: an intent that costs
nothing to send deleted any profile, with whatever changes it held, silently.

The same hole was open in the other direction. Two delete requests for one
profile were two deletes: the second counted the queue again and deleted a
profile that was already gone — a failure the user was shown for a request
they had made once.

## Idea

A confirmation is an answer to a warning. It applies to the warning that is on
screen, it applies once, and a request that arrives while another one is still
being handled is the same request.

## Decision

**A confirmation without a warning deletes nothing.**

- `ConfirmDelete(id)` deletes only when a warning is standing **and** it is
  about that profile. A confirmation without a warning, or about another
  profile, deletes nothing and reports nothing: it is not an answer, so it is
  not a delete either.
- The warning is read and consumed together, under one lock. A second
  confirmation that arrives while the first is being handled finds the slot
  empty — so the profile is deleted once, not twice.
- A delete in flight is tracked per profile, and the tracking lasts as long as
  the operation does: from the count, through the user's answer, to the delete
  itself. A second request for the same profile at any of those moments is the
  same request, and is dropped rather than counted again and deleted again.
  The registration is held while the repository deletes the profile — released
  before the delete, a request that arrives in that window would find the
  profile free and delete it a second time.
- The registration belongs to the phase that holds it. Every hand-over — to the
  user's answer, to the delete — is a new token, and only the token in the
  table may be released. A request that finishes late therefore cannot release
  the registration of the phase that came after it.
- A count that comes back after its request was answered — the user dismissed
  the warning, or the request was superseded — is dropped. A warning that
  reappears after the answer is a question asked twice.
- The lock is local to the ViewModel and holds nothing across a suspension:
  the count and the delete happen outside it, so a profile's delete never
  blocks another profile's.

## Rationale

The alternative was to keep the confirmation as a plain command and rely on the
screen to send it only when a warning is standing. That makes the safety
property a property of the caller: every future caller — a deep link, a
voice command, a test, a second screen — has to remember the rule, and the
rule is the whole point of the warning. A warning that a caller can bypass is
not a warning.

The alternative for the repeated delete was to make the repository's delete
idempotent. That asks the wrong layer to carry the rule: the repository is
asked to delete a profile, and it says whether it could; whether the *request*
is a repeat is something only the ViewModel knows.

Making the warning slot single and its consumption atomic is what keeps the
rule in one place. The alternative — a separate "is deleting" flag per
profile, or a general operation manager for the ViewModel — is more machinery
than a warning slot and a delete in flight need.

## Consequences

- `ConfirmDelete` changed its meaning: it is now an answer, not a command. A
  caller that wants a profile gone has to ask for the delete first and wait
  for the warning.
- The ViewModel holds one lock and one table of the deletes in flight. Both
  are local to it; no other component takes part in a profile's delete.
- The lock is never held across the count, the delete, or the wait for the
  user's answer, and it is held across the release as well: the release is a
  decision about the table, and a decision made off the table is a decision
  about a state nobody else can see.
- The tests that pin this are behavioural: a confirmation without a warning
  deletes nothing, a confirmation about another profile deletes nothing, a
  repeated confirmation deletes once, and two delete requests for one profile
  are one delete.

## Links

- Issue #2685
- ADR `2026-12-14-a-queue-that-cannot-be-counted-is-not-an-empty-queue`
- ADR `2026-12-14-the-profile-record-does-not-travel-yet`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/profile/ProfileSwitcherViewModel.kt`
