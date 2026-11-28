---
title: "A second module proves the MVI library boundary"
date: 2026-11-28
status: accepted
tags: [mvi, architecture, module-boundary, documentation, tests]
epic: "#3268"
issue: "#3271"
---

# A second module proves the MVI library boundary

> Execution record for #3271, stage 3 of epic #3268. #3269 decided the boundary, #3270 extracted the
> runtime into `:mvi` (ADR `2026-11-28-mvi-runtime-lives-in-its-own-module.md`), and the merged #3284
> contract fixed the API/ownership questions. This entry records what proving the boundary from the
> outside changed, and what it deliberately did not.

## Context

The extraction in #3270 proved that `:mvi` does not *depend on* `:shared`. That is one half of
reusability. The other half is that a consumer can build on the published surface without reaching
for application types, and that the published surface is exactly what the documentation claims. Both
halves were unproven:

- Every existing consumer of `MviViewModel` lives inside `:shared` and may use package-internal
  helpers, `internal` declarations or app types that a foreign consumer could not see.
- No document told an outside reader what the library actually exports, what the `EventBus`
  contract is, or who owns the scope.

The acceptance criteria of #3271 name a fixture that "contains no imports from `com.singularity.todo`".
That literal form is unsatisfiable: the library's published package **is**
`com.singularity.todo.core.ui`, fixed by the merged #3269/#3284 contract. The satisfiable reading —
and the one this ADR records — is: *the fixture imports nothing from the application except the
published `:mvi` surface itself*.

## Idea

Prove the boundary with the smallest artifact that can fail: a real Gradle module that depends on
`:mvi` and nothing else, defines its own contract types, and is compiled and tested on both targets.

- A separate module, not a source set inside `:mvi`: a source set can see `internal` declarations of
  its own module, so it cannot prove the *published* boundary.
- The fixture's own package (`com.singularity.mvi.consumer`) is deliberately outside
  `com.singularity.todo`, so every `com.singularity.todo.*` import it contains is visible in review
  as an import of the library's published API and nothing else.
- The proof is a gate, not a document: a Gradle task resolves the production dependency graph of
  every production source set and fails on any coordinate outside the allow-list, and a test scans the
  fixture's sources for imports outside the published type list.

## Decision

1. **The fixture is the module `:mvi-consumer`.** It declares `api(project(":mvi"))` and nothing
   else; its production sources are in `commonMain`, its tests in `commonTest` and `jvmTest`.
2. **The fixture defines its own vocabulary**: `CounterState`, `CounterIntent`, `CounterEvent` and a
   `RecordingDiagnostics` implementing the library's `MviDiagnostics`. It never imports `AppError`,
   `CrashReportingPort`, `reportingScope`, `AutoCloseableCoroutineScope`, `createBackgroundScope` or
   `testScope()`.
