# Dependency inventory

Generated from source commit: `2473731ff81bcafce5cd6d8395f2d6b8cf3e1e37`
Source input digest: `sha256:d99291f0301f06eaf51f188195d5fb12537d557c11249c4de7bf034bfa804fc1`

Regenerate with `python3 scripts/package-dependency-graph.py --write`; verify with `--check`.

## Scope and limits

This is an investigation inventory for #3505, not an architecture gate. It keeps three
different projections separate: the modules named by the existing source-root inventory,
the package references inside Kotlin sources, and the project dependencies declared in
`build.gradle.kts` files.

The Kotlin scan is lexical. It resolves imports and conservative fully-qualified token
references to declared packages; wildcard imports, aliases and nested type names are
accepted by that resolver. It cannot see Koin runtime bindings, KSP/Room generated code,
reflection, annotations or string-based lookup. The Gradle table records declarations,
not resolved configurations. In particular, `main-compile` is a text class of the
configuration name, not proof that the dependency is on a production classpath.

## 1. Module and source-root inventory

The module list is the union of `config/source-roots.tsv` and
`config/source-roots-excluded.tsv`; modules with no Kotlin file still appear here.

| module | inventory status | source sets | roots | Kotlin files |
|---|---|---|---:|---:|
| `:adr-cli` | not mapped by decision | - | 0 | 0 |
| `:adr-core` | mapped | commonMain | 1 | 4 |
| `:androidApp` | mapped | debug, main | 2 | 20 |
| `:core-base` | mapped | androidMain, commonMain, jvmMain | 3 | 10 |
| `:core-database` | mapped | androidMain, commonMain, jvmMain | 3 | 91 |
| `:core-domain` | mapped | commonMain | 1 | 50 |
| `:desktopApp` | mapped | main | 1 | 2 |
| `:detekt-rules` | not mapped by decision | - | 0 | 0 |
| `:import-cli` | not mapped by decision | - | 0 | 0 |
| `:mcp-server` | mapped | main | 1 | 1 |
| `:mvi` | mapped | commonMain | 1 | 5 |
| `:mvi-consumer` | mapped | commonMain | 1 | 3 |
| `:pro` | not mapped by decision | - | 0 | 0 |
| `:scripts` | no production code | - | 0 | 0 |
| `:scripts:source-roots-fixtures` | no production code | - | 0 | 0 |
| `:scripts:source-roots-fixtures:ambiguous` | not mapped by decision | - | 0 | 0 |
| `:scripts:source-roots-fixtures:android` | not mapped by decision | - | 0 | 0 |
| `:scripts:source-roots-fixtures:javasonly` | not mapped by decision | - | 0 | 0 |
| `:scripts:source-roots-fixtures:jvm` | not mapped by decision | - | 0 | 0 |
| `:scripts:source-roots-fixtures:kmp` | not mapped by decision | - | 0 | 0 |
| `:shared` | mapped | androidMain, commonMain, jvmAndroidMain, jvmMain | 4 | 1428 |
| `:tools` | no production code | - | 0 | 0 |
| `:tools:unwritten-properties` | not mapped by decision | - | 0 | 0 |

