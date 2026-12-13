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
