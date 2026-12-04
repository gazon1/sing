---
title: "The dependency-usage gate resolves through the Gradle API, and the comparison moves into a Gradle module"
date: 2026-12-04
status: accepted
tags: ["tooling", "gradle", "kotlin-multiplatform", "dependencies", "gates"]
supersedes: 2026-12-04-the-dependency-analysis-plugin-is-measured-and-the-custom-scanner-stays
issue: "#3353"
---

## Context

The dependency-analysis plugin is measured on this toolchain and rejected
(ADR `2026-12-04-the-dependency-analysis-plugin-is-measured-and-the-custom-scanner-stays.md`).
That left the other half of the issue's question open, because the gate that
stays was itself two hand-written pieces:

1. a Gradle task, `:shared:printResolvedArtifacts`, that resolved the four
   source sets of `:shared` and printed
   `sourceSet<TAB>group:artifact<TAB>file` on stdout;
2. a Python script, `scripts/check-dependency-usage.py`, that ran that task in
   a subprocess, read the printed lines, opened every jar and aar to learn the
   package roots the artifact contributes, scanned the tree's own Kotlin sources
   for imports and for qualified references, compared the two, and applied the
   allowlist, the ceiling and the positive control.

The resolution was already the Dependency Resolution API — but reached through a
task that printed to stdout and a script that scraped the output back. The
comparison was Python, in a repository whose own rule is that a question about
Kotlin source has one Kotlin answer (ADR `2026-10-19-one-kotlin-lexer.md`).

The issue asked for either the plugin or the Gradle Dependency Resolution API.
The plugin is measured and rejected, so the API route is the one that is open —
and the question it raises is what the API replaces.

## Idea

Let the build resolve, and let the comparison be a Gradle task as well: the
resolution stays where the configurations are, and the comparison lives in a
module of its own that the build runs. The gate then has no hand-written script
in it, and the numbers it reports come from the build's own resolution state
rather than from a task's stdout.

## Decision

**The gate is two Gradle tasks, and the Python scanner is deleted.**

- `:shared:exportDependencyUsageResolution` resolves the four source sets with
  the Dependency Resolution API — an `ArtifactView` over the
  `…ResolvableDependenciesMetadata` configurations, lenient, because a KMP
  source set's own `Implementation` configuration cannot be resolved — and
  writes what it resolved to `build/diagnostics/dependency-usage/resolved.tsv`.
- `:tools:dependency-usage:verifyDependencyUsage` runs the comparison over
  that manifest and fails the build on a finding.

The comparison is Kotlin, in a new module `:tools:dependency-usage`, and it is
the analysis the Python did: the package roots an artifact contributes (read
from the archives, including the `linkdata/package_<fqcn>/` entries of a KMP
metadata jar), the imports of each source set, the qualified references
anywhere in the tree, and the difference between them and the declared set. The
allowlist, the ceiling and the positive control apply as they did, and the gate
reports the same eight findings on the same tree.

Three decisions live inside that.

**The resolution stays in `:shared`.** Gradle 9.9.1 refuses to resolve
another project's configuration from a foreign task — *"Resolution of the
configuration ':shared:commonMainResolvableDependenciesMetadata' was attempted
without an exclusive lock"* — so a task in the tool module cannot resolve
`:shared`'s configurations. The task that resolves is therefore the module
that owns them, and the manifest is the boundary between the two.

**The declared set stays catalog-based.** Measured on this tree: the Dependency
Resolution API's own dependency set is a superset of what the version catalog
declares — 124 coordinates against 108 — and the sixteen extras are build
tooling the Kotlin plugin adds by itself (`kotlin-stdlib`,
`kotlin-reflect`, the compiler plugins, `androidx.compose.compiler`,
`androidx.sqlite:sqlite-bundled-jvm`, `lint-gradle`, koin's compiler plugin,
the Compose Desktop and hot-reload artifacts). Not one coordinate the catalog
declares is missing from the API's set. Those sixteen are nobody's declaration,
and a gate that reported `kotlin-stdlib` as an unused dependency would be
reporting the build's own machinery. So "declared" stays what the catalog says
plus the `libs.` references of the four build scripts.

