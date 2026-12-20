# The dependency-analysis Gradle plugin spike

> **Reference, not a procedure.** This is what was measured, on which toolchain,
> and what the measurement did and did not show. It goes stale whenever the
> versions move, so a version bump updates this file in the same commit.
>
> Issue #3725. The decision this document records is in
> `docs/decisions/2026-12-20-the-dependency-analysis-plugin-is-not-adopted.md`.

## The decision

**No-go.** The plugin is not added to the build, and no dependency-hygiene check
migrates to it.

The plugin is `com.autonomousapps.dependency-analysis`, release **3.21.0**
(2026-11-27), Apache-2.0. It was applied to the representative module matrix,
run, and reverted. The tree carries no plugin dependency and no `buildHealth`
parsing.

## The compatibility matrix

Every row is either a published claim of the plugin or a measurement on this
tree. The tree's own numbers are the ones this repository runs: Kotlin 2.5.0,
Gradle 9.9.4, AGP 9.4.1, Kover 0.9.11, Configuration Cache on with
`problems=fail`.

| Dimension | This repository | The plugin's own evidence | Verdict |
|---|---|---|---|
| Release | — | 3.21.0, 2026-11-27; five releases in November 2026; repository pushed 2026-12-18 | maintained |
| License | Apache-2.0 build | Apache-2.0 | compatible |
| Gradle | 9.9.4 | "built with Gradle 9.0.0", "minimum required version of Gradle is 8.11" | supported |
| AGP | 9.4.1 | "only known to work with versions of AGP between 8.10.0 and 9.3.1" — and it says so **at configuration time**: *"You are using 9.4.1. Proceed at your own risk."* | **not established** |
| Kotlin | 2.5.0 | "tested with Kotlin 2.2.x" | **not established** |
| KMP | `com.android.kotlin.multiplatform.library` + `jvm()` + `android {}` | "KMP modules for `jvm` and `androidLibrary` targets" | the plugin's supported shape, and it did analyze `androidMain`, `jvmMain`, `jvmTest` and `androidTest` |
| Configuration Cache | on, `problems=fail` | the compatibility page says nothing about it; the plugin's own test kit turns it on | **measured**: a configuration-cache entry was stored on every run and no configuration-cache problem was reported — the cache survived the plugin, the *tasks* did not (below) |
| Task-input validation | Gradle's own validation, failing the build | — | **measured**: two modules fail the build before the analysis can finish |

Two rows are not established by the plugin's own documentation, and the plugin
prints the AGP one on every run:

```
> Configure project :
The Dependency Analysis plugin is only known to work with versions of AGP between 8.10.0 and 9.3.1. You are using 9.4.1. Proceed at your own risk.
```

## What was run

The plugin was applied to the root project and to the representative modules,
by id only (no version in a module — the version is declared once, in
`settings.gradle.kts`), and the per-module `projectHealth` task was run:

```
./gw :mvi:projectHealth
./gw :core-base:projectHealth :core-domain:projectHealth :core-database:projectHealth \
      :desktopApp:projectHealth :androidApp:projectHealth --continue -Pcoverage.enabled=false
./gw :shared:projectHealth -Pcoverage.enabled=false
./gw :pro:projectHealth -PwithPro=true -Pcoverage.enabled=false
```

The reports are written by the plugin itself to
`<module>/build/reports/dependency-analysis/project-health-report.txt`. The
copies that this decision is based on are in
`build-investigation/dependency-analysis-spike/`.

The host was running other Gradle builds throughout, so the timings below are
upper bounds.

| Run | Wall time | Result |
|---|---|---|
| `:mvi:projectHealth` | 4 m 36 s | report produced |
| five modules above | 22 m 16 s (436 tasks) | report produced for `:core-base`, `:core-domain`, `:core-database`, `:androidApp`; **`:desktopApp` failed** in a task |
| `:shared:projectHealth` | 23 s | **failed in a task** (`:shared:findKmpSources`) |
| `:shared:projectHealth` (with the patch) | 10 m 06 s (181 tasks) | report produced |
| `:pro:projectHealth -PwithPro=true` | 1 m 07 s | **failed in a task** (`:pro:checkDebugAndroidTestAarMetadata`) — the failure is **not** the plugin's; the same task fails without it |