3. **Child-scope ownership is local to the fixture.** The library publishes no child-scope or
   closeable-scope API (settled by #3284). The fixture builds `SupervisorJob(parentJob)` plus
   `CoroutineScope(context + job)` itself, exactly as a foreign consumer must, and the fixture's
   test proves that clearing the ViewModel cancels that child `Job` and leaves the parent test scope
   alive.
4. **Two independent checks guard the boundary.**
   - `ConsumerApiVisibilityTest` (a source scan in `jvmTest`) pins the published top-level type list
     of `:mvi` against the list in the guide, pins the base-class helpers as non-public, and pins the
     fixture's own imports as a subset of the published surface. The scan reads **every production
     source set** of the library — `commonMain` and the platform roots — because `:mvi` is a
     multiplatform library and a public type written in `jvmMain` or `androidMain` is published to
     exactly the consumers a `commonMain` type is. A scan of `commonMain` alone would keep reporting
     the documented nine while a tenth type sat in a platform root; a regression test builds a tree
     with a platform source set and proves the type is seen.
     The scan reads the **top level** of the published surface — every public top-level declaration,
     a type, a function, a property or an extension, named the way it is declared — and it does not
     see a member declared inside a published type. Pinning the *complete* public API would need
     compiler metadata rather than a regex that keeps growing, so the promise this ADR makes is the
     list of nine top-level types, and the guide names that limit instead of overstating it.
     A declaration is identified by its **kind and its fully qualified name** — the package it is
     written in and the name it is declared under — and not by its simple name. A simple name is not
     an identity: two public types that share one in different packages are two published types, and
     a scan that counts them by simple name lets a new public type hide behind a published one; a
     published function is not a published type either, and the scan says which it is. The one pair
     that *is* one declaration is an `expect` and its `actual` — the same type written for the common
     source set and for a platform one — and those two collapse because their kind and their
     qualified name are the same. Regression tests pin all three: two types sharing a simple name in
     different packages, an `expect`/`actual` pair, and the kinds of a type, a function and a
     property.
     The scan reads a declaration through what is written in front of it — an annotation is not a
     declaration, and a modifier on a line of its own still writes the visibility of the declaration
     below it — and it **fails when it cannot read a line**: a top-level line that holds a
     declaration keyword and that the scan cannot classify is a finding, not a silence. A check that
     skips what it does not understand reports a surface smaller than the published one, and the
     promise it makes is then false in the only direction that matters. That is what replaces the
     alternative of growing the regex for every new syntax: a form the scan does not read yet is a
     red build until the scan learns it.
     A line can hold more than one declaration — Kotlin allows `public val published = 1; public val
     undocumented = 2` — and the scan reads every declaration of a line, not the first one it finds.
     A declaration written after a semicolon is published all the same, and a scan that stops at the
     first one lets a new public declaration into the library without the ratchet noticing. What
     separates two declarations is a semicolon *outside* a literal and outside a comment: the
     scan masks literals and comments out before it reads a line, so a semicolon inside a string
     does not split a declaration and a keyword inside a comment does not invent one. The same split
     is applied to the members, so a helper made public after a semicolon is seen by the member
     check. Regression tests pin all three: two declarations on one line, a semicolon inside a
     string, and a keyword inside a comment.
   - `:mvi-consumer:verifyConsumerBoundary` (a Gradle task) resolves the production dependency graph
     of every production source set and fails on any coordinate outside the allow-list. It runs in the
     local loop (`hk.pkl`), in `scripts/changed-modules.py`, and in CI — the `MVI library boundaries`
     step of `ci.yml`, in an invocation of its own, because the task resolves dependency graphs and
     is therefore incompatible with the configuration cache. Its report file is written *before* the
     verdict, so a failing run leaves evidence.
     The task *resolves*; `scripts/verify-consumer-boundary.py` *judges*. The rules — an empty resolved
     graph, a coordinate outside the allow-list, a project dependency nobody wrote down, a resolution
     failure — live in the script, and the script has tests for each of them, because rules inside a
     `doLast` block can only be seen working by breaking the build on purpose, and the failure modes
     that matter here are exactly the ones nobody notices by eye. A legitimate transitive dependency
     is accepted: the allow-list is the whole graph of `:mvi`, and the fixture adds nothing to it.
     The judge is invoked through `ExecOperations`, which runs it now and fails the task when it
     fails. The lazy alternative (`providers.exec`) was tried first and did nothing at all: the
     provider was never queried, so the process never started and the task reported green over a
     graph nobody had looked at. A wiring test now pins the eager call.
     The inventory is the resolved **component** graph, not the resolved artifacts. An artifact view
     enumerates artifacts, and a component that produces no artifact is invisible to it: a platform/BOM
     contributes constraints and no artifact, so
     `implementation(platform("org.example:dependency-platform:1.0"))` puts a dependency in the graph
     that the artifact list never mentions, and a check built on the artifact list passes over it. The
     component graph names every component that was resolved, the platform included. The root
     component — the module itself — is excluded: it is in the graph because everything else hangs off
     it, not because it is a dependency. A coordinate that does not resolve still comes back as an
     unresolved dependency rather than as an exception, so the check stays lenient in the way the
     artifact view was. `:mvi`'s own boundary check had the same hole and carries the same fix. A
     wiring test pins both build files, and a judge test proves that a metadata-only platform
     coordinate is rejected.
5. **The fixture uses the application's minimal detekt config, not the application's rules.**
   `config/detekt/detekt-minimal.yml` applies; `:detekt-rules` does not. Those custom rules encode
   application policy (crash reporter shape, Koin usage) that an independent consumer does not have,
   and applying them would make the fixture prove something other than reusability.
6. **The guide documents the contract as it is, not as it could be.**
   `docs/architecture/mvi-consumer-guide.md` lists the nine published types, the scope/close rules,
   the `EventBus` single-consumer/backpressure/close semantics (never "broadcast"), the diagnostics
   seam and its failure table, and the testing pattern — all in a package that is not the
   application's. It says what the API-visibility check covers (the top-level declarations) and what
   it does not (the members inside the published types), so no reader can mistake a source scan for
   a compiler-derived API dump. The one property a consumer cannot read in the type system — that the bus has
   *one* consumer, so two collectors split the events instead of both receiving them — is proved
   from the outside by `EventBusConsumerTest`: one test, not a second copy of the library's suite.
7. **No publication.** No Maven coordinates, no release automation, no SemVer promise. #3271 asks
   whether a second *real* consumer exists; it does not. Only that would open the decision.
8. **The fixture is registered in every inventory a module can be forgotten in**: `settings.gradle.kts`,
   the memory budget, `scripts/changed-modules.py`, `scripts/test-impact-map.py`, `hk.pkl`,
   `config/hooks/pre-push.json` and the CI workflow. The impact map finds the library's production
   source roots by the same rule the scan uses — a source set that holds production code ends in
   `Main` — so a platform root added tomorrow is in the map the day it appears, and a change to it
   selects the check that pins the published surface. A list of source roots written down in the map
   would go stale the day a platform is added, and a stale list is a map that quietly stopped
   looking. It is deliberately **not** in the `koverReport`
   list: the coverage filter is `com.singularity.todo.*` and the fixture's package is
   `com.singularity.mvi.consumer`, so its classes would otherwise count as uncovered application
   code. The Android host-test task the fixture declares exists only because it declares an Android
   target with a host test, and `scripts/check-test-profiles.py` now reads that declaration: a
   module with a `commonTest` source set and no Android target does not have the task, and naming it
   there is a finding rather than a silent expectation of a report that never arrives. The gate reads
   the declaration out of the build script, so it reads it in both DSLs — the Kotlin form and the
   Groovy form — and it ignores string literals, where the same word is text and not a declaration. A change in
   `:mvi` reaches `:mvi-consumer` in `scripts/changed-modules.py`, because the consumer's scan reads
   the library's sources and a verdict about a tree nobody re-read is no verdict.
9. **The consumer test task declares the `:mvi` sources as an input.** Without
   `inputs.dir(rootProject.file("mvi/src"))` the test task would stay `UP-TO-DATE`
   when the library changed, and the gate `scripts/check-test-task-inputs.py` rejects that. The fix
   was probed: editing a file under `mvi/src/commonMain/kotlin` re-ran `:mvi-consumer:jvmTest`. The
   declared input is the library's whole source-set root, not `commonMain`: a file added to a
   platform source set changes the published surface just as much as one added to `commonMain`.

## Rationale

A separate module is the only shape of proof that survives review. A source set inside `:mvi` could
call an `internal` helper and still compile, so it would prove nothing about what an outside consumer
can reach. A test inside `:shared` could use app types and still pass. The fixture module is also the
only place where "the library's public dependencies" is a Gradle fact rather than a claim in a
document.

Two checks rather than one because they fail in different ways: the source scan fails when the
*published surface* drifts from the documentation, and the dependency-graph task fails when the
*fixture* starts depending on something it should not. Either one alone leaves a hole.

The child-scope decision (3) is the substantive one. The temptation was to publish a
`testScope()`/`childScope()` helper so the fixture and the application would share one
implementation. That would export a testing convenience as library API and would make the fixture
stop proving the thing that matters: that an outside consumer can satisfy the ownership contract
with the published primitives alone. The fixture's own two-line helper is the proof.

The literal "no `com.singularity.todo` imports" criterion could only be met by moving the library's
package, which the merged contract fixes; re-reading the criterion as "no application type outside
the published `:mvi` surface" keeps it meaningful and keeps the contract stable.

## Consequences

- The published surface of `:mvi` is now pinned by a test. Adding a public type to `:mvi` fails
  `ConsumerApiVisibilityTest` until the guide's list is updated — the drift is caught, not
  discovered by a consumer.
- `:mvi-consumer` is a second Gradle module in the build; it adds a compile and a test target to CI
  (`:mvi-consumer:jvmTest` and `:mvi-consumer:testAndroidHostTest`) and to the affected-test
  selector.
- The library's own suite and its own boundary check run in CI as well as in the developer's loop.
  Before this change `:mvi:jvmTest` and `:mvi:verifyDependencyBoundary` ran only locally: the
  library every consumer of the application depends on was judged by the person editing it and by
  nobody else. A proof that only a developer can run is a check that does not run.
- The fixture's package (`com.singularity.mvi.consumer`) is not under `com.singularity.todo`, so the
  application's own architecture scans (`MviBoundaryTest`, Konsist scopes) do not see it, and it is
  not covered by the application's coverage denominator. That is intended: it is not application
  code.
- The fixture is not an easement component, because `easement.yml` is an application-architecture
  declaration and the fixture is deliberately outside the application. Adding it would have required
  human approval and would have made the architecture file describe a fixture.
- Both modules are registered in the unwired-surface gate's `SOURCE_ROOTS` (`mvi/src` and
  `mvi-consumer/src`): a module the gate does not read is a module whose unwired code cannot be
  reported, and the gate's own rule says every Kotlin module in `settings.gradle.kts` is covered.
  The fixture's `CounterViewModel` is a test double living in a production source set, so it carries
  one exemption row — **scoped to the file the row names**, because a symbol name is not a place and
  an exemption that covered every file with that name would hide a genuinely unwired symbol behind
  an unrelated declaration.
