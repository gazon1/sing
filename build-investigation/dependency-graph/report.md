# Dependency inventory

Generated from source commit: `a6fad93909a64ad641bab13811084b8ef27412c9`
Source input digest: `sha256:c3fdb81fc836b2b089cb0995536570252c7c21805fcf2ad1ddb9b4ce6139b578`

Regenerate with `./gw :writeSourceRootsModel -PwithPro=true`, then
`python3 scripts/package-dependency-graph.py --write --commit HEAD`; verify with `--check`.

## Scope and limits

This is an investigation inventory for #3505, not an architecture gate. It keeps three
different projections separate: the module/source-root inventory, the package references
inside Kotlin sources, and the project dependencies declared in `build.gradle.kts` files.

The Kotlin scan is lexical. It resolves imports and conservative fully-qualified token
references to declared packages; wildcard imports, aliases and nested type names are
accepted by that resolver. Comments and string/char literals are removed before the
qualified-reference scan. It cannot see Koin runtime bindings, KSP/Room generated code,
reflection, annotations or string-based lookup. The separate manual analysis below names
those non-import relations. The Gradle table records declarations, not resolved
configurations. In particular, `main-compile` is a text class of the configuration name,
not proof that the dependency is on a production classpath.

## 1. Module and source-root inventory

The module list combines `config/source-roots.tsv`, its exclusion file, and the Gradle
source-set model at `build/source-roots/model.tsv`. The model was requested with
`-PwithPro=true`, so the conditional `:pro` variant is present. Modules with no Kotlin
file still appear here.

| module | inventory status | source sets | roots | Kotlin files |
|---|---|---|---:|---:|
| `:adr-cli` | auxiliary production (outside app graph) | - | 0 | 0 |
| `:adr-core` | mapped | commonMain | 1 | 4 |
| `:androidApp` | mapped | debug, main | 2 | 20 |
| `:core-base` | mapped | androidMain, commonMain, jvmMain | 3 | 10 |
| `:core-database` | mapped | androidMain, commonMain, jvmMain | 3 | 91 |
| `:core-domain` | mapped | commonMain | 1 | 50 |
| `:desktopApp` | mapped | main | 1 | 2 |
| `:detekt-rules` | auxiliary production (outside app graph) | - | 0 | 0 |
| `:import-cli` | auxiliary production (outside app graph) | - | 0 | 0 |
| `:mcp-server` | mapped | main | 1 | 1 |
| `:mvi` | mapped | commonMain | 1 | 5 |
| `:mvi-consumer` | mapped | commonMain | 1 | 3 |
| `:pro` | conditional app production (-PwithPro=true) | main | 1 | 2 |
| `:scripts` | no production code | - | 0 | 0 |
| `:scripts:source-roots-fixtures` | no production code | - | 0 | 0 |
| `:scripts:source-roots-fixtures:ambiguous` | not mapped by decision | - | 0 | 0 |
| `:scripts:source-roots-fixtures:android` | not mapped by decision | - | 0 | 0 |
| `:scripts:source-roots-fixtures:javasonly` | not mapped by decision | - | 0 | 0 |
| `:scripts:source-roots-fixtures:jvm` | not mapped by decision | - | 0 | 0 |
| `:scripts:source-roots-fixtures:kmp` | not mapped by decision | - | 0 | 0 |
| `:shared` | mapped | androidMain, commonMain, jvmAndroidMain, jvmMain | 4 | 1428 |
| `:tools` | no production code | - | 0 | 0 |
| `:tools:unwritten-properties` | auxiliary production (outside app graph) | - | 0 | 0 |

| module | source set | root category | root | Kotlin files |
|---|---|---|---|---:|
| `:adr-core` | `commonMain` | `selector` | `adr-core/src/commonMain` | 4 |
| `:androidApp` | `debug` | `selector` | `androidApp/src/debug` | 5 |
| `:androidApp` | `main` | `selector` | `androidApp/src/main` | 15 |
| `:core-base` | `androidMain` | `selector` | `core-base/src/androidMain` | 2 |
| `:core-base` | `commonMain` | `selector` | `core-base/src/commonMain` | 5 |
| `:core-base` | `jvmMain` | `selector` | `core-base/src/jvmMain` | 3 |
| `:core-database` | `androidMain` | `selector` | `core-database/src/androidMain` | 2 |
| `:core-database` | `commonMain` | `selector` | `core-database/src/commonMain` | 85 |
| `:core-database` | `jvmMain` | `selector` | `core-database/src/jvmMain` | 4 |
| `:core-domain` | `commonMain` | `selector` | `core-domain/src/commonMain` | 50 |
| `:desktopApp` | `main` | `selector` | `desktopApp/src/main` | 2 |
| `:mcp-server` | `main` | `selector` | `mcp-server/src/main` | 1 |
| `:mvi` | `commonMain` | `selector` | `mvi/src/commonMain` | 5 |
| `:mvi-consumer` | `commonMain` | `selector` | `mvi-consumer/src/commonMain` | 3 |
| `:pro` | `main` | `conditional` | `pro/src/main/kotlin` | 2 |
| `:shared` | `androidMain` | `selector` | `shared/src/androidMain` | 64 |
| `:shared` | `commonMain` | `selector` | `shared/src/commonMain` | 1237 |
| `:shared` | `jvmAndroidMain` | `selector` | `shared/src/jvmAndroidMain` | 10 |
| `:shared` | `jvmMain` | `selector` | `shared/src/jvmMain` | 117 |