The configuration cache itself was never the problem:

| `:mvi:projectHealth` | Result |
|---|---|
| first run | 4 m 36 s — 56 tasks, configuration-cache entry stored |
| second run, everything up to date | 9 s — 56 tasks, 2 executed, 54 up to date |
| third run | 1 s — **configuration cache entry reused** |

So the plugin is compatible with the configuration cache as far as this tree
is concerned. What breaks the build is Gradle's *task-input validation*, which
is a different thing and is not negotiable by a cache flag.

## What the plugin reported, module by module

Every line below was checked against the tree before it was classified. The
classification is what makes the finding a measurement and not a quote.

### `:mvi` — a KMP module with `jvm()` and `android {}`

```
Unused dependencies which should be removed:
  commonMain.dependencies {
    api(libs.androidx.lifecycle.viewmodel)
  }
  commonTest.dependencies {
    implementation(libs.junit.jupiter)
  }

These transitive dependencies should be declared directly:
  androidMain.dependencies {
    runtimeOnly(libs.kotlinx.coroutines.android)
  }
  commonMain.dependencies {
    api("androidx.lifecycle:lifecycle-viewmodel:2.11.0")
  }
```

| Advice | Verdict | Evidence |
|---|---|---|
| `androidx.lifecycle.viewmodel` unused | **false positive** | `mvi/src/commonMain/kotlin/com/singularity/todo/core/ui/MviViewModel.kt:3` imports `androidx.lifecycle.ViewModel`; the class extends it. The declared artifact is the multiplatform one (`org.jetbrains.androidx.lifecycle:lifecycle-viewmodel`), and the plugin credits the *AndroidX* coordinate instead — so its verdict depends on which target's classpath it read, and it does not say which |
| `junit.jupiter` unused | **false positive** | `mvi/src/commonTest/.../EventBusTest.kt:11` imports `org.junit.jupiter.api.Tag` — the dependency is used **only** through the annotation |
| declare `androidx.lifecycle:lifecycle-viewmodel:2.11.0` directly | **wrong coordinate** | the declared artifact is `org.jetbrains.androidx.lifecycle:lifecycle-viewmodel:2.11.0` (`gradle/libs.versions.toml:235`); the advice names the *AndroidX* coordinate for the same package |

### `:core-base` — the platform facts and the ports

```
Existing dependencies which should be modified to be as indicated:
  commonMain.dependencies {
    api(libs.kotlinx.coroutines.core) (was commonMainImplementation)
    api(libs.kotlinx.datetime) (was commonMainImplementation)
  }
```

| Advice | Verdict | Evidence |
|---|---|---|
| `kotlinx.coroutines.core` → `api` | **plausible, true** | `core-base/src/commonMain/.../Clock.kt` returns `Flow` in its public signatures |
| `kotlinx.datetime` → `api` | **plausible, true** | `Clock.localTimeAt(..., zone: TimeZone)` and `TimeZoneProvider` expose `kotlinx.datetime` types |

No unused-dependency claim, no false positive: the smallest module gives the
cleanest advice the plugin has on this tree.

### `:core-domain` — the neutral contracts

```
Unused dependencies which should be removed:
  commonTest.dependencies {
    implementation(libs.junit.jupiter)
  }

These transitive dependencies should be declared directly:
  commonMain.dependencies {
    api("org.jetbrains.kotlinx:kotlinx-serialization-core:1.13.0")
  }

Existing dependencies which should be modified to be as indicated:
  commonMain.dependencies {
    api(libs.kotlinx.collections.immutable) (was commonMainImplementation)
    api(libs.kotlinx.datetime) (was commonMainImplementation)
    api(libs.kotlinx.serialization.json) (was commonMainImplementation)
  }
```

