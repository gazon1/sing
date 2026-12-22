# build-logic

Three things live here, and they are not the same thing:

| Directory | What it is | Wired? |
|---|---|---|
| `build-logic/` (this directory's own included build) | the test/coverage convention plugins (`sing.test-conventions`, `sing.test-verification`, `sing.coverage-conventions`) | yes: `pluginManagement.includeBuild("build-logic")` in `settings.gradle.kts`; the root build applies `sing.test-verification` and `sing.coverage-conventions` |
| `build-logic/pkl` | the Pkl codegen plugin (`singularity.pkl`) — an included build of its own | yes: `pluginManagement.includeBuild("build-logic/pkl")` in `settings.gradle.kts`, and `:shared` applies `singularity.pkl` |
| `build-logic/convention` | the reference app-structure convention plugins | no — see [the convention section](#build-logicconvention) below |

The active test/coverage convention build and the Pkl plugin build are documented first. The long final section is the unwired `build-logic/convention` reference set, its status and its migration path.

## Active test/coverage conventions (`build-logic/`)

`settings.gradle.kts` connects this included build through
`pluginManagement.includeBuild("build-logic")`. The repository's Gradle wrapper
provides the Kotlin DSL plugin. The included build uses JDK 21 and has its own
plugin and dependency repositories.

### Active conventions

| Plugin | Responsibility |
| --- | --- |
| `sing.test-conventions` | Effective test memory budget, population mapping, external test inputs, XML/report conventions and result manifest. Applied to the projects by `sing.test-verification`. |
| `sing.test-verification` | Registers the completion listener and the live memory, external-input and test-task-model checks. |
| `sing.coverage-conventions` | Verifies `koverReport` against the actual test dependencies, coverage denominator and collected test source roots. |

Typed task implementations and the shared logic live under
`src/main/kotlin/com/singularity/build/testing` and `coverage`. The root build
supplies the source-root snapshot and the compilation/variant adapter through
`TestVerification.register` and `CoverageVerification.register`. AGP and KGP
remain on the root plugin classpath with their existing versions. The included
build uses Gradle API types and does not add a second AGP or KGP dependency.

The public task names and report locations stay the same.

```sh
./gw verifyTestMemoryBudget verifyTestExternalInputs writeTestTaskModel verifyCoverageTaskList
TEST_INFRA_GRADLE=1 python3 -m unittest discover -s scripts/tests -p test_gradle_test_infrastructure.py -v
COVERAGE_MODEL_GRADLE=1 python3 -m unittest discover -s scripts/tests -p test_check_coverage_task_list.py -v
```

`./gw` uses the repository wrapper and worktree-local Gradle settings.

### Build cache boundary

The root build pins its task-output cache to `rootDir/build-cache` (see
`settings.gradle.kts`). Ordinary included builds inherit that configuration,
but the two builds here are loaded through `pluginManagement.includeBuild(...)`,
which configures them **before** the main build's settings are evaluated, so
they do NOT inherit it. Each therefore declares its own `buildCache { local {
directory = ... } }` block, resolving to the **same** `build-cache/` directory
of this checkout:

- root build: `rootDir/build-cache`
- `build-logic`: `rootDir.parentFile/build-cache`
- `build-logic/pkl`: `rootDir.parentFile.parentFile/build-cache`

All three resolve to one physical directory inside the current worktree, so
`FROM-CACHE` reuse works within a checkout and no task output leaks into the
shared `GRADLE_USER_HOME` (or into another worktree).

What is shared on purpose, and stays shared:

- the Gradle dependency cache and wrapper distributions (read-mostly, safe
  to share across worktrees — see `scripts/setup-gradle-home.py`);
- the project-local Configuration Cache (`org.gradle.configuration-cache=true`,
  `problems=fail`), which lives in the project's own `.gradle/`.

What stays private per worktree:

- the daemon registry, native and notification state (`.gradle-user-home/`);
- the Configuration Cache keystore (`cc-keystore/`);
- the task-output Build Cache (`build-cache/`).

Running the same verification invocation twice checks Configuration Cache reuse.

The current wrapper (Gradle 9.9.4) compiled and executed this precompiled
convention build, configured the Android and JVM compilation graphs, and
reused Configuration Cache on its second execution. See the
[Gradle guide to convention builds](https://docs.gradle.org/9.9.4/userguide/sharing_build_logic_between_subprojects.html)
and the repository's [test infrastructure decision](../docs/decisions/2026-12-20-test-infrastructure-reads-the-gradle-model.md).

## Pkl codegen plugin (`build-logic/pkl`)

`build-logic/pkl` is an included build of its own and publishes
`id("singularity.pkl")`. The root `settings.gradle.kts` includes it through
`pluginManagement.includeBuild("build-logic/pkl")`, and `:shared` applies the
plugin to generate Kotlin from the repository's Pkl configuration. It is
independent of both the active `build-logic/` convention build above and the
unwired `build-logic/convention` reference set; the two included builds do not
interact. The plugin's design is documented in
[`docs/architecture/pkl-codegen-plugin.md`](../docs/architecture/pkl-codegen-plugin.md).

# build-logic/convention

Reference implementations for the app-structure convention plugins.
**`build-logic/convention/` itself is not wired into the main build** — unlike
the active `build-logic/` test/coverage build and the `build-logic/pkl` plugin
above, `build-logic/convention/` has no Gradle build file, and Gradle 9's
included-build classpath isolation makes wiring that `kotlin-dsl` convention
set non-trivial.

## Trigger conditions

Connect `build-logic/convention` to the main build when **both** are true:

1. **(a) ≥ 10 modules** share the same convention plugin (common-deps,
   kotlin-multiplatform-library, android-application, jvm-application). Count
   current convention candidates: `shared`, `androidApp`, `desktopApp`,
   `mcp-server` — four of them, out of the twelve modules the free build
   includes (`:pro` is the thirteenth, and only when `-PwithPro=true`).
   `detekt-rules` is not a candidate: it is a library of detekt rules, and
   none of the four conventions is about what a module contains. A new shared
   convention is worth the overhead when a fifth module would otherwise copy
   the same plugin block.

2. **(b) Gradle closed the included-build isolation gap.** Track [gradle/gradle#34896](https://github.com/gradle/gradle/issues/34896). When a stable Gradle release ships
   a resolution that eliminates the `pluginManagement` + classpath-isolation conflict,
   the migration steps below apply.

**Do not wire preemptively.** The convention build adds a second build to configure
and compile on every run — Gradle composes an included build into the same
invocation, but it configures it separately. The current flat structure compiles
in one daemon pass; the convention build buys consistency at the cost of build latency.

## Convention plugin checklist

Before wiring, verify all four plugins exist and are documented:

| Plugin | Source | Covers |
|---|---|---|
| `common-deps-convention` | `convention/src/main/kotlin/CommonDepsConventionPlugin.kt` | Dependency versions + platform-agnostic global settings |
| `kotlin-multiplatform-library-convention` | `convention/src/main/kotlin/KotlinMultiplatformLibraryConventionPlugin.kt` | KMP targets, the Compose compiler, serialization, Room |
| `android-application-convention` | `convention/src/main/kotlin/AndroidApplicationConventionPlugin.kt` | Android app, Kotlin, detekt |
| `jvm-application-convention` | `convention/src/main/kotlin/JvmApplicationConventionPlugin.kt` | JVM/desktop targets, detekt, Kover |

The ids are the ones the migration steps below use. Nothing registers them
yet: `build-logic/convention/` has no build file, so there is no `gradlePlugin { }`
block that would publish an id. (`build-logic/pkl` is a build of its own and publishes
`id("singularity.pkl")` — it is a different thing, and the two do not interact.)

## Why not yet applied

Gradle 9's classpath isolation for included builds means:

1. The `kotlin-dsl` plugin needs its own `pluginManagement` block with all plugin repositories
2. Convention plugins published via `gradlePlugin { }` can't be resolved from the root build without additional configuration
3. The resolution order creates a chicken-and-egg problem: the root build needs the convention plugins, but they can't be built until the root build resolves plugin dependencies

## Current status

- ✅ 4 convention plugin source files written (documented; three compile, the
  fourth does not — see below)
- ✅ README with migration path documented
- ⏳ `build.gradle.kts` + `settings.gradle.kts` NOT wired (blocks main build)

## Nothing compiles these files

The convention build is not wired, so **no Gradle task in this repository compiles
these sources** — not locally, not in CI. A change here can therefore rot in
silence: nothing turns red, and the breakage surfaces only on the day the
build is wired. (`ktlint` does read these files — it lists them through
`git ls-files` — so a formatting slip turns red. It says nothing about
whether the code compiles, which is the failure that matters here.)

The fix for a review of this directory is to compile it by hand before saying
it is correct:

```bash
# A scratch project with the `kotlin-dsl` plugin is enough for the three
# sources that need nothing but Gradle's API on the classpath.
#
# The scratch directory is a fresh one every run, not a fixed path that is
# cleared: a leftover file from an earlier run — the KMP source of an older
# revision of this recipe, say — stays in a fixed directory and fails the
# compile for a reason that has nothing to do with the change under review.
# A per-run directory also keeps two worktrees from clearing each other's.
SCRATCH_ROOT="${TMPDIR:-$HOME/.cache/singularity-todo-tmp}"
mkdir -p "$SCRATCH_ROOT"
SCRATCH="$(mktemp -d "$SCRATCH_ROOT/convention-check-XXXXXX")"
mkdir -p "$SCRATCH/src/main/kotlin"
cp build-logic/convention/src/main/kotlin/AndroidApplicationConventionPlugin.kt \
   build-logic/convention/src/main/kotlin/CommonDepsConventionPlugin.kt \
   build-logic/convention/src/main/kotlin/JvmApplicationConventionPlugin.kt \
   "$SCRATCH/src/main/kotlin/"
# The `kotlin-dsl` plugin needs a repository for its own stdlib and reflect
# dependencies — without one the build fails before it reaches the compiler.
cat > "$SCRATCH/settings.gradle.kts" <<'EOF'
dependencyResolutionManagement {
    repositories { mavenCentral() }
}
rootProject.name = "convention-check"
EOF
printf 'plugins { `kotlin-dsl` }\n' > "$SCRATCH/build.gradle.kts"
./gw --project-dir "$SCRATCH" compileKotlin
```

`KotlinMultiplatformLibraryConventionPlugin.kt` is not in that list, and it
is not only because it needs more on the classpath: **it does not compile as
written.** Three of its references name things that do not exist —

- it imports `com.android.build.api.dsl.MultiplatformExtension`, and the AGP
  type for that plugin is `com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryExtension`;
- it applies the plugin id `com.android.multiplatform-library`, and AGP ships
  `com.android.kotlin.multiplatform.library` — the id this repository's own
  catalog uses;
- it applies the plugin id `io.room.incremental`, and Room 3 publishes only
  `androidx.room3` — also the id this repository's own catalog uses.

Only the first is a compile error. The other two are plugin ids that fail when
the plugin is applied, and nothing applies it.

Adding AGP and KGP to the classpath does not make it compile. It is a
reference implementation of a migration that has not happened yet, and
nothing compiles it.

Two defects this tree carried for a while, the first of which the compile
catches:

- `getByType<VersionCatalogsExtension>()` needs `import org.gradle.kotlin.dsl.getByType`.
  The Kotlin DSL script files get that import implicitly; a plain Kotlin source
  file does not. Without it the compiler reports the failure at the *call site*
  ("no value passed for parameter 'type'") and never at the missing import, so
  the error reads like a Gradle API problem rather than an import problem.
- `versionCatalog.findVersion(key).get()` compiled, but it threw
  `NoSuchElementException: No value present` when the key was missing — and the
  message named nothing. `orElseThrow { … }` names the key instead. This one is
  a runtime difference, so the compile step does not catch it. Both defects are
  fixed; the second one is why the file now says
  `the version catalog has no \`kotlin\` version`.

## Migration (when Gradle 9 included-build classpath is resolved)

### Step 1: Wire convention build in `settings.gradle.kts`

Add to `pluginManagement` block:

```kotlin
includeBuild("build-logic/convention")
```

### Step 2: Apply `common-deps-convention` in root `build.gradle.kts`

Replace plugins block:

```kotlin
// BEFORE
plugins {
    id("com.android.application") apply false
    // ... 8 more
}

// AFTER
plugins {
    id("common-deps-convention") apply false
    id("com.android.application") apply false
    // ... remaining non-convention plugins
}
```

Remove `allprojects { configurations.all { resolutionStrategy { ... } } }` block.

### Step 3: Migrate module build files

**`shared/build.gradle.kts`**:

```kotlin
// BEFORE
plugins {
    alias(libs.plugins.kotlinMultiplatform)
    id("com.android.kotlin.multiplatform.library")
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.kotlinxSerialization)
    id("io.insert-koin.compiler.plugin")
    alias(libs.plugins.detekt)
}

// AFTER
plugins {
    id("kotlin-multiplatform-library-convention")
    alias(libs.plugins.composeMultiplatform) // the convention applies the compose COMPILER, not this
    id("io.insert-koin.compiler.plugin")
    alias(libs.plugins.detekt) // custom rules need the local plugin
}
```

**`androidApp/build.gradle.kts`**:

```kotlin
// BEFORE
plugins {
    id("com.android.application")
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.detekt)
    id("io.insert-koin.compiler.plugin")
    `maven-publish`
}

// AFTER
plugins {
    id("android-application-convention")
    alias(libs.plugins.composeCompiler) // the convention does not apply it
    id("io.insert-koin.compiler.plugin")
    `maven-publish`
}
```

**`desktopApp/build.gradle.kts`**:

```kotlin
// BEFORE
plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.detekt)
    id("io.insert-koin.compiler.plugin")
    `maven-publish`
}

// AFTER
plugins {
    id("jvm-application-convention")
    alias(libs.plugins.composeMultiplatform) // the convention does not apply it
    alias(libs.plugins.composeCompiler)
    id("io.insert-koin.compiler.plugin")
    `maven-publish`
}
```

**`mcp-server/build.gradle.kts`**:

```kotlin
// BEFORE
plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.kotlinxSerialization)
    alias(libs.plugins.detekt)
    id("io.insert-koin.compiler.plugin")
    application
}

// AFTER
plugins {
    id("jvm-application-convention")
    alias(libs.plugins.kotlinxSerialization)
    id("io.insert-koin.compiler.plugin")
}
application
```

### Step 4: Verify

```bash
./gw :shared:compileKotlinJvm :androidApp:assembleDebug :desktopApp:run --dry-run
./gw :shared:jvmTest
```