| module | source set | root | Kotlin files |
|---|---|---|---:|
| `:adr-core` | `commonMain` | `adr-core/src/commonMain` | 4 |
| `:androidApp` | `debug` | `androidApp/src/debug` | 5 |
| `:androidApp` | `main` | `androidApp/src/main` | 15 |
| `:core-base` | `androidMain` | `core-base/src/androidMain` | 2 |
| `:core-base` | `commonMain` | `core-base/src/commonMain` | 5 |
| `:core-base` | `jvmMain` | `core-base/src/jvmMain` | 3 |
| `:core-database` | `androidMain` | `core-database/src/androidMain` | 2 |
| `:core-database` | `commonMain` | `core-database/src/commonMain` | 85 |
| `:core-database` | `jvmMain` | `core-database/src/jvmMain` | 4 |
| `:core-domain` | `commonMain` | `core-domain/src/commonMain` | 50 |
| `:desktopApp` | `main` | `desktopApp/src/main` | 2 |
| `:mcp-server` | `main` | `mcp-server/src/main` | 1 |
| `:mvi` | `commonMain` | `mvi/src/commonMain` | 5 |
| `:mvi-consumer` | `commonMain` | `mvi-consumer/src/commonMain` | 3 |
| `:shared` | `androidMain` | `shared/src/androidMain` | 64 |
| `:shared` | `commonMain` | `shared/src/commonMain` | 1237 |
| `:shared` | `jvmAndroidMain` | `shared/src/jvmAndroidMain` | 10 |
| `:shared` | `jvmMain` | `shared/src/jvmMain` | 117 |

## 2. Kotlin package graph

- 1614 Kotlin files in 10 modules;
  18 source roots and 23 inventory modules.
- 259 declared packages, 16602 import statements,
  and 2198 unique package-to-package edges.
- 6979 imports name the project namespace;
  767 fully-qualified project references were detected;
  0 project imports did not resolve to a declared package.
- 1 package SCCs; the largest has 231 packages.
- 0 cluster SCCs; the largest has 0 clusters.
- 554 package references cross from core to feature;
  1085 cross between feature clusters.

A package SCC is a source-level cycle. It is not an argument for creating another Gradle
module, because it says nothing about public contracts, source-set reachability or runtime
bindings.

## Package fan-in

| in-edge count | out-edge count | package |
|---:|---:|---|
| 92 | 32 | `com.singularity.todo.feature.tasks.domain.model` |
| 78 | 0 | `com.singularity.todo.core.error` |
| 77 | 3 | `com.singularity.todo.core.ids` |
| 75 | 8 | `com.singularity.todo.core.ui` |
| 57 | 17 | `com.singularity.todo.feature.profile` |
| 56 | 9 | `com.singularity.todo.feature.projects.domain.model` |
| 47 | 12 | `com.singularity.todo.core.ui.components` |
| 44 | 6 | `com.singularity.todo.core.observability` |
| 41 | 1 | `com.singularity.todo.core.coroutines` |
| 41 | 16 | `com.singularity.todo.feature.tags` |
| 36 | 2 | `com.singularity.todo.core.ui.preview` |
| 34 | 12 | `com.singularity.todo.feature.notes` |
| 32 | 28 | `com.singularity.todo.core.database` |
| 32 | 2 | `com.singularity.todo.core.text` |
| 32 | 2 | `com.singularity.todo.core.ui.text` |

## Package-level candidate edges

These are package references grouped by cluster, with the source sets and platform labels
that constrain a possible extraction on each side. They are investigation candidates,
not proposed Gradle modules.