| Advice | Verdict | Evidence |
|---|---|---|
| `junit.jupiter` unused | **false positive** | `core-domain/src/commonTest/.../DiacriticFoldTest.kt:3` imports `org.junit.jupiter.api.Tag` — annotation-only usage again |
| `kotlinx-serialization-core` declared directly | **plausible, true** | used from `commonMain` |
| three `implementation` → `api` | **plausible, true** | the module's public contracts expose these types |

### `:core-database` — Room, KSP, the schema, the migrations

```
These transitive dependencies should be declared directly:
  commonMain.dependencies {
    implementation("androidx.room3:room3-common:3.0.3")
    api(libs.kotlinx.coroutines.core)
    api("org.jetbrains.kotlinx:kotlinx-serialization-core:1.13.0")
  }
  jvmMain.dependencies {
    implementation("co.touchlab:kermit-core:2.2.1")
  }

Existing dependencies which should be modified to be as indicated:
  commonMain.dependencies {
    api(libs.androidx.sqlite) (was commonMainImplementation)
    api(libs.kotlinx.datetime) (was commonMainImplementation)
  }
```

| Advice | Verdict | Evidence |
|---|---|---|
| `kermit-core` declared directly in `jvmMain` | **plausible, true** | `core-database/src/jvmMain/.../StaleDbCleaner.kt:5` imports `co.touchlab.kermit.Logger` |
| `androidx.sqlite` → `api` | **plausible, true** | `core-database/src/androidMain/.../SqlDriverFactory.android.kt` exposes the SQLite driver in its contract |
| the rest | **plausible, true** | used from `commonMain` |

Note that the advice is *source-set aware* here: the Kermit finding is scoped to
`jvmMain`, not to `commonMain`. That is the plugin's strongest behaviour on
this tree, and it is worth saying so.

### `:androidApp` — the Android application

```
Unused dependencies which should be removed:
  androidTestImplementation(libs.androidx.espresso.core)
  androidTestImplementation(libs.compose.foundation)
  androidTestImplementation(libs.compose.ui.test.junit4)
  androidTestImplementation(libs.koin.test)
  implementation(libs.androidx.datastore.preferences)
  implementation(libs.compose.ui.tooling.preview)
  testImplementation(libs.junit.jupiter)
```

Seven "unused" claims, checked one by one against the tree:

| Claim | Verdict | Evidence |
|---|---|---|
| `androidx.espresso.core` | **true positive** | no `espresso` reference anywhere in `androidApp/src` |
| `koin.test` | **true positive** | declared at `androidApp/build.gradle.kts:99`, referenced nowhere |
| `androidx.datastore.preferences` | **true positive** | the tree uses `androidx.datastore.preferences.core` (`DeviceUserSettings.kt:4`), a different artifact; the plugin says so in the same report |
| `compose.ui.tooling.preview` | **true positive** | no `@Preview` and no `tooling.preview` reference in `androidApp/src` |
| `compose.foundation` | **false positive** | `androidApp/src/androidTest/.../NotificationPermissionRequesterComposeTest.kt:9` imports `androidx.compose.foundation.text.BasicText` |
| `compose.ui.test.junit4` | **false positive** | `androidApp/src/androidTest/.../IconPickerCustomInputTest.kt:5` imports `androidx.compose.ui.test.junit4.createAndroidComposeRule` |
| `junit.jupiter` | **false positive** | `androidApp/src/test/.../ActivityPlayUpdateHostTest.kt:11-13` imports `org.junit.jupiter.api.Assertions`, `Tag` and `Test` |

Three of seven are false. The two Compose ones have the same shape as the
`:mvi` lifecycle finding: the import names the **AndroidX** package, the
declaration is the **JetBrains Compose Multiplatform** artifact, and the
plugin credits the usage to the transitively-resolved AndroidX coordinate and
reports the declared one as unused. The same report then says the AndroidX
coordinate should be declared directly — advice that, if applied to a
multiplatform module, replaces a multiplatform artifact with an Android-only
one.

### `:desktopApp` — the JVM desktop shell

The analysis **did not finish**. The plugin's task reads a directory this
repository's own code generation writes, without declaring the dependency:

```
A problem was found with the configuration of task ':desktopApp:explodeCodeSourceMain' (type 'JvmCodeSourceExploderTask').
Property has implicit dependency
  Gradle detected a problem with the following location: '.../desktopApp/build/generated/src/main/kotlin'
    Task ':desktopApp:explodeCodeSourceMain' uses this output of task ':desktopApp:generateDesktopInspectorHostBuildConfig'
    without declaring an explicit or implicit dependency.
```

### `:shared` — the application module

The same defect, in the KMP shape, with two directories:

```
A problem was found with the configuration of task ':shared:findKmpSources' (type 'FindKmpSourcesTask').
Property has implicit dependency
  ... '.../shared/build/generated/pkl/appConfig/types/kotlin'
    Task ':shared:findKmpSources' uses this output of task ':shared:generateAppConfig' without declaring ...
Property has implicit dependency
  ... '.../shared/build/generated/pkl/appConfig/values'
    Task ':shared:findKmpSources' uses this output of task ':shared:generateAppConfigValues' without declaring ...
```

With a patch — `tasks.matching { it.name == "findKmpSources" }.configureEach {
dependsOn(generateAppConfig, generateAppConfigValues) }` — the analysis runs to
completion. The patch is the finding: **adoption requires editing build files
to teach the plugin about code generation it does not own.** Two modules needed
it (`:shared`, `:desktopApp`); the third, `:androidApp`, needed the same class
of fix for a different generator.

With the patch, `:shared` reports **25 "unused" claims** across seven source
sets. Sixteen are true. Nine are false:

| Claim | Source set | Verdict | Evidence |
|---|---|---|---|
| `compose.runtime` | `commonMain` | **false positive** | `shared/src/commonMain/...` imports `androidx.compose.runtime.Composable`, `CompositionLocalProvider`, `DisposableEffect`, `Immutable` — the JetBrains artifact declares the package, the AndroidX artifact on the classpath provides the class |
| `androidx.lifecycle.runtime.compose` | `commonMain` | **false positive** | `androidx.lifecycle.compose.collectAsStateWithLifecycle` is imported in `commonMain` |
| `androidx.lifecycle.viewmodel.navigation3` | `commonMain` | **false positive** | `androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator` is imported in `commonMain` |
| `compose.material3.adaptive.navigation.suite` | `commonMain` | **false positive** | the import is in `androidMain` (`AndroidShellNav3.kt`); removing the `commonMain` declaration would break the Android target that uses it |
| `junit.jupiter` | `commonTest` | **false positive** | `org.junit.jupiter.api.Tag`, `AfterEach` — annotation-only usage |
| `kotlin.test.junit5` | `commonTest` | **false positive** | it is the JUnit Platform *engine* that runs the `kotlin.test` assertions; the JUnit Platform finds it through the service loader, not through an import |
| `allure.kotlin.junit5` | `commonTest` | **false positive** | same class: the Allure JUnit 5 extension is registered as a runtime service, not imported |
| `desktop-jvm-linux-x64` | `jvmDev` | **false positive** | a native runtime artifact; there is nothing in it to import, and the desktop dev runtime needs it |
| `hot-reload-runtime-api` | `jvmDev` | **false positive** | a runtime API used by the Compose hot-reload agent at runtime, not at compile time |

The sixteen true ones are worth naming too, because they show that the plugin
is not merely noisy — it is right about most of what it sees: `coil.core` (only
`coil3.compose.*` is imported — that is `coil-compose`), `ktor.client.json`,
`ktor.client.logging`, `ktor.client.content.negotiation`,
`androidx.lifecycle.viewmodel.compose`, `androidx.datastore.preferences` (the
tree uses the `.core` artifact), `compose.ui.tooling` (the tree uses
`ui-tooling-preview`), `androidx.testExt.junit`, `koin.test`,
`kotest.assertions.core`, `kermit.koin`, `kotlin.sdk` (the umbrella artifact;
the code imports `kotlin-sdk-server`'s package), `androidx.room3.testing` (the
only mentions of `androidx.room3` in `jvmTest` are string literals in an
architecture scanner), and two redundant `androidx.lifecycle.viewmodel.navigation3`
declarations in `androidMain` and `jvmMain`.