Auxiliary production roots are listed but deliberately excluded from the app package
graph. They are CLI, detekt-plugin and KSP-processor surfaces, not application ownership.

| module | source set | root | disposition |
|---|---|---|---|
| `:adr-cli` | `main` | `adr-cli/src/main/kotlin` | auxiliary production |
| `:detekt-rules` | `main` | `detekt-rules/src/main/kotlin` | auxiliary production |
| `:import-cli` | `main` | `import-cli/src/main/kotlin` | auxiliary production |
| `:tools:unwritten-properties` | `main` | `tools/unwritten-properties/src/main/kotlin` | auxiliary production |

## 2. Kotlin package graph

- 1616 Kotlin files in 11 modules;
  19 analyzed roots, 4 auxiliary roots,
  and 23 inventory modules.
- 260 declared packages, 16608 import statements,
  and 2048 unique package-to-package edges.
- 6981 imports name the project namespace;
  378 fully-qualified project references were detected;
  0 project imports did not resolve to a declared package.
- 2 package SCCs; the largest has 200 packages.
- 0 cluster SCCs; the largest has 0 clusters.
- 512 package references cross from core to feature;
  1012 cross between feature clusters.

A package SCC is a source-level cycle. It is not an argument for creating another Gradle
module, because it says nothing about public contracts, source-set reachability or runtime
bindings.

## Package fan-in

| in-edge count | out-edge count | package |
|---:|---:|---|
| 91 | 25 | `com.singularity.todo.feature.tasks.domain.model` |
| 77 | 0 | `com.singularity.todo.core.ids` |
| 76 | 0 | `com.singularity.todo.core.error` |
| 73 | 7 | `com.singularity.todo.core.ui` |
| 55 | 6 | `com.singularity.todo.feature.projects.domain.model` |
| 52 | 16 | `com.singularity.todo.feature.profile` |
| 45 | 12 | `com.singularity.todo.core.ui.components` |
| 44 | 4 | `com.singularity.todo.core.observability` |
| 41 | 0 | `com.singularity.todo.core.coroutines` |
| 41 | 16 | `com.singularity.todo.feature.tags` |
| 36 | 2 | `com.singularity.todo.core.ui.preview` |
| 33 | 11 | `com.singularity.todo.feature.notes` |
| 32 | 21 | `com.singularity.todo.core.database` |
| 32 | 0 | `com.singularity.todo.core.text` |
| 32 | 2 | `com.singularity.todo.core.ui.text` |

## Package-level candidate edges

These are package references grouped by cluster, with the source sets and platform labels
that constrain a possible extraction on each side. They are investigation candidates,
not proposed Gradle modules.