- Both boundary checks now take their inventory from the resolved component graph, so a
  metadata-only dependency is no longer invisible to them. With
  `implementation(platform("org.junit:junit-bom:5.11.4"))` in place, the artifact-based check
  reported green while the fixture had a dependency nobody wrote down; the component-based check
  fails and names `org.junit:junit-bom`. The allow-lists did not change: the component graph of the
  real dependencies is the same seven coordinates the artifact graph was.
- Nothing prevents a second real consumer from appearing. When it does, the guide's dependency
  coordinates and the missing publication decision become the next problem, not this one.

## Links

- Epic #3268; boundary #3269; extraction #3270; consumer proof #3271; source-root inventory #3285.
- ADR `2026-11-27-mvi-library-module-boundary.md` — the boundary being proved.
- ADR `2026-11-28-mvi-runtime-lives-in-its-own-module.md` — the extraction this proves.
- ADR `2026-10-22-an-event-bus-has-one-consumer.md` — the bus contract the guide documents.
- `docs/architecture/mvi-consumer-guide.md` — the guide this ADR is the decision record for.
- `docs/architecture/mvi-library-boundary.md` — the canonical contract document.
- `mvi-consumer/` — the fixture module.
- `mvi-consumer/src/jvmTest/kotlin/com/singularity/mvi/consumer/ConsumerApiVisibilityTest.kt` — the
  source scan.