The plugin's positive findings on `:shared` are also **source-set aware**: the
`kermit-core` finding in `:core-database` is scoped to `jvmMain`, not to
`commonMain`, and the `jvmDev` claims are kept out of the `jvmMain` ones.

### `:pro` — the conditional product variant

The analysis could not finish, and the reason is **not** the plugin:

```
Execution failed for task ':pro:checkDebugAndroidTestAarMetadata' (registered by plugin 'com.android.internal.library').
> 7 issues were found when checking AAR metadata:
   1. Dependency ':shared' requires libraries and applications that depend on it to compile against version 37.1 or later of the Android APIs.
      :pro is currently compiled against android-37.0.
```

The plugin's analysis has to build the `debugAndroidTest` variant, and that
variant's AAR metadata check fails on this tree: `:pro` compiles against
android-37.0 while `:shared`'s Compose 1.13.0 requires 37.1.

The control run settles it — **without the plugin**, on the same tree:

```
./gw :pro:checkDebugAndroidTestAarMetadata -PwithPro=true
...
BUILD FAILED in 29s
```

The same seven AAR metadata issues, the same task, the same message. So the
plugin is not the cause; it is the reason the failure is *visible*, because the
plugin is the first thing that asks `:pro` to build an android-test variant at
all. Either way, `:pro` cannot be analyzed without a `compileSdk` bump, which
is a change to the tree and not a measurement.

## The false positives, classified

Across the six modules that produced a report, the plugin made **35 "unused"
claims**: 25 in `:shared`, 7 in `:androidApp`, 2 in `:mvi`, 1 in `:core-domain`
and none in `:core-base` or `:core-database`. **Fifteen of them are false** —
nine in `:shared`, three in `:androidApp`, two in `:mvi`, one in `:core-domain`.
Four causes, all of them visible in the tree:

1. **Annotation-only usage is not usage.** `junit-jupiter` is declared for
   `@Tag` and `@Test`, and the plugin reports it unused in `:mvi`,
   `:core-domain`, `:shared` and `:androidApp`. The class reference lives in
   the annotation attribute of the class file, not in a call site.
2. **Runtime and service-loaded usage is not usage.** `kotlin-test-junit5` is
   the JUnit Platform *engine*; `allure-junit5` is a JUnit 5 extension
   registered through the service loader; `desktop-jvm-linux-x64` is a native
   runtime artifact; `hot-reload-runtime-api` is a runtime API. None of them
   has an import site, and all four are reported unused.
3. **A package is not a coordinate.** Compose Multiplatform's artifacts
   (`org.jetbrains.compose.*`) and the JetBrains AndroidX re-publications
   (`org.jetbrains.androidx.lifecycle:*`) delegate to their AndroidX
   counterparts on the Android target, so the class that satisfies
   `androidx.compose.foundation.*` comes from the transitively-resolved
   AndroidX artifact. The plugin credits the usage there and calls the
   declared artifact unused — in `:mvi`, `:androidApp` and `:shared` — and then
   advises declaring the AndroidX coordinate directly. The plugin cannot see
   that the two coordinate families are not interchangeable for a `commonMain`
   that has to serve the JVM target as well as the Android one; it has no
   notion of the source set a coordinate has to serve.
4. **A source set is not a module.** `compose.material3.adaptive.navigation.suite`
   is declared in `commonMain` and used from `androidMain`. The plugin reports
   it unused *in `commonMain`*; applying that advice removes the declaration
   the Android target depends on.

No false negative was measured, and that is a limitation of the measurement,
not a property of the plugin: every claim was checked against the tree, but
the tree was not audited for dependencies the plugin did **not** mention. The
one-sided check is the one the issue asks for — no false unused-dependency
advice may be accepted without inspecting the real use — and it is enough to
decide the question.

## The comparison with the current declaration projection

The repository already owns a *declared Gradle* projection:
`build-investigation/dependency-graph/gradle-project-dependencies.tsv`, written by
`scripts/package-dependency-graph.py`, checked by `--check` and covered by
`scripts/tests/test_package_dependency_graph.py`.

