---
title: Remove the global Koin teardown from the parallel JVM test suite
status: accepted
date: 2026-12-04
tags: [testing, gradle, koin]
---

# Remove the global Koin teardown

## Context

`forkEvery = 0` means the JVMs are REUSED across classes instead of one JVM per
class, and the classes run concurrently — so a global container started by one class
is visible to the classes that share its JVM. `KoinIsolationExtension` was registered
globally and called `stopKoin()` after every class, to keep one class's global
container from leaking into the next.

Two things made that extension redundant:

- No test uses the global Koin context any more — every test builds its own
  `koinApplication { … }` graph, and `NoGlobalKoinInJvmTestsTest` already rejected
  `startKoin` in `jvmTest`.
- The teardown was order-sensitive by construction: with classes running
  concurrently, one class's `stopKoin()` could pull the graph out from under a
  sibling that was still using it (the hazard `ToolRegistrarTest` documents).

The extension's own comment still described per-class JVM forking as the isolation
mechanism — a mechanism the build had already turned off.

## Decision

- Delete `KoinIsolationExtension` and its `META-INF/services` registration. Nothing
  is torn down globally any more, because nothing is global.
- Extend `NoGlobalKoinInJvmTestsTest` to scan BOTH test roots (`commonTest` and
  `jvmTest`) and to cover the global-context entry points the pinned Koin exposes:
  `startKoin`, `stopKoin`, `loadKoinModules`, `GlobalContext` and `KoinPlatformTools`.
  A positive control proves the guard fires.
- Read the Kotlin SYNTAX TREE, not the text. The guard parses each file with the
  Kotlin PSI (`KoinGlobalCallScanner`) and reports an IMPORT of a forbidden name —
  alias form included — or a FULLY QUALIFIED reference under `org.koin.` to one.
  A comment, a string or a URL that names a global API is not a call to it, and a
  call behind a fully qualified name or an alias import is caught even though no
  plain name appears in the text. Konsist exposes no call provider, so the small
  PSI visitor is the part Konsist cannot express; the PSI environment is
  bootstrapped the way Konsist bootstraps its own.
- Correct the build comments that claimed `forkEvery = 1` isolated Koin.

## Consequences

- A test that reintroduces a global Koin call is REJECTED by the guard, instead of
  being cleaned up afterwards by an order-sensitive callback.
- `ForkEveryIsolationTest` no longer asserts the extension's registration; it still
  asserts `forkEvery = 0`, which is now safe because there is no process-wide state
  to isolate.
- No new DI abstraction, test base class or extension was introduced.
- The guard now depends on the Kotlin PSI (`kotlin-compiler-embeddable`), which
  Konsist already brings onto the runtime classpath; it is declared for the
  jvmTest compilation because the guard names PSI types.

## Links

- `docs/decisions/2026-10-28-fork-every-disabled.md`
- `docs/decisions/2026-09-25-test-parallelization.md`
- `shared/build.gradle.kts` jvmTest block
- Issue #3348
