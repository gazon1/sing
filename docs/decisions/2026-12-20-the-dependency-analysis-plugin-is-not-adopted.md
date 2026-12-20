---
title: "The dependency-analysis plugin is not adopted: its advice is not safe on this tree"
date: 2026-12-20
status: accepted
tags: ["tooling", "gradle", "kotlin-multiplatform", "dependencies", "spike"]
issue: "#3725"
---

# The dependency-analysis plugin is not adopted: its advice is not safe on this tree

## Context

Issue #3725 asked for a bounded compatibility spike: can the maintained
`autonomousapps/dependency-analysis-gradle-plugin` take over any of the
*Gradle dependency hygiene* checks, without touching the package graph, without
duplicating the inventory, and without introducing unsupported KMP behaviour?

The subject is narrow on purpose. `scripts/package-dependency-graph.py` keeps
three projections apart:

1. the Kotlin package/import graph and package ownership;
2. the declared Gradle **project** dependencies — the module graph;
3. the source-root and module inventory with its platform constraints.

The plugin knows about none of them. It reads a resolved classpath and compiled
bytecode and reports *external library* coordinates: unused declarations,
declarations on the wrong configuration, and used transitives that should be
declared directly. It cannot see a package, and it cannot see which module owns
one. So the question was never "does it replace the package graph" — the issue
already said it does not — but "does it give anything usable for the dependency
side, on this tree's toolchain, at an acceptable cost".

The toolchain it had to work on: Kotlin 2.5.0, Gradle 9.9.4, AGP 9.4.1, KMP
modules built with `com.android.kotlin.multiplatform.library`, Configuration
Cache on with `problems=fail`.

Two earlier records had already touched this plugin:
`2026-10-19-dependency-analysis-plugin-rejected.md` (measured on an older
toolchain, later superseded) and
`2026-12-04-the-dependency-usage-gate-is-removed.md`, which removed the
repository's own dependency-usage scanner because neither it nor the plugin
answered the question without false findings.

## Idea

Apply the plugin to the representative module matrix — `:shared`, `:mvi`,
`:core-base`, `:core-domain`, `:core-database`, `:androidApp`, `:desktopApp` and
the conditional `:pro` — run `projectHealth` on each, classify every finding
against the tree, measure the cost, and decide.

## Decision

**No-go. The plugin is not added to the build, and no check migrates to it.**

- The tree carries no `com.autonomousapps.dependency-analysis` dependency: no
  plugin id in `settings.gradle.kts`, no id in any module, no version anywhere;
- no `buildHealth` JSON or text report enters the gate surface;
- `scripts/package-dependency-graph.py` keeps all three projections, and the
  package graph keeps its own test;
- unused dependencies remain a review obligation. The repository does not
  detect them automatically — the same position
  `2026-12-04-the-dependency-usage-gate-is-removed.md` took, for the same reason.

The measurements are in
`docs/architecture/dependency-analysis-plugin-spike.md`, and the sample reports
the decision is based on are in
`build-investigation/dependency-analysis-spike/`.

## Rationale

### The toolchain support is not established, and the plugin says so itself

The plugin's compatibility page states: built with Gradle 9.0.0, minimum
Gradle 8.11, "tested with Kotlin 2.2.x", and "only known to work with versions
of AGP between 8.10.0 and 9.3.1". This tree runs AGP 9.4.1 and Kotlin 2.5.0.
The plugin prints the AGP half of that on **every** run:

```
> Configure project :
The Dependency Analysis plugin is only known to work with versions of AGP between 8.10.0 and 9.3.1. You are using 9.4.1. Proceed at your own risk.
```

That is a warning the build would carry forever, on a toolchain this
repository chose deliberately and keeps moving.

### It does not run on this tree's modules without editing build files

`:desktopApp` and `:shared` both fail **before** the analysis can produce a
report, because the plugin's tasks read directories this repository's own code
generation writes without declaring the dependency:

- `:desktopApp:explodeCodeSourceMain` reads `desktopApp/build/generated/src/main/kotlin`,
  the output of `:desktopApp:generateDesktopInspectorHostBuildConfig`;
- `:shared:findKmpSources` reads `shared/build/generated/pkl/appConfig/types/kotlin`
  and `shared/build/generated/pkl/appConfig/values`, the outputs of
  `:shared:generateAppConfig` and `:shared:generateAppConfigValues`.

Gradle's own task-input validation fails both. The fix is a `dependsOn` patch
per module — a build file edited to teach a third-party plugin about code
generation it does not own. That is the shape of maintenance the repository
does not want on the main module, and it is not a one-time cost: every new
generator is another patch.

