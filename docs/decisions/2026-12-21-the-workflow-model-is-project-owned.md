---
title: "The workflow model is project-owned where the platform is looser than the package"
date: 2026-12-21
status: accepted
tags: ["ci", "pkl", "architecture"]
issue: 3883
---

# The workflow model is project-owned where the platform is looser than the package

## Context

The workflows of this repository are written in Pkl (#3881). The Pantry
package `com.github.actions` models the workflow, the job and the step, and
that package is the one every workflow should be written against: it is
maintained, it is typed, and it is not this repository's own invention.

It is also stricter than GitHub Actions in a few places, and the difference
bites exactly where this repository does its work:

- `concurrency.cancel-in-progress` is a boolean in the package; GitHub accepts
  an expression there, and two of the workflows use one to cancel the run of
  a ref that was superseded.
- the default of a workflow input is a string in the package; GitHub accepts a
  boolean and a number, and the `population` and `cold_cache` inputs of
  `ci.yml` are exactly those.
- `concurrency.queue` does not exist in the package; GitHub has had it since
  2022, and the release workflows use it to keep a promotion from queueing
  behind itself.
- a matrix value is a list of strings in the package; GitHub accepts a single
  value and a list of objects, and the Android lane of this repository uses
  both.

The ways out are three: widen the package, fork it, or own the envelope.
Widening the package is a change to a project this repository does not own,
and it would have to wait for an upstream release; forking it would make the
next Pantry upgrade a merge of two histories. Owning the envelope means the
repository writes the part where GitHub is loose, and borrows the part where
the package is strict and correct.

## Idea

- The step, its `with:` inputs and its `run:` script come from
  `com.github.actions`: they are typed, they are the part the package models
  well, and they are the part that changes rarely.
- The workflow envelope and the job around the steps are project-owned: the
  four places above, and nothing else.
- The shared policy — safe checkout defaults, least-privilege permissions,
  concurrency, artifact policy, the local Composite Actions — is a small
  module of named helpers (`.github/pkl/lib/Policy.pkl`), not a framework.

## Decision

- **The envelope is project-owned.** `.github/pkl/lib/Workflow.pkl` declares
  the workflow and the job, and it is the only place where the four places
  above are modelled. The steps come from the package, imported as
  `@com.github.actions/Workflow.pkl`.
- **The shared policy is a module of functions, not a base class.** A helper
  is a named function (`checkout()`, `checkoutWithCredentials()`), and the
  safe reading is the default: a helper that keeps the credential is a
  different function, not a flag on the same one. The tests of these helpers
  are in `.github/pkl/tests/Policy.test.pkl`.
- **The package is not widened and not forked.** A difference between the
  package and GitHub is closed on this side of the boundary, and it is
  written down here, so that the next Pantry upgrade is a review of four
  places rather than of a hidden patch.

## Rationale

**The borrowed part is the part that does not change.** The step model is
the part every workflow shares and the part GitHub extends slowly; the four
places above are the part this repository uses in a way the package does not
allow. Borrowing the first and owning the second keeps the typed surface
large and the owned surface small.

**A safe default is a default, not an argument.** `checkout()` leaves no
credential behind and `checkoutWithCredentials()` is a different function.
A boolean flag would let a caller write `checkout(credentials = true)`
without reading why it is safe there, and the review of a workflow would have
to notice the flag rather than notice the name. The names are the review.

**The owned surface is written down.** The four places are the whole of the
owned surface. A future Pantry release that accepts an expression for
`cancel-in-progress` is a change to this repository's model and a deletion
from it, and both are visible in the review of that upgrade.

## Consequences

- The Pantry upgrade is a review of four places and of the step model, not a
  merge.
- The project-owned model is a file a reviewer can read in one sitting:
  `.github/pkl/lib/Workflow.pkl`.
- The policy helpers are covered by their own tests, so a change to a
  default fails in the Pkl test suite and not only in a workflow contract
  failure that names a symptom instead of a cause.
- The repository owns the compatibility with GitHub for four constructs. If
  GitHub removes one of them, the removal is visible here.

## Links

- #3881 (the epic), #3883 (the migration), #3884 (the tests of the policy)
- `docs/architecture/workflow-sources.md` — the sources and the pipeline
- `.github/pkl/lib/Workflow.pkl`, `.github/pkl/lib/Policy.pkl` — the owned
  envelope and the shared policy
