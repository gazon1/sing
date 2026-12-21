# Sing build logic

`settings.gradle.kts` connects this included build through
`pluginManagement.includeBuild("build-logic")`. The repository's Gradle wrapper
provides the Kotlin DSL plugin. The included build uses JDK 21 and has its own
plugin and dependency repositories.

## Active conventions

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

`./gw` uses the repository wrapper and worktree-local Gradle settings. The
included build inherits the top-level build cache configuration
([Gradle documentation](https://docs.gradle.org/9.9.4/userguide/build_cache.html)).
Running the same verification invocation twice checks Configuration Cache reuse.

## Reference plugins

The older examples in `convention/src/main/kotlin` remain reference
implementations for a later migration. They are outside the active included
build's source directory.

| Source | Planned concern |
| --- | --- |
| `CommonDepsConventionPlugin.kt` | Common dependency versions and resolution policy |
| `AndroidApplicationConventionPlugin.kt` | Android application configuration |
| `JvmApplicationConventionPlugin.kt` | JVM application configuration |
| `KotlinMultiplatformLibraryConventionPlugin.kt` | KMP library configuration |

These examples have no active plugin registrations. The KMP prototype still
uses the obsolete `MultiplatformExtension` type, `com.android.multiplatform-library`
plugin ID and `io.room.incremental` ID. The actual build uses
`KotlinMultiplatformAndroidLibraryExtension`,
`com.android.kotlin.multiplatform.library` and `androidx.room3`.

## Compatibility

The former prerequisite cited [Gradle #34896](https://github.com/gradle/gradle/pull/34896),
which concerns an update of `actions/stale`. It provides no evidence about
composite-build classpaths. The current wrapper (Gradle 9.9.4) successfully
compiled and executed a minimal precompiled convention plugin, configured the
Android and JVM compilation graphs, and reused Configuration Cache on its
second execution. The verification conventions build on that measured setup.

See the [Gradle guide to convention builds](https://docs.gradle.org/9.9.4/userguide/sharing_build_logic_between_subprojects.html)
and the repository's [test infrastructure decision](../docs/decisions/2026-12-20-test-infrastructure-reads-the-gradle-model.md).