`:pro` cannot be analyzed at all, and the reason is worth separating from the
plugin's: the analysis has to build `:pro`'s android-test variant, and that
variant's AAR metadata check fails on this tree — `:pro` compiles against
android-37.0 while `:shared`'s Compose 1.13.0 requires 37.1. The control run
settles it: **without the plugin**, `./gw :pro:checkDebugAndroidTestAarMetadata
-PwithPro=true` fails with the same seven AAR metadata issues. The plugin is
not the cause; it is the first thing that asks `:pro` to build that variant.

### A third of its "unused" verdicts are false on this tree

Every claim was checked against the tree before it was classified. Across the
six modules that produced a report, the plugin made 35 "unused" claims — 25 in
`:shared`, 7 in `:androidApp`, 2 in `:mvi`, 1 in `:core-domain`, none in
`:core-base` or `:core-database`. **Fifteen are false.**

| Claim | Verdict |
|---|---|
| `:mvi` — `androidx.lifecycle.viewmodel` unused | false — `MviViewModel.kt` imports `androidx.lifecycle.ViewModel` |
| `:mvi` — `junit.jupiter` unused | false — used only through `@Tag` |
| `:core-domain` — `junit.jupiter` unused | false — used only through `@Tag` |
| `:androidApp` — `compose.foundation` unused | false — used in `androidTest` |
| `:androidApp` — `compose.ui.test.junit4` unused | false — used in `androidTest` |
| `:androidApp` — `junit.jupiter` unused | false — `Assertions`, `@Tag`, `@Test` |
| `:shared` — `compose.runtime` unused | false — `androidx.compose.runtime.*` is imported throughout `commonMain` |
| `:shared` — `androidx.lifecycle.runtime.compose` unused | false — `androidx.lifecycle.compose.collectAsStateWithLifecycle` is imported |
| `:shared` — `androidx.lifecycle.viewmodel.navigation3` unused | false — imported in `commonMain` |
| `:shared` — `compose.material3.adaptive.navigation.suite` unused | false — used from `androidMain`; removing the `commonMain` declaration would break it |
| `:shared` — `kotlin.test.junit5` unused | false — it is the JUnit Platform engine, found by the service loader |
| `:shared` — `allure.kotlin.junit5` unused | false — same class: a runtime extension |
| `:shared` — `desktop-jvm-linux-x64`, `hot-reload-runtime-api` unused | false — native and runtime artifacts with nothing to import |
| `:androidApp` — `espresso.core`, `koin.test`, `datastore.preferences`, `ui.tooling.preview` unused | true |

Four causes, all structural rather than incidental:

- **Annotation-only usage is invisible to it.** A `@Tag` or `@Test` reference
  lives in a class file's annotation attribute, not in a call site, and the
  plugin does not count it. A repository that tags its tests gets three
  "unused" claims about the library it tags them with — in four modules.
- **Runtime and service-loaded usage is invisible to it.** The JUnit Platform
  engine, the Allure extension, the Compose hot-reload runtime API and the
  desktop native artifact are all used without an import site.
- **A package is not a coordinate.** Compose Multiplatform's artifacts and the
  JetBrains AndroidX re-publications delegate to their AndroidX counterparts
  on the Android target. The plugin credits the usage to the
  transitively-resolved AndroidX coordinate and reports the *declared*
  multiplatform artifact as unused — and then advises declaring the AndroidX
  coordinate directly. The plugin has no notion of the source set a coordinate
  has to serve, so it cannot see that the two coordinate families are not
  interchangeable for a `commonMain` that compiles for the JVM target as well
  as the Android one. That advice collapses exactly the KMP source-set
  semantics this repository's invariants protect.
- **A source set is not a module.** A dependency declared in `commonMain` and
  used from `androidMain` is reported unused *in `commonMain`*, and applying
  that advice removes the declaration the Android target needs.

The remaining advice — `implementation` → `api` on the modules whose public
contracts expose those types, and "declare the transitive you use" — is
**true** on this tree, and the plugin is source-set aware where it matters (the
Kermit finding in `:core-database` is scoped to `jvmMain`, not `commonMain`).
That is real value. It is also the value of a report a person reads, and it is
worth less than the cost of the false claims next to it.

### It cannot replace the declared Gradle projection — and it would change it

The declared projection the repository owns
(`build-investigation/dependency-graph/gradle-project-dependencies.tsv`) is about
**project-to-project** edges: which module depends on which, in which
configuration, declared where. The plugin is about **external coordinates**.
The two barely touch: adopting the plugin would leave the projection exactly
where it is and add a second, separate inventory of library coordinates.