| | the current projection | the plugin's advice |
|---|---|---|
| Subject | **project-to-project** edges: `:androidApp → :shared`, `:core-database → :core-domain`, … (29 rows) | **external library** coordinates: unused, misdeclared, transitively used |
| Source | the build files, parsed | the resolved classpath and the compiled bytecode |
| Output | a TSV that names the module, the configuration, the declaration class and the build file | a text report of advice, per source set |
| Checks | the package graph is acyclic, every project import resolves to a declared package, the source-root inventory matches | none of that; it has no notion of a package or of package ownership |

The two do not overlap: the projection says **which module depends on which**,
and the plugin says **which library coordinate is used how**. The plugin cannot
replace the projection, and adopting it would not remove it.

The one place where the plugin reaches into the projection's subject is a
warning sign. `:androidApp`'s report asks for
`androidTestImplementation(project(":core-domain"))` and
`debugImplementation(project(":core-domain"))` — new **project** edges in the
declared graph. The tree does not import `:core-domain` directly on purpose:
`:androidApp` reaches the database through `:core-database`'s seam, and the
module graph was kept as it is by
`docs/decisions/2026-12-14-the-module-graph-stays-as-it-is.md`. The plugin sees
class references; it cannot see that the absence of a direct edge is the
decision. Applying its advice would change the very projection this issue
says must not change.

## The cost

- One build-script patch per module that owns code generation (`:shared`,
  `:desktopApp`).
- The plugin's task graph per module is large: `:core-base` alone ran 60
  tasks (`explodeCodeSource*`, `explodeByteCodeSource*`, `findKmpSources`,
  `graphView*`, `synthesize*`, `discoverDuplicationFor*`, `computeActualUsage*`,
  `computeAdvice`, `filterAdvice`, `generateConsoleReport`, ABI analysis,
  service-loader and native-lib scans).
- 22 m 16 s for five modules on a loaded host; the plugin also compiles the
  module's test source sets and analyses their bytecode, which no current
  check does.
- A build-time dependency on a plugin whose own AGP support range does not
  cover this tree's AGP.

## What is retained

- `scripts/package-dependency-graph.py` and all three of its projections — the
  package/import graph, the declared Gradle projection, and the source-root and
  platform inventory.
- `build-investigation/dependency-graph/` — the checked-in inventory, and its
  `--check` gate.
- `scripts/tests/test_package_dependency_graph.py` — the independent test of
  the package graph.
- Unused dependencies stay a **review** obligation, not a gate — the same
  position `docs/decisions/2026-12-04-the-dependency-usage-gate-is-removed.md`
  took, for the same reason: neither the plugin nor a scanner answers the
  question without false findings.

Verified on this tree, after the spike was reverted:

```
$ python3 -m unittest scripts.tests.test_package_dependency_graph
Ran 9 tests in 0.898s
OK
```

The package graph is untouched by this spike — no Kotlin file and no build file
changed — so the inventory is byte-for-byte the one the ADR of 2026-12-14 read.
`python3 scripts/package-dependency-graph.py --check` reports the checked-in
inventory as stale, and it did so **before** this spike as well: the same
message comes out of a clean tree with these three files removed. The tree has
moved since the inventory was generated, and the inventory is not a CI gate
(no step in `.github/workflows/ci.yml` runs it). Regenerating it is a separate
piece of work, and this decision does not do it.

## How to reproduce

1. `settings.gradle.kts` — add to `pluginManagement.plugins`:
   `id("com.autonomousapps.dependency-analysis").version("3.21.0").apply(false)`.
2. Root `build.gradle.kts` — `id("com.autonomousapps.dependency-analysis")`.
3. Each module under test — `id("com.autonomousapps.dependency-analysis")`.
4. `:shared` and `:desktopApp` — add the `dependsOn` patch shown above, or the
   run fails in the plugin's own task before it produces a report.
5. `./gw :mvi:projectHealth` and the other module tasks above; read
   `<module>/build/reports/dependency-analysis/project-health-report.txt`.

The measurements in this document were taken on `3725` at
`ba69a88f74a` with the plugin applied on top; the tree itself carries none of
it.
