---
title: "The dependency-usage gate is removed: neither the plugin nor a custom scanner answers the question"
date: 2026-12-04
status: accepted
tags: ["tooling", "gradle", "kotlin-multiplatform", "dependencies", "gates"]
supersedes: [2026-10-19-dependency-analysis-plugin-rejected, 2026-10-19-dependency-usage-known-used-fixture]
issue: "#3353"
---

## Context

Issue #3353 asked for the hand-written dependency-usage scripts to be replaced by the
Gradle Dependency Analysis Plugin or by the Gradle Dependency Resolution API. This
decision closes the issue by removing the check instead: nothing in the repository
detects unused dependencies any more.

What the check was, and what it claimed to be:

- `scripts/check-dependency-usage.py` scanned the tree for imports and qualified
  references, asked Gradle which files each configuration had resolved, read the
  package roots every artifact contributes, and reported the declared dependencies
  that no import reaches;
- `scripts/dependency-usage-known-used.txt` was its positive control: eight
  coordinates that must be seen as used, each with a count of evidence;
- `scripts/dependency-usage-allowlist.txt` and its `.ceiling` were the ratchet: ten
  hand-checked findings, allowed to shrink and never to grow.

Two replacements were tried on this tree before this decision, both of them measured:

1. the plugin `com.autonomousapps.dependency-analysis` 3.21.0, applied to the real
   module matrix and then reverted;
2. the same comparison re-implemented as a Gradle task on the Dependency Resolution
   API, in a module `:tools:dependency-usage`.

Both were rejected, and the second one for a reason that was in its design from the
start.

## Idea

A check is worth keeping only if a green verdict means something. The question this
check answers — "does the project use the dependency it declares?" — was answered here
by matching an import package against the package roots the artifacts contribute. That
match is a namespace comparison, and a namespace is not a coordinate.

## Decision

**The dependency-usage gate is removed, and the repository does not detect unused
dependencies.**

- `scripts/check-dependency-usage.py`, its unit test and the fixtures that went with
  it are gone;
- `:shared:printResolvedArtifacts` and its replacement
  `:shared:exportDependencyUsageResolution` are gone: the resolution is Gradle
s, and
  nothing in the tree asks it to resolve for a scanner any more;
- the module `:tools:dependency-usage` and the comparison in it are gone; the Kotlin
  lexer `KotlinText` is back where it was, in `:shared`'s test sources;
- `scripts/dependency-usage-known-used.txt`, `scripts/dependency-usage-allowlist.txt`
  and `scripts/dependency-usage-allowlist.ceiling` are gone;
- the `dependency-usage` job is gone from `.github/workflows/ci.yml`.

## Rationale

### Why an import is not a coordinate

A Maven coordinate does not determine the packages it provides:
`org.jetbrains.compose.runtime:runtime` is imported as `androidx.compose.runtime.*`,
and `io.insert-koin:koin-core` as `org.koin.core`. The scanner therefore matched
*packages*, and every artifact contributing a package root was credited with the
imports under it.

That is the flaw the review found, and it is not a detail:

- **The positive control did not prove what it said.** The eighth entry of the
  control was `org.jetbrains.compose.runtime:runtime | commonMain | 808 import
  statements in shared/src/commonMain import androidx.compose.runtime.*`. Those 808
  imports are real; what the entry claimed about them is not. It says the
  *coordinate* is used, and the evidence shows only that the *namespace*
  `androidx.compose.runtime` is imported. Several artifacts contribute that namespace
  — the JetBrains runtime, the AndroidX runtime, and whatever else the resolution
  brought in — so the count cannot say which of them the tree uses. A control that
  passes for the wrong reason is worse than no control: it turns the scan's blind
  spot into a green verdict.
- **The findings could be false in the other direction.** A dependency whose classes
  are reached through a namespace another artifact also provides is reported as
  unused, although the tree uses it. The ten allowlist entries were the hand-checked
  record of that: each one is a false positive that a person found, not the scan.
- **Nothing tested the attribution.** There was no test in which two artifacts
  contribute one package root and only one of them is used, so the central assumption
  was never under test. The positive control asserted the opposite of what it
  measured, and the allowlist recorded the failures found by hand rather than the ones
  the scanner would produce.

Fixing this is possible — resolve each import to the class it names and credit only
the artifacts that contain that class — but that is a third implementation of the
answer, written to serve a check the issue asked to have replaced.