| kind | source | target | refs | files | source constraints | target constraints |
|---|---|---|---:|---:|---|---|
| `core-to-feature` | `core.di` | `feature.ai` | 140 | 26 | :shared / androidMain,commonMain,jvmMain / android,common,jvm | :adr-core,:shared / commonMain / common |
| `core-to-feature` | `core.di` | `feature.tasks` | 40 | 26 | :shared / androidMain,commonMain,jvmMain / android,common,jvm | :core-domain,:shared / commonMain / common |
| `core-to-feature` | `core.di` | `feature.calendarSync` | 36 | 26 | :shared / androidMain,commonMain,jvmMain / android,common,jvm | :core-database,:shared / androidMain,commonMain,jvmMain / android,common,jvm |
| `core-to-feature` | `core.di` | `feature.projects` | 22 | 26 | :shared / androidMain,commonMain,jvmMain / android,common,jvm | :core-domain,:shared / commonMain / common |
| `core-to-feature` | `core.di` | `feature.notes` | 14 | 26 | :shared / androidMain,commonMain,jvmMain / android,common,jvm | :core-domain,:shared / commonMain / common |
| `core-to-feature` | `core.seed` | `feature.tasks` | 14 | 13 | :shared / commonMain / common | :core-domain,:shared / commonMain / common |
| `core-to-feature` | `core.di` | `feature.profile` | 13 | 26 | :shared / androidMain,commonMain,jvmMain / android,common,jvm | :shared / commonMain / common |
| `core-to-feature` | `core.di` | `feature.search` | 13 | 26 | :shared / androidMain,commonMain,jvmMain / android,common,jvm | :shared / commonMain / common |
| `core-to-feature` | `core.di` | `feature.tags` | 13 | 26 | :shared / androidMain,commonMain,jvmMain / android,common,jvm | :core-domain,:shared / commonMain / common |
| `core-to-feature` | `core.database` | `feature.tasks` | 12 | 61 | :core-database / commonMain,jvmMain / common,jvm | :core-domain,:shared / commonMain / common |
| `core-to-feature` | `core.di` | `feature.pomodoro` | 12 | 26 | :shared / androidMain,commonMain,jvmMain / android,common,jvm | :shared / androidMain,commonMain,jvmMain / android,common,jvm |
| `core-to-feature` | `core.di` | `feature.reminders` | 11 | 26 | :shared / androidMain,commonMain,jvmMain / android,common,jvm | :shared / androidMain,commonMain,jvmMain / android,common,jvm |
| `feature-to-feature` | `feature.agenda` | `feature.tasks` | 77 | 52 | :core-domain,:shared / androidMain,commonMain,jvmMain / android,common,jvm | :core-domain,:shared / commonMain / common |
| `feature-to-feature` | `feature.ai` | `feature.proposals` | 59 | 52 | :adr-core,:shared / commonMain / common | :core-domain,:shared / commonMain / common |
| `feature-to-feature` | `feature.ai` | `feature.tasks` | 53 | 52 | :adr-core,:shared / commonMain / common | :core-domain,:shared / commonMain / common |
| `feature-to-feature` | `feature.tasks` | `feature.projects` | 35 | 135 | :core-domain,:shared / commonMain / common | :core-domain,:shared / commonMain / common |
| `feature-to-feature` | `feature.tasks` | `feature.tags` | 34 | 132 | :core-domain,:shared / commonMain / common | :core-domain,:shared / commonMain / common |
| `feature-to-feature` | `feature.projects` | `feature.tasks` | 33 | 54 | :shared / commonMain / common | :core-domain,:shared / commonMain / common |
| `feature-to-feature` | `feature.search` | `feature.tasks` | 32 | 38 | :shared / commonMain / common | :core-domain,:shared / commonMain / common |
| `feature-to-feature` | `feature.tasks` | `feature.checklist` | 32 | 99 | :core-domain,:shared / commonMain / common | :shared / commonMain / common |
| `feature-to-feature` | `feature.tasks` | `feature.proposals` | 26 | 88 | :core-domain,:shared / commonMain / common | :core-domain,:shared / commonMain / common |
| `feature-to-feature` | `feature.proposals` | `feature.tasks` | 19 | 21 | :core-database,:core-domain,:shared / commonMain / common | :core-domain,:shared / commonMain / common |
| `feature-to-feature` | `feature.tasks` | `feature.agenda` | 19 | 61 | :core-domain,:shared / commonMain / common | :core-domain,:shared / commonMain / common |
| `feature-to-feature` | `feature.ai` | `feature.profile` | 18 | 67 | :adr-core,:shared / commonMain,jvmMain / common,jvm | :shared / commonMain / common |

## 3. Declared Gradle project dependencies

- 29 project-dependency declarations were found:
  16 main-compile,
  1 test, and
  12 tooling by configuration name.
- This table is not a resolved DAG and must not be read as one.