| kind | source | target | refs | files | source files constraints | target package source-set context |
|---|---|---|---:|---:|---|---|
| `core-to-feature` | `core.di` | `feature.ai` | 137 | 8 | :shared / androidMain,commonMain,jvmMain / android,common,jvm | :adr-core,:shared / commonMain / common |
| `core-to-feature` | `core.di` | `feature.tasks` | 40 | 6 | :shared / androidMain,commonMain,jvmMain / android,common,jvm | :core-domain,:shared / commonMain / common |
| `core-to-feature` | `core.di` | `feature.calendarSync` | 36 | 3 | :shared / androidMain,commonMain,jvmMain / android,common,jvm | :core-database,:shared / androidMain,commonMain,jvmMain / android,common,jvm |
| `core-to-feature` | `core.di` | `feature.projects` | 22 | 4 | :shared / androidMain,commonMain,jvmMain / android,common,jvm | :core-domain,:shared / commonMain / common |
| `core-to-feature` | `core.di` | `feature.notes` | 14 | 2 | :shared / commonMain / common | :core-domain,:shared / commonMain / common |
| `core-to-feature` | `core.di` | `feature.profile` | 13 | 9 | :shared / androidMain,commonMain,jvmMain / android,common,jvm | :shared / commonMain / common |
| `core-to-feature` | `core.di` | `feature.search` | 13 | 3 | :shared / commonMain / common | :shared / commonMain / common |
| `core-to-feature` | `core.di` | `feature.tags` | 13 | 2 | :shared / commonMain / common | :core-domain,:shared / commonMain / common |
| `core-to-feature` | `core.seed` | `feature.tasks` | 13 | 5 | :shared / commonMain / common | :core-domain,:shared / commonMain / common |
| `core-to-feature` | `core.di` | `feature.pomodoro` | 12 | 2 | :shared / androidMain,jvmMain / android,jvm | :shared / androidMain,commonMain,jvmMain / android,common,jvm |
| `core-to-feature` | `core.di` | `feature.reminders` | 11 | 4 | :shared / androidMain,commonMain,jvmMain / android,common,jvm | :shared / androidMain,commonMain,jvmMain / android,common,jvm |
| `core-to-feature` | `core.backup` | `feature.ai` | 10 | 3 | :shared / commonMain / common | :core-database,:shared / commonMain / common |
| `feature-to-feature` | `feature.agenda` | `feature.tasks` | 68 | 23 | :core-domain,:shared / androidMain,commonMain,jvmMain / android,common,jvm | :core-domain,:shared / commonMain / common |
| `feature-to-feature` | `feature.ai` | `feature.proposals` | 59 | 14 | :shared / commonMain / common | :core-domain,:shared / commonMain / common |
| `feature-to-feature` | `feature.ai` | `feature.tasks` | 50 | 14 | :shared / commonMain / common | :core-domain,:shared / commonMain / common |
| `feature-to-feature` | `feature.tasks` | `feature.projects` | 35 | 23 | :core-domain,:shared / commonMain / common | :core-domain,:shared / commonMain / common |
| `feature-to-feature` | `feature.tasks` | `feature.tags` | 34 | 27 | :core-domain,:shared / commonMain / common | :core-domain,:shared / commonMain / common |
| `feature-to-feature` | `feature.search` | `feature.tasks` | 32 | 15 | :shared / commonMain / common | :core-domain,:shared / commonMain / common |
| `feature-to-feature` | `feature.tasks` | `feature.checklist` | 31 | 14 | :shared / commonMain / common | :shared / commonMain / common |
| `feature-to-feature` | `feature.projects` | `feature.tasks` | 29 | 13 | :shared / commonMain / common | :core-domain,:shared / commonMain / common |
| `feature-to-feature` | `feature.tasks` | `feature.proposals` | 25 | 7 | :shared / commonMain / common | :core-domain,:shared / commonMain / common |
| `feature-to-feature` | `feature.proposals` | `feature.tasks` | 19 | 10 | :core-database,:core-domain,:shared / commonMain / common | :core-domain,:shared / commonMain / common |
| `feature-to-feature` | `feature.tasks` | `feature.agenda` | 19 | 9 | :core-domain,:shared / commonMain / common | :core-domain,:shared / commonMain / common |
| `feature-to-feature` | `feature.ai` | `feature.profile` | 18 | 18 | :shared / commonMain,jvmMain / common,jvm | :shared / commonMain / common |

Target context describes the packages named by the edge, not the exact files that expose
the referenced types. Source file counts and source-set constraints come from the files
that actually contain the reference.

## 3. Ownership, runtime and extraction evidence

### `core/*` ownership classification

This is an ownership reading of the audited tree, not a package rule. A cluster can contain both
neutral mechanics and feature-aware adapters; the note names the split that an extraction must
carry.