### What was measured about the plugin

`com.autonomousapps.dependency-analysis` 3.21.0, applied to this toolchain (Kotlin
2.4.10, Gradle 9.9.1, AGP 9.5.1) on `:shared`, `:androidApp`, `:mcp-server` and
`:desktopApp`, measured and reverted:

- it needs a build-script patch in every JVM module, because its task reads
  `build/generated/src/main/kotlin` without declaring the task that writes it;
- its verdicts are self-contradictory on this tree: it reports
  `org.jetbrains.compose.runtime:runtime` as unused in `:shared`'s commonMain and asks
  for `androidx.compose.runtime:runtime` to be declared directly, in the same report,
  for the module that imports from the `androidx.compose.runtime` namespace in 815
  import statements (the control's own count was 808);
- it does not follow the aggregator relationship behind `kotlin-test-junit5` and
  `allure`, so it reports `kotlin.test.junit5` as unused where the tree is right to
  have no direct import;
- it costs 10 m 34 s on `:shared`, against ~12 s for the scanner on the same tree;
- its true positives are worth having: five of the ten allowlist entries, and four
  more in `:androidApp` that the scanner never reported.

Those are the plugin's measured limits. They are not an argument that the custom
scanner had none: the plugin's false positives and the scanner's false positives are
different measurements, and the scanner's were never counted at all.

### What was measured about the custom scanner

- its attribution is namespace-based, and namespace-based attribution does not
  guarantee a unique coordinate: several artifacts can contribute the same package
  root, and the scanner credited every one of them with the same imports;
- the positive control's evidence column counted imports per namespace, not per
  coordinate, so it could not have detected the flaw above;
- there was no test for the case that would have exposed it: two artifacts with one
  package root, one of them used;
- the ten allowlist entries were each hand-checked, and the comments in the file
  record what the scan could not see: a fully-qualified reference with no import
  statement, and a dependency reached only through another library's API.

So the scanner's own limits are known, and none of them was measured by a test. The
earlier claim — that the custom scanner answered the question "without false
positives" — was made from the plugin's failures, not from the scanner's own
evidence. It is withdrawn here: the scanner's false-positive rate was never measured,
and the ten allowlist entries are all that is known of it.

### Why nothing takes the gate's place

The issue's acceptance criterion was: adopt the plugin if it works on this module
matrix and materially replaces the custom implementation; otherwise delete the custom
implementation and do not create a new one. The plugin does not work well enough
here, and the custom implementation is not a candidate for a hardened version of
itself — its central assumption is the thing that is wrong.

What the project does instead, for now:

- unused dependencies are found by review, not by a gate: a change that adds a
  dependency is read for it;
- the version catalog is the single list of what the project declares, so a
  dependency that nothing uses is visible in the diff that added it;
- the plugin remains the candidate for automation, and the measurement above is the
  starting point for the next attempt. Its blind spots are documented, so the next
  attempt is a re-measurement, not a re-invention.

## Consequences

- The repository has no automated check for unused dependencies. The ten allowlisted
  findings are no longer tracked anywhere: those dependencies are still declared and
  still unused, and nothing says so. That is a known blind spot, and it is the price
  of the decision.
- The gate's cost is gone: the scheduled job, its Gradle cache and the minutes it
  spent resolving the build no longer exist.
- `2026-10-19-dependency-analysis-plugin-rejected.md` is superseded: its reason (the
  plugin could not see a KMP module) was measured false on 3.21.0, and the outcome is
  now the same for a better-supported reason.
- `2026-10-19-dependency-usage-known-used-fixture.md` is superseded: the fixture it
  mandates, and the scan it accepted, are gone.
- The Kotlin lexer `KotlinText` stays where it was — in `:shared`'s test sources — and
  ADR `2026-10-19-one-kotlin-lexer.md` is untouched by this change.

## Links

- #3353 — this issue.
- `docs/decisions/2026-10-19-one-kotlin-lexer.md` — one lexer, and where it lives.
- `docs/decisions/2026-12-03-the-static-gate-inventory-keeps-only-concrete-invariants.md`
  — the move out of the static PR lane, and the job this decision removes.
- <https://plugins.gradle.org/plugin/com.autonomousapps.dependency-analysis> — the
  plugin.
- <https://github.com/autonomousapps/dependency-analysis> — its documentation and its
  compatibility notes.
