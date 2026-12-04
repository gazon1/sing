---
title: "The dependency-analysis plugin is measured on this toolchain, and the custom scanner stays as the one implementation"
date: 2026-12-04
status: superseded
tags: ["tooling", "gradle", "kotlin-multiplatform", "dependencies", "gates"]
supersedes: 2026-10-19-dependency-analysis-plugin-rejected
superseded-by: 2026-12-04-the-dependency-usage-gate-resolves-through-the-gradle-api
issue: "#3353"
---

## Context

Issue #3353 asked two things: take the dependency-usage analysis out of the fast
static PR lane, and stop maintaining a custom Gradle-resolution/package-scanning
implementation unless measurements prove it is uniquely valuable.

The first half is done. #3350 (ADR `2026-12-03-the-static-gate-inventory-keeps-only-concrete-invariants.md`)
moved the gate out of the static lane: it has its own `dependency-usage` CI job that
runs on the schedule and on `workflow_dispatch`, with its own Gradle cache, and
the static lane no longer restores a Gradle cache for it.

The second half was still open, because the rejection of the obvious replacement
rested on a measurement from a plugin version that no longer exists.
`2026-10-19-dependency-analysis-plugin-rejected.md` rejected
`com.autonomousapps.dependency-analysis` 3.19.2 for one reason: it could not see a
Kotlin Multiplatform module, so it reported compose.material3, compose.runtime,
koin-core and kotlinx-serialization-json as unused — all four used in hundreds of
files. The plugin has moved on since (3.21.0), and that reason had to be measured
again rather than assumed.

## Idea

Apply the plugin to this repository's actual toolchain, run it on one KMP module and
on the Android and JVM modules, and compare what it reports with the custom gate's
allowlist and its positive control. Then decide, with the numbers in hand, whether
to adopt the plugin, keep the custom scanner, or drop the check.

## Decision

**The plugin is not adopted, and the custom scanner stays as the one implementation.**

The spike is the evidence.

### What was measured

Toolchain on 2026-12-04 (the tree has moved past the versions the issue names):
Kotlin 2.4.10, Gradle 9.9.1, AGP 9.5.1, Kover 0.9.11. Plugin:
`com.autonomousapps.dependency-analysis` 3.21.0, applied at the root with
`apply false` and to four representative modules, then reverted.

| Module | Kind | Result | Wall time |
|---|---|---|---|
| `:shared` | KMP — commonMain, jvmAndroidMain, jvmMain, androidMain | findings, build green | 10 m 34 s (it compiles the module) |
| `:androidApp` | AGP application | findings, build green | 1 m 34 s |
| `:mcp-server` | JVM | findings, build green **only after a build-script patch** | 56 s |
| `:desktopApp` | JVM + Compose Desktop | findings, build green **only after a build-script patch** | 53 s |

### Why it is not adopted

**1. It does not run on the JVM modules without a patch.** Gradle 9.9.1's validation
rejects the plugin's own task:

    Task ':mcp-server:explodeCodeSourceMain' uses this output of task
    ':mcp-server:generateInspectorHostBuildConfig' without declaring an explicit
    or implicit dependency.

The plugin reads `build/generated/src/main/kotlin` without declaring the task that
writes it. Every JVM module in this repository that has a generated-sources
directory needs an explicit `dependsOn` for the plugin's task — a build-script patch
per module, in the build, forever.

**2. The KMP blind spot is gone — and what replaced it is a different blind spot.**
Version 3.21.0 does see `commonMain`: compose.material3, koin-core and
kotlinx-serialization-json are no longer reported unused. They appear in the
plugin's "should be api" list, which it can only produce by seeing their types. The
2026-10-19 reason is factually stale.

The findings have systematic blind spots of their own:

- **One package, two coordinates.** It reports `libs.compose.runtime`
  (`org.jetbrains.compose.runtime:runtime`) as unused in `:shared`'s commonMain,
  and in the same report asks for `androidx.compose.runtime:runtime` to be declared
  directly. The tree imports `androidx.compose.runtime.*` 808 times in
  `shared/src/commonMain`; the imports are real, only the attribution is wrong.
  Its "transitive dependencies should be declared directly" list also contains
  `androidx.compose.runtime:runtime` and `androidx.compose.foundation:foundation`
  — coordinates it calls unused through `libs.*` in the same module. Two verdicts
  for one dependency.
- **Test source sets, and the aggregator relationship.** In `:shared`'s commonTest it
  reports `junit.jupiter` and `allure.kotlin.junit5` as unused; both are imported
  — 386 `org.junit.jupiter.api.*` and 110 `io.qameta.allure.*` import statements
  in `shared/src/commonTest`. It reports `kotlin.test.junit5` as unused too, and
  there the tree is right to have no direct import: the `kotlin.test.*` imports come
  from `libs.jvm.test` (`org.jetbrains.kotlin:kotlin-test`), and
  `kotlin-test-junit5` only adds `kotlin/test/junit5/**` plus a service
  registration. The plugin does not follow that relationship — `kotlin-test-junit`,
  `allure-java-commons` and `junit-platform-engine` are in its own transitive list.
- **The same shape in the Android module.** In `:androidApp`'s androidTest it
  reports `compose.foundation` unused (the tests import
  `androidx.compose.foundation.background/layout.Box`) and `compose.ui.test.junit4`
  unused (`createAndroidComposeRule`), while its "declare directly" list asks for
  `androidx.compose.foundation:foundation`.

