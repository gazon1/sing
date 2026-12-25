---
title: "The pull needs a shadow store: a required collaborator is not a default"
date: 2026-12-24
status: accepted
tags: [sync, pull, shadow, wiring]
---

# Context

The pull phase refreshes the shadow store after it applies an event: the shadow is
what the next push diffs against, and the lost-race revert restores from it. Without
a refreshed shadow, a lost race restores a stale document instead of the server's,
and an entity this device never pushed has no base at all.

The parameter that carried the shadow store was nullable and had a default, and the
production graph left it out. Nothing failed: the pull compiled, the pull ran, and it
silently skipped the refresh. Every test was green, because every test built its own
phase — with the shadow wired.

The wiring that was missing was the production wiring. The default made the omission
invisible, and the tests could not see it, because the tests were not testing the
graph the application runs.

# Idea

A collaborator a phase cannot work without is a required parameter. Not nullable, not
defaulted, and — because a parameter the compiler does not demand is a parameter
nobody thinks about — the production graph assembles the phase in a function the tests
can reach, so that a test can exercise the production composition and not a copy of it.

# Decision

**`PullPhase` takes the shadow store as a required parameter, and the production graph assembles the pull phase in a function the tests can call.**

- `PullPhase.shadowDao` is `SyncShadowDao`, not `SyncShadowDao?`, and has no default
  value: a phase without a shadow store does not compile.
- `Scope.syncEngine()` in the sync DI module is `internal` rather than `private`, so a
  test can build the engine the way the application does. The regression test drives
  that function; it does not rebuild the graph.
- An arch guard asserts that the production `PullPhase(...)` passes the shadow store
  and that the parameter is neither nullable nor defaulted, so the omission cannot
  come back as a default.

# Rationale

- The omission was invisible precisely because a default stood in for it. A required
  parameter turns a silent omission into a compile error at the place that assembles
  the phase.
- A test of a copy of the graph proves nothing about the graph. The production
  assembly is the thing that shipped broken, so the production assembly is the thing
  under test.
- The arch guard exists because a default is a one-line change and a regression test
  is a test that has to be read to be believed: the guard says the shape of the
  wiring, and the test says what the wiring does.

# Consequences

- The pull cannot be built without a shadow store, in production or in a test.
- The production assembly of the sync engine is reachable from the tests, which means
  it can be asserted on and not only compiled.
- A phase that legitimately has no shadow store has to say so in its own type, not by
  passing null.

# Links

- `docs/decisions/2026-12-24-the-sync-engine-is-assembled-in-one-place.md` — the
  other half of the same change: the engine's phases are parameters too.
- `docs/architecture/sync.md` — how the pull, the push and the shadow fit together.