**The data files do not move.** `scripts/dependency-usage-allowlist.txt`, its
`.ceiling` and `scripts/dependency-usage-known-used.txt` stay where they are.
Their contents are the ratchet and the positive control, and their paths are
named by ADR `2026-10-19-dependency-usage-known-used-fixture.md`.

One thing moves: the Kotlin lexer. `KotlinText` goes to
`:tools:dependency-usage` and becomes public, because the gate strips the
comments of the sources it reads — prose that names a package is not a use of
it — and ADR `2026-10-19-one-kotlin-lexer.md` forbids a second
implementation of that walk. `:shared`'s architecture tests reach the lexer
from there; the Python lexer `scripts/src/scanners/source_text.py` stays, because
three other gates read Kotlin with it.

## Rationale

The issue's second half asked for the analysis to stop being a hand-written
implementation unless it is uniquely valuable. It is not: the resolution is
Gradle's, and Gradle will keep answering it better than a script that scrapes a
task's stdout — the stdout being the fragile part, since a task that prints is a
task whose output a caller has to parse.

Keeping the Python would have been the smaller change, and it was not taken for
two reasons. The first is the ask itself: the point is that the gate stops
being a script that shells out to the build. The second is that the comparison
is a question about Kotlin source, and the repository has one answer to such a
question in Kotlin and one in Python, held together by a shared fixture table.
A second copy of the comparison would have put a third answer on the tree.

The module is a module, and not a source set of `:shared`, because the
comparison is a tool: it reads the tree, it is not published, and `:shared`
must not carry it into the app artifact. The lexer's move is the price of that
choice — one public class in one place, reached by the tests that used to own
it.

The measurement that shaped the declared set is the reason the gate keeps its
allowlist at all. The API's dependency set includes the build's own machinery,
so "what the build depends on" and "what the project declares" are two
questions, and only the second one is the gate's business.

## Consequences

- `scripts/check-dependency-usage.py`, its unit test and
  `:shared:printResolvedArtifacts` are gone. The gate is
  `:tools:dependency-usage:verifyDependencyUsage`, and the nightly job runs
  it.
- The gate is a Gradle run now: it resolves the four source sets of `:shared`
  and reads the archives. It is still out of the static PR lane (ADR
  `2026-12-03-the-static-gate-inventory-keeps-only-concrete-invariants.md`),
  and it is still a scheduled job with a Gradle cache of its own.
- The allowlist, the ceiling and the positive control are unchanged, and the
  gate reports the same eight findings. The blind-spot check that turns "the
  scan cannot see a dependency the project uses" into a failed measurement
  survives the move: it is the reason the findings are trustworthy, and it is
  in the new module.
- `:shared`'s test source set depends on `:tools:dependency-usage` for the
  lexer, and the module has its own suite in the `fast` profile. The easement
  grant lands on the `shared` rule and not on the `tests` rule: easement gives
  a file to the `tests` component when its name ends in `Test.kt`, and the file
  that reaches the lexer is a helper (`TestTagsCatalog.kt`), not a test.
- The tool module is out of the coverage denominator, like the other tool
  modules: it is not application code.
- The API route was measured before it was adopted, and the numbers are in this
  ADR: the declared-set drift (124 against 108, sixteen build-tooling extras)
  and the cross-project resolution refusal.

## Links

- #3353 — this issue.
- `docs/decisions/2026-12-04-the-dependency-analysis-plugin-is-measured-and-the-custom-scanner-stays.md`
  — superseded: the plugin measurement stands, and the gate it described as
  "custom" is now a Gradle task.
- `docs/decisions/2026-10-19-dependency-analysis-plugin-rejected.md` — the
  plugin, rejected.
- `docs/decisions/2026-10-19-one-kotlin-lexer.md` — one lexer, and where it
  lives.
- `docs/decisions/2026-10-19-dependency-usage-known-used-fixture.md` — the
  positive control.
- `scripts/dependency-usage-allowlist.txt`, `scripts/dependency-usage-allowlist.ceiling`
  — the ratchet.
- `scripts/dependency-usage-known-used.txt` — the positive control.
- `tools/dependency-usage/` — the module that holds the comparison and the
  lexer.
- `.github/workflows/ci.yml` — the `dependency-usage` job (schedule and
  `workflow_dispatch`).