| `core/*` clusters | primary owner | why |
|---|---|---|
| `core.di` | composition root | Koin modules assemble feature and platform bindings; this is application wiring rather than reusable domain policy. |
| `core.sync`, `core.seed`, `core.wipe`, `core.refresh`, `core.work` | application orchestration | They schedule, seed, refresh or reset feature-owned state. Generic protocol mechanics can remain reusable inside the app, but feature participant lists are orchestration. #3507 and #3508 own the concrete splits. |
| `core.config`, `core.mcp`, `core.settings` | application orchestration | They expose application-wide configuration, tool or settings surfaces rather than a feature's domain contract. |
| `core.database` | feature-owned persistence in infrastructure | `:core-database` owns Room entities, DAOs, DAO-backed repositories and feature table mappings, including feature-named packages. Infrastructure ownership does not make the feature models neutral. |
| `core.backup`, `core.attachments`, `core.auth`, `core.appearance`, `core.billing`, `core.notifications` | feature-owned logic/support | Their behavior is shaped by a product feature or platform capability and should not be treated as generic just because the package is named `core`. |
| `core.search`, `core.tasks`, `core.reminders`, `core.schedule`, `core.llm`, `core.ai` | feature-owned logic | These packages carry feature-shaped contracts or workflows. #3506 owns the Search inversion; AI/LLM ownership still needs a dedicated boundary decision. |
| `core.linkpreview` | feature-owned support | Link preview is product behavior with network and persistence adapters, not a neutral primitive. |
| `core.repository`, `core.tree` | reusable neutral library with feature leaks | The generic repository/tree mechanics are reusable, but the profile dependency and Task/Project extension are feature knowledge. #3509 owns removing those leaks. |
| `core.coroutines`, `core.error`, `core.files`, `core.format`, `core.graph`, `core.ids`, `core.links`, `core.log`, `core.network`, `core.observability`, `core.platform`, `core.process`, `core.serialization`, `core.text`, `core.transport`, `core.version` | reusable neutral library | Their contracts describe storage, concurrency, formatting, transport, platform or observability primitives without naming a product feature. |
| `core.analytics`, `core.datastore`, `core.draft`, `core.emoji`, `core.security`, `core.ui` | reusable support library | They are app-wide support surfaces. `core.ui` is shared presentation infrastructure, while `core.draft`, `core.security` and `core.analytics` are ports/adapters rather than feature screens. |

### Runtime and generated relations

| relation | source of truth / owner | what the import graph cannot prove |
|---|---|---|
| Koin graph | `shared/src/commonMain/kotlin/com/singularity/todo/core/di/Modules.kt`, `core/di/*DiModule.kt`, feature `*DiModule.kt`, `PlatformModule.*.kt` | Constructor injection, `koinInject()` and `koinViewModel()` can bind types across packages without a source import from the composition root to every caller. Koin keys are runtime contracts. |
| Room/KSP | `core-database/src/commonMain/kotlin/com/singularity/todo/core/database/AppDatabase.kt`, entity/DAO files under `:core-database`, and KSP-generated implementations/migrations | Generated DAO implementations, `AppDatabase_Impl`, schema validation and migration helpers are not Kotlin source edges. Feature entities physically living in `:core-database` must remain visible to database ownership decisions. |
| Koin compile safety | `koin-compiler-plugin` and the source-level module factories it follows | Passing modules through runtime-computed collections can skip graph verification; a green lexical graph says nothing about that runtime composition. |
| reflection and platform lookup | `core/version` uses `Class.forName` for Android `BuildConfig`; `core/ui` documents class-name-based restore behavior | Reflection and generated class names do not become package imports and are not represented as dependency edges. |
| explicit string/registry dispatch | `core/sync/HandlerRegistry.kt`, `feature/nav/deeplink/DeepLinkRegistry.kt`, `feature/genui/render/ComponentRegistry.kt`, cross-profile registries | Registry keys and names can connect owners without a direct import of the selected implementation. The graph can see the registry owner, not every registered target. |
| conditional `:pro` variant | `:androidApp -> :pro` declaration; `:pro` production roots from the Gradle model requested with `-PwithPro=true` | The ordinary affected-test inventory excludes `:pro`. The report includes its production roots for the package graph and labels them conditional; it does not claim every build configuration enables them. |

### Candidate cuts and missing evidence

No viable Gradle module cut is asserted here. The package graph is not sufficient to choose one:

- the current package SCC still joins a large part of `:shared`, so extracting one package edge
  would not produce an acyclic module boundary;
- package candidates do not establish which feature types are public entry points or who owns
  their lifecycle;
- Koin bindings and Room/KSP generated types create runtime relationships that are outside the
  import graph;
- `:shared` package candidates span `commonMain`, `androidMain`, `jvmAndroidMain` and `jvmMain`, so
  a module cut must prove source-set and platform compatibility;
- the conditional `:pro` variant adds a production configuration that must be checked separately
  from the default app graph.

The decision prerequisites form this DAG; none of these nodes can be skipped to claim a viable
module cut:

```text
#3506 search ownership --+
#3507 sync/seed split ---+
#3508 profile reset -----+--> explicit feature entry points
#3509 repository/tree ---+                 |
#3511 settings host -----+                 v
                         source-set/platform compatibility
                                           |
                                           v
                  Koin/Room/KSP migration and ownership plan
                                           |
                                           v
                         candidate Gradle module cut
```

The package-level candidates above are therefore evidence for those decisions, not a proposed
module graph.

## 4. Declared Gradle project dependencies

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
- `analysis.md` - the hand-written ownership/runtime input rendered above.