| from | to | configuration | class | declaration file |
|---|---|---|---|---|
| `:adr-cli` | `:adr-core` | `implementation` | `main-compile` | `adr-cli/build.gradle.kts` |
| `:adr-cli` | `:detekt-rules` | `detektPlugins` | `tooling` | `adr-cli/build.gradle.kts` |
| `:adr-core` | `:core-base` | `api` | `main-compile` | `adr-core/build.gradle.kts` |
| `:adr-core` | `:detekt-rules` | `detektPlugins` | `tooling` | `adr-core/build.gradle.kts` |
| `:androidApp` | `:core-database` | `androidTestImplementation` | `test` | `androidApp/build.gradle.kts` |
| `:androidApp` | `:detekt-rules` | `detektPlugins` | `tooling` | `androidApp/build.gradle.kts` |
| `:androidApp` | `:pro` | `implementation` | `main-compile` | `androidApp/build.gradle.kts` |
| `:androidApp` | `:shared` | `implementation` | `main-compile` | `androidApp/build.gradle.kts` |
| `:core-base` | `:detekt-rules` | `detektPlugins` | `tooling` | `core-base/build.gradle.kts` |
| `:core-database` | `:core-domain` | `api` | `main-compile` | `core-database/build.gradle.kts` |
| `:core-database` | `:detekt-rules` | `detektPlugins` | `tooling` | `core-database/build.gradle.kts` |
| `:core-domain` | `:detekt-rules` | `detektPlugins` | `tooling` | `core-domain/build.gradle.kts` |
| `:desktopApp` | `:core-database` | `implementation` | `main-compile` | `desktopApp/build.gradle.kts` |
| `:desktopApp` | `:detekt-rules` | `detektPlugins` | `tooling` | `desktopApp/build.gradle.kts` |
| `:desktopApp` | `:import-cli` | `implementation` | `main-compile` | `desktopApp/build.gradle.kts` |
| `:desktopApp` | `:shared` | `implementation` | `main-compile` | `desktopApp/build.gradle.kts` |
| `:import-cli` | `:detekt-rules` | `detektPlugins` | `tooling` | `import-cli/build.gradle.kts` |
| `:import-cli` | `:shared` | `implementation` | `main-compile` | `import-cli/build.gradle.kts` |
| `:mcp-server` | `:detekt-rules` | `detektPlugins` | `tooling` | `mcp-server/build.gradle.kts` |
| `:mcp-server` | `:shared` | `implementation` | `main-compile` | `mcp-server/build.gradle.kts` |
| `:mvi` | `:detekt-rules` | `detektPlugins` | `tooling` | `mvi/build.gradle.kts` |
| `:mvi-consumer` | `:mvi` | `api` | `main-compile` | `mvi-consumer/build.gradle.kts` |
| `:pro` | `:detekt-rules` | `detektPlugins` | `tooling` | `pro/build.gradle.kts` |
| `:pro` | `:shared` | `api` | `main-compile` | `pro/build.gradle.kts` |
| `:shared` | `:adr-core` | `api` | `main-compile` | `shared/build.gradle.kts` |
| `:shared` | `:core-database` | `implementation` | `main-compile` | `shared/build.gradle.kts` |
| `:shared` | `:core-domain` | `api` | `main-compile` | `shared/build.gradle.kts` |
| `:shared` | `:detekt-rules` | `detektPlugins` | `tooling` | `shared/build.gradle.kts` |
| `:shared` | `:mvi` | `api` | `main-compile` | `shared/build.gradle.kts` |

## Machine-readable outputs

- `package-graph.tsv` - package edges with import, qualified-reference and source-file counts.
- `package-fan.tsv` - package fan-in/out and file counts.
- `sccs.tsv` - package and cluster SCCs.
- `package-cut-candidates.tsv` - package-level candidates with source-set/platform constraints.
- `gradle-project-dependencies.tsv` - declared project dependencies, configuration classes and files.
- `unresolved-internal-imports.tsv` - project imports not resolved to a declared source package.
- `source-inputs.sha256` - the input paths and bytes checked by `--check`.