In the one place where the plugin does reach the module graph, it reaches it in
the wrong direction. `:androidApp`'s report asks for
`debugImplementation(project(":core-domain"))` and
`androidTestImplementation(project(":core-domain"))` — new project edges. The
tree does not depend on `:core-domain` directly on purpose; `:androidApp`
reaches the database through `:core-database`'s seam, and the module graph was
kept as it is by `2026-12-14-the-module-graph-stays-as-it-is.md`. The plugin
sees class references; it cannot see that the missing edge is the decision.
Accepting its advice would rewrite the projection this issue says must not
change.

### The cost is a build-time dependency on an unsupported combination

Five modules took 22 m 16 s on a loaded host, with a per-module task graph of
about sixty tasks: bytecode and source exploding, KMP source graph discovery,
ABI analysis, service-loader and native-lib scans, duplication discovery,
usage computation, advice filtering and report generation. The plugin also
compiles and analyses the modules' **test** source sets — work no current check
does. Add the per-module `dependsOn` patches, and the plugin's own AGP warning,
and the price is a permanent build-time dependency on a plugin that does not
support this tree's AGP.

The **configuration cache** is not the problem, and it is worth saying so, so
that the next attempt does not look for the wrong cause: a cold
`:mvi:projectHealth` took 4 m 36 s and stored a configuration-cache entry; the
second run took 9 s with everything up to date; the third reused the entry and
took 1 s. The cache was fine. What fails the build is Gradle's task-input
validation, which no cache flag turns off.

### What a gate built on this output would be

The unused-dependency claims are the ones a gate would be built on, and they
are the ones that are wrong. A gate on them would fail the build on
`junit-jupiter` — a dependency three modules declare for `@Tag` — and its
allowlist would fill with entries a reader could not tell apart from genuinely
dead declarations. `2026-10-06-a-gate-that-lies-is-worse-than-no-gate.md` is
the rule that forbids that, and it is the reason this is a no-go rather than a
"use it for the true positives only" decision: there is no shape of this
output that can be gated without the false claims in it.

## Consequences

- **No plugin dependency is added.** `settings.gradle.kts`, the root build
  script and every module keep exactly the plugin ids they had; the spike's
  changes are reverted, and the tree builds as before.
- **The package graph is untouched and stays independently tested.**
  `scripts/package-dependency-graph.py` keeps all three projections, the
  checked-in inventory in `build-investigation/dependency-graph/` keeps its
  `--check` gate, and `scripts/tests/test_package_dependency_graph.py` keeps
  testing the package graph on its own.
- **Unused dependencies stay unmeasured.** This is the honest cost of the
  decision, and it is the same cost `2026-12-04-the-dependency-usage-gate-is-removed.md`
  accepted: the repository detects no unused dependency automatically. A
  dependency that nothing uses is visible in the diff that added it, and
  nothing more.
- **The evidence is kept, not the plugin.** The compatibility matrix, the
  per-module findings, the false-positive classification and the sample
  reports are in `docs/architecture/dependency-analysis-plugin-spike.md` and
  `build-investigation/dependency-analysis-spike/`. A later attempt starts
  from a re-measurement, not from a re-invention.
- **Two questions stay open, and they are not this issue's to close.** The
  Kotlin/Gradle/AGP support range is tracked by #3694/#3695, and the plugin's
  own AGP range is the plugin's business. If the plugin ships AGP 9.4.x
  support, the AGP row of the matrix changes and the spike is re-measured;
  the false-positive rows would not change, because they are the plugin's
  analysis model rather than its version.

## Links

- `docs/architecture/dependency-analysis-plugin-spike.md` — the measurement.
- `build-investigation/dependency-analysis-spike/` — the sample reports.
- `scripts/package-dependency-graph.py` — the inventory that stays.
- `build-investigation/dependency-graph/gradle-project-dependencies.tsv` — the
  declared Gradle projection that stays.
- `docs/decisions/2026-12-14-the-module-graph-stays-as-it-is.md` — the module
  graph the plugin's advice would have changed.
- `docs/decisions/2026-12-04-the-dependency-usage-gate-is-removed.md` — the
  earlier measurement of the same plugin, and the decision that left unused
  dependencies to review.
- `docs/decisions/2026-10-06-a-gate-that-lies-is-worse-than-no-gate.md` — the
  rule a gate on this output would break.
- <https://github.com/autonomousapps/dependency-analysis-gradle-plugin> — the
  plugin, its releases and its compatibility notes.
- #3725 — this issue; #3722 — the epic.