**3. Its true positives are worth having, but they arrive with the false ones.**
True positives — no import anywhere in the tree's sources: in `:androidApp`,
`datastore.preferences` (only `res/xml` path strings mention it),
`play.app.update.ktx`, `espresso.core` and `compose.ui.tooling.preview`; in
`:shared`'s commonTest, `koin.test` and `kotest.assertions.core`. The plugin also
agrees with the custom gate on five of the ten allowlist entries
(`ktor-client-content-negotiation`, `ktor-client-json`, `ktor-client-logging`,
`openai-client`, `kermit-koin`).

A gate on its output would need an allowlist of dependencies that are demonstrably in
use — the trap the 2026-10-19 ADR named: a list of definitely-used libraries is
indistinguishable, to the next reader, from a list of genuinely dead ones.

**4. It is the more expensive of the two.** It reads bytecode, so it needs the
module compiled: 10 m 34 s on `:shared` and 1 m 34 s on `:androidApp`, on this
machine with a warm dependency cache. The custom scanner asks Gradle which files each
configuration resolved and reads the jars themselves, and takes ~12 s on the same
machine and tree. (The 113 s quoted in `.github/workflows/ci.yml` is what the custom
gate cost in the static lane with a cold Gradle home — a different measurement, in a
lane the check has already left.)

### Why the custom scanner stays

The custom scanner answers a different question correctly, and it is the only
implementation here that answers it without false positives:

- it asks Gradle which files each configuration resolved, so an answer is scoped to
  the source set that resolved the dependency — the plugin's verdicts are not;
- it reads the contents of each jar and aar to learn the package roots the artifact
  contributes, including the `linkdata/package_<fqcn>/` entries of a KMP metadata
  jar;
- it has a positive control (`scripts/dependency-usage-known-used.txt`: eight
  dependencies that must be seen as used) and a ratchet
  (`scripts/dependency-usage-allowlist.ceiling`).

The plugin does not clear that bar today. The fixture had seven entries and 3.21.0
sees all seven; the eighth entry, `org.jetbrains.compose.runtime:runtime`, was added
by this change precisely because the plugin reports it as unused in a source set that
imports it 808 times. A bar the current candidate passes is not a bar.

So there is one implementation, and it is the custom scanner. The plugin is not in
the build, and nothing in the repository depends on it.

## Rationale

The issue asked for the plugin to be adopted only if it works on the real module
matrix *and* materially replaces the custom implementation. The first half holds —
the plugin applies, runs and reports on Kotlin 2.4.10 / Gradle 9.9.1 / AGP 9.5.1,
for KMP, AGP and JVM modules. The second half does not: it needs a patch in every
JVM module, and its findings on this tree include dependencies the tree imports.

So the plugin is not adopted, and the custom scanner stays. What changed since
the #3350 ADR is only where the check runs: it is off the PR lane, in its own
scheduled job.

Deleting the custom scanner instead would have been the other reading of the issue,
and it was rejected on the measurements: the check has a positive control, a
ratchet, and a ten-entry allowlist of verified findings, and it costs ~12 s locally
and 113 s on the nightly lane's cold cache. The acceptance criterion "if neither the
plugin nor the custom scanner provides reliable value at acceptable cost, the check
is removed" does not fire — the custom scanner does provide reliable value, and the
plugin proves it is not uniquely valuable.

The 2026-10-19 fixture ADR
(`2026-10-19-dependency-usage-known-used-fixture.md`) predicted that the plugin
"would have failed it immediately". For 3.19.2 that was right; for 3.21.0 it is
false, because the KMP blindness it was measured against is fixed. The fixture grew
an eighth entry instead, so the prediction holds against the current release.

## Consequences

- The static PR lane does not start Gradle for this check and does not restore a
  Gradle cache for it. The stale 540 s budget for the gate — and the test that
  policed it — went with the gate's exit from the static lane.
- The build carries no dependency-analysis plugin. The spike was applied, measured
  and reverted; the tree is unchanged by it.
- `2026-10-19-dependency-analysis-plugin-rejected.md` is superseded: its reason
  was measured false. The outcome stands, for a better-supported reason.
- The positive control now has eight entries and a measured failure behind it: the
  eighth is the coordinate the current plugin release calls unused in a source set
  that imports it 808 times.
- If the plugin's test-source-set and coordinate-attribution blind spots turn out to
  be configurable, the question becomes worth asking again — the answer to measure
  first would be *what the plugin sees in a test source set*, not *which gate to
  wire it into*.

## Links

- #3353 — this issue.
- `docs/decisions/2026-12-03-the-static-gate-inventory-keeps-only-concrete-invariants.md`
  — #3350: the move out of the static PR lane.
- `docs/decisions/2026-10-19-dependency-analysis-plugin-rejected.md` — superseded.
- `docs/decisions/2026-10-19-dependency-usage-known-used-fixture.md` — the
  positive control.
- `scripts/check-dependency-usage.py` — the gate that stays.
- `scripts/dependency-usage-allowlist.txt`, `scripts/dependency-usage-allowlist.ceiling`
  — the ratchet.
- `scripts/dependency-usage-known-used.txt` — the positive control.
- `.github/workflows/ci.yml` — the `dependency-usage` job (schedule and
  `workflow_dispatch`).
- <https://plugins.gradle.org/plugin/com.autonomousapps.dependency-analysis> — the
  plugin.
