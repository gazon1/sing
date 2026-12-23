---
title: "The sync engine is assembled in one place: its phases are parameters, not defaults"
date: 2026-12-24
status: accepted
tags: [sync, wiring, testing]
---

# Context

`SyncEngine` built its own push phase and pull phase, out of a dozen raw dependencies
it held for nothing else: the auth repository, the id generator, the shadow store, the
patch builder, the document writer, the retry policy, the clock, the HLC factory, the
scheduler and a nullable bootstrapper placeholder. Every one of them had a default or
a default-built phase, so an omission was a compile error nowhere.

Two things followed. A missing collaborator was replaced by a default rather than
reported, and there were two assembly paths — the production graph and the test's own —
that could differ, and did. The pull shipped without a shadow store while every test
passed, because the tests assembled their own phase.

# Idea

The engine does not build its phases; the caller that assembles the engine owns every
dependency the phases need. There is one production assembly and one test assembly, and
they have the same shape — the test's is the production one with fakes underneath.

# Decision

**`SyncEngine` takes its push phase, its pull phase, its state and its handler registry as required parameters, and holds no dependency that exists only to build them.**

- The constructor parameters that existed only for phase construction are gone:
  `authRepository`, `idGenerator`, `shadowDao`, `patchBuilder`, `writerProvider`,
  `scheduler`, `retryPolicy`, `clock`, `hlcFactory`.
- The nullable `bootstrapper` placeholder is gone. It existed because Koin resolves a
  bean when it is first asked for, and the real bootstrapper registers handlers in its
  `init`; the engine never used it, and the handler registry now carries the handlers
  from the engine to the pull directly.
- `handlerRegistry` is required and shared: the engine registers handlers into it and
  the pull phase reads it, so a handler the engine accepts is a handler the pull
  applies.
- `deviceRegistration` stays nullable — a client without a device registry has nothing
  to register — but it is no longer defaulted: a caller says whether the client
  registers a device rather than inheriting the answer.
- The tests build the engine through one factory (`buildTestSyncEngine`), which has the
  same shape as the production assembly.

# Rationale

- A default is a way of saying "nobody decided", and a wiring mistake is decided by
  nobody. Making the parameters required moves the decision to the place that has the
  information to make it.
- Two assembly paths that may differ are two things that can be wrong. One path in
  production, one path in the tests, same shape — the difference is fakes, not shape.
- The engine holding a dependency it never reads is the shape of the bug: it is what
  made "the engine has a shadow store" and "the pull refreshes the shadow store" two
  different claims.

# Consequences

- A new dependency of the push or the pull phase is a parameter of the assembly, and
  the compiler names the place that has to change.
- The engine is smaller, and its constructor says what it is rather than what it was
  given.
- A test that needs an unusual collaborator names it; a test that needs none gets the
  defaults the production graph would give it.

# Links

- `docs/decisions/2026-12-24-the-pull-needs-a-shadow-store.md` — the omission this
  change was found through.
- `docs/architecture/sync.md` — how the engine, the phases and the state relate.
