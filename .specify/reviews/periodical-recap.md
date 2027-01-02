---
change: periodical-recap
verdict: pass
date: 2027-01-02
pr: https://github.com/gazon1/sing/pull/4047
reviewed: 8ea53ee589c92c1f3e11e73b3a4878abdd051261
documents: sha256:86d3b08929b1ff4892525385b000cfefe5c2e674128fbcc9c26b91f09dc707e4
---

## What was reviewed

The change `periodical-recap` and the three commits that answer the defect of
its screen: `d50f9763040`, `9a180657223` and `8ea53ee589c`. The commits are
the write of the closed periods; the defect is that the screen kept saying it
was writing after the write was gone.

The commit that carries this verdict touches this file only; the code it
speaks about is the code of the reviewed commit.

The review was read-only and was made by two agents that did not write the
code. Neither ran Gradle: the machine was loaded, so the review says nothing
about the test run. The test run is a separate fact — the runs made locally
are listed in the pull request, and the CI run of the reviewed commit is the
one the branch protection reads.

The digest above is over the contract of the change at the reviewed commit —
`proposal.md` and `specs/periodical-recap/spec.md` — the way the repository's
own verdict gate computed it: the path of each document, a null byte, the bytes
of the document and a null byte, in that order.

## What the change is about

**The write of the recaps is one at a time, and a cancelled write puts the
flag down.** The write of the period the user read was dropped when they read
another one, and the flag of the generation stayed up: the screen said it was
writing for as long as it was open. The refresh wrote on its own, so two
writes could run at once, and each of them put the flag down while the other
was still writing.

A mutex guards the write now. The flag goes up when the work starts and comes
down in a `finally` — including when the work ends because it was cancelled. A
write that waits for its turn and is cancelled while it waits changes nothing:
the write that holds the turn is still writing, and the flag says so.

The unique index on `(user_id, period, period_start)` is still what keeps one
recap per period a fact of the database. The mutex is what keeps the screen
from writing the same periods twice; it does not replace the index, and the
index does not replace the mutex.

## Findings

The first pass returned one finding of weight: the failure of a write was
reported after the lock was given back, so a write that was cancelled in
between could lose the report — a failure that nobody heard about is a
failure the screen cannot talk about. The follow-up answers it: the report is
made inside the turn of the write, right after the failure is known and before
the running period is read. The port says it does not wait for anything, so it
costs the turn nothing and it cannot be lost. The event the screen shows is
still handed on after the lock is given back, because handing it on waits for
the screen and a screen that waits must not hold the write of the next period
back. The new test `a failure is reported even when the write is cancelled
afterwards` fails against `d50f9763040` and passes after the follow-up.

The second pass returned one finding of weight in a test: the test that says
the flag of the generation stays up while a write is running did not say
which write the flag belonged to. The write that waits for its turn never
reaches the facts, so the test now says that it asks for nothing and that the
flag belongs to the write that holds the turn. The same pass asked for the
gate of the fake to be described where the fake describes its gates; it is.

## What the review checked and did not find

- The flag is right in every interleaving the code allows: a write that runs,
  a write that is cancelled while it waits, a write that is cancelled while it
  runs, a write that fails, and a write that is cancelled between the failure
  and the report. The mutex is given back on every path — the normal return,
  the exception and the cancellation — and there is no path where it leaks.
- The public surface of the ViewModel and of the use cases did not move: the
  mutex is a private field, and the use cases are called the way they were
  called before.
- The invariants of the change still hold: a closed period is written once,
  the catch-up stays bounded, the running period is shown and not stored, the
  recaps belong to the profile, the reset of the profile takes them with it,
  and the recaps are in neither the sync nor the backup.
- The database schema did not move: the migration 61 → 62 and the unique index
  on `(user_id, period, period_start)` are as they were.
- The command subsystem, the keymap and the palette were not touched by these
  commits; their verdict is the one in
  `desktop-app-commands-and-command-palette.md`.

The second pass observed that the contract of the change says nothing about
the flag of the generation and nothing about the writes that run one at a time.
That is recorded here as an observation and not as a defect: the contract is
silent about the state of the screen, not in contradiction with it, and the
change is not rewritten to make a preference of the reviewer the contract.

## Verdict

**pass**

The defect is gone, the two findings are answered by the commits that came
after them, and the change of the contract is the one the digest above names.
