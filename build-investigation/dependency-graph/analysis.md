### Where the tree stands after the ownership refactors

This reading is taken on the tree at the pinned revision named by the report, after
the four ownership refactors landed: search (#3506), seed composition (#3507),
profile content reset (#3508) and repository/tree (#3509). Those four changes
moved code between packages inside `:shared`; none of them moved code between
Gradle modules. The module graph is therefore still the one the inventory
reported before them, and the question this analysis has to answer is the one
those changes leave open: is a new Gradle module justified by anything that is
left.

The modules that exist now, and what each one owns:

| module | owns | source sets |
|---|---|---|
| `:core-base` | platform facts and the port interfaces the adapters implement | `commonMain`, `androidMain`, `jvmMain` |
| `:core-domain` | neutral domain contracts, including the search vocabulary (`core.search`) and the task/project models | `commonMain` (+ `commonTest`) |
| `:core-database` | Room entities, DAOs, KSP-generated implementations, the schema and the migrations | `commonMain`, `androidMain`, `jvmMain` |
| `:mvi` | the reusable MVI runtime (`MviViewModel`, `EventBus`, `MviIntent`/`MviEvent`) | `commonMain` (+ tests) |
| `:adr-core` | the ADR-writing core, used by `:adr-cli` | `commonMain` |
| `:shared` | everything else: `core/*`, `feature/*`, `application/*`, `bootstrap/*`, `preview/*`, `shell/*` | `commonMain`, `androidMain`, `jvmMain`, `jvmAndroidMain` |
| `:adr-cli`, `:import-cli`, `:mcp-server`, `:pro` | command line and server front ends over `:shared` (and `:adr-core`) | `main`/JVM |
| `:mvi-consumer` | the fixture that proves `:mvi` reusable outside the application | `commonMain` (+ tests) |
| `:androidApp`, `:desktopApp` | the application shells | Android / JVM |

`:shared` holds 1434 Kotlin files, `:core-domain` 50 and `:core-database` 92. The
resolved project dependency graph is acyclic: `:core-base` under `:adr-core` under
`:shared` under the CLIs and the two shells, and `:core-domain` under
`:core-database` under `:shared`.

The graph above is the *resolved* one, not the declared one. It was read off the
compile classpaths of the real configurations — `jvmCompileClasspath` for the
multiplatform modules, `compileClasspath` for the JVM front ends,
`debugCompileClasspath` for the Android shell — and every project component those
configurations resolve is a project that compiles into the consumer's own
compilation. The declared table in `gradle-project-dependencies.tsv` is the other
projection: it records what the build files *say*, including the `detektPlugins`
edges that never reach a classpath.

One property of the tree constrains every future cut: packages are **split across
modules**. `core.ids`, `core.text`, `core.emoji`, `core.search`,
`feature.tasks.domain.model`, `feature.projects.domain.model` and others have
files in `:core-domain` *and* in `:shared`, and `core.platform` exists in both
`:core-base` and `:shared`. A module boundary that falls inside such a package
cannot be drawn without splitting the package itself, which is a source change and
not a build-graph change.

### `core/*` ownership classification

This is an ownership reading of the audited tree, not a package rule. A cluster can contain both
neutral mechanics and feature-aware adapters; the note names the split that an extraction must
carry.

| `core/*` clusters | primary owner | why |
|---|---|---|
| `core.di` | composition root | Koin modules assemble feature and platform bindings; this is application wiring rather than reusable domain policy. |
| `core.sync`, `core.seed`, `core.wipe`, `core.refresh`, `core.work` | application orchestration | They schedule, seed, refresh or reset feature-owned state. The seed *mechanics* (`core/seed`) are still there, but the composition that names the features moved to `bootstrap/` in #3507; `core/wipe` kept only the neutral `ContentResetter` contract while the participant list and the ordering moved to `application/profile` in #3508. |
| `core.config`, `core.settings` | application orchestration | They expose application-wide configuration or settings surfaces rather than a feature's domain contract. The MCP tool catalog is no longer a `core` package: the catalog is `feature/ai/McpToolCatalog.kt`, and the only `core` MCP file left is the JVM-only `core/mcp/McpServerCommandProvider.kt`. |
| `core.database` | feature-owned persistence in infrastructure | The package is gone from `:shared`: `:core-database` owns Room entities, DAOs, DAO-backed repositories and feature table mappings, including feature-named packages. Infrastructure ownership does not make the feature models neutral. |
| `core.backup`, `core.attachments`, `core.auth`, `core.appearance`, `core.billing`, `core.notifications` | feature-owned logic/support | Their behavior is shaped by a product feature or platform capability and should not be treated as generic just because the package is named `core`. |
| `core.tasks`, `core.reminders`, `core.schedule`, `core.llm`, `core.ai` | feature-owned logic | These packages carry feature-shaped contracts or workflows. The search inversion (#3506) removed `core.search` from `:shared`: the index contract now speaks in the search feature's models, and the neutral FTS vocabulary lives in `:core-domain`. The AI/LLM packages still hold the neutral tool-call vocabulary (`core/llm/ToolCallSummary.kt`) beside the feature-shaped agent contracts. |
| `core.linkpreview` | feature-owned support | Link preview is product behavior with network and persistence adapters, not a neutral primitive. |
| `core.repository`, `core.tree` | reusable neutral library | The feature leaks are gone after #3509: `core/tree` holds the ancestor walk and nothing else, and `core/repository` speaks a neutral `CurrentUserContext` port instead of naming the Profile feature. Both are now genuinely neutral. |
| `core.coroutines`, `core.error`, `core.files`, `core.format`, `core.graph`, `core.ids`, `core.links`, `core.log`, `core.network`, `core.observability`, `core.platform`, `core.process`, `core.serialization`, `core.text`, `core.transport`, `core.version` | reusable neutral library | Their contracts describe storage, concurrency, formatting, transport, platform or observability primitives without naming a product feature. |
| `core.analytics`, `core.datastore`, `core.draft`, `core.emoji`, `core.security`, `core.ui` | reusable support library | They are app-wide support surfaces. `core.ui` is shared presentation infrastructure, while `core.draft`, `core.security` and `core.analytics` are ports/adapters rather than feature screens. |

### Runtime and generated relations

| relation | source of truth / owner | what the import graph cannot prove |
|---|---|---|
| Koin graph | `shared/src/commonMain/kotlin/com/singularity/todo/core/di/Modules.kt`, `core/di/*DiModule.kt`, `feature/*/*DiModule.kt`, `application/di/ApplicationDiModule.kt`, `PlatformModule.*.kt` | Constructor injection, `koinInject()` and `koinViewModel()` can bind types across packages without a source import from the composition root to every caller. Koin keys are runtime contracts. |
| Room/KSP | `:core-database`'s `AppDatabase.kt`, entity/DAO files, and KSP-generated implementations/migrations | Generated DAO implementations, `AppDatabase_Impl`, schema validation and migration helpers are not Kotlin source edges. Feature entities physically living in `:core-database` must remain visible to database ownership decisions, and a module that wants to speak about backup payloads must speak about those entities. |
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

The refactors above closed the ownership questions that the previous inventory listed as
prerequisites; what remains open is the module question itself:

```text
#3506 search ownership --+
#3507 sync/seed split ---+
#3508 profile reset -----+--> ownership settled inside :shared
#3509 repository/tree ---+                 |
                         source-set/platform compatibility
                                           |
                                           v
                  Koin/Room/KSP migration and ownership plan
                                           |
                                           v
                         candidate Gradle module cut
```

The package-level candidates above are therefore evidence for a module decision, not a proposed
module graph. A candidate cut is only real when it has a consumer outside its current owner, a
closed dependency closure, and a measured reason to exist; the ADR that answers this names the
candidates it examined and the ones it rejected.
