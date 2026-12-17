# The test fixtures in the production source sets — the inventory

**Status:** investigation record. It answers #3554 (parent #3553): what is under
`shared/src/commonMain/kotlin/com/singularity/todo/test/fakes/`, who consumes it,
which source set each consumer can reach, and what the move would look like.
Nothing here is implemented — #3554 is an investigation, and the move is a follow-up.

The decision that put these files in `commonMain` is
[`2026-09-09-preview-with-koin-helper`](../decisions/2026-09-09-preview-with-koin-helper.md):
Compose previews construct ViewModels without Koin, so the collaborators they need
have to be reachable from a production source set. The file that moved the sync
server out is
[`2026-12-16-the-shared-sync-server-lives-in-a-fixture-module`](../decisions/2026-12-16-the-shared-sync-server-lives-in-a-fixture-module.md).

## How the facts were obtained

Every consumer was found by **import**, not by name: a scan of every `.kt` file in
`shared/`, `desktopApp/`, `androidApp/`, `mcp-server/`, `core-domain/`, `core-database/`
and `core-base/` for `import com.singularity.todo.test.fakes.…`, bucketed by the source
set the importing file lives in. A KDoc mention is not an import, and the difference
matters here: three production files mention a fake in prose and import none.

Source sets are classified as:

| Class | Meaning |
|---|---|
| **production** | compiled into a shipped artefact — `commonMain`, `jvmMain`, `androidMain`, `androidApp/src/main`, `desktopApp/src/jvmMain`, `mcp-server/src/main` |
| **debug** | compiled into the debug variant only — `androidApp/src/debug` |
| **test** | `commonTest`, `jvmTest`, `androidHostTest`, `src/test`, `jvmTest` |

## The headline

Thirty-six files, about ten thousand lines, live in one production source set. After
the sync server moved out (issue 2686), **exactly two production source sets import
anything from that package**:

| Consumer | Imports | Class |
|---|---|---|
| `shared/src/androidMain/kotlin/com/singularity/todo/test/stubs/TestOnboardingModule.android.kt` | `FakeOnboardingSettingsRepository` | production — ships in every Android build, release included |
| `androidApp/src/debug/kotlin/com/singularity/todo/debug/TagsOverlayHostActivity.kt` | `FakeClock`, `FakeProfileAwareCurrentUser`, `FakeTagsRepository` | debug — ships in the debug APK only |

Two findings follow from that, and they are the two the plan rests on.

**No Compose preview imports a fake.** The two preview files that mention the package
do so in KDoc, and they say what they did instead:

```
shared/src/commonMain/kotlin/com/singularity/todo/feature/profile/preview/ProfilePreviewSamples.kt
    /** Minimal [Profile] for @Preview composables — replaces
     *  [com.singularity.todo.test.fakes.FakeProfileRepository]. */
```

The previews under `shared/src/commonMain/**/preview/` and `feature/*/preview/` build
their state from dedicated preview collaborators (`PreviewProfileRepository`, the
`Preview*` helpers next to each screen). The justification of the 2026-09-09 ADR is
therefore **spent**: it no longer covers a single file in the package. That is why the
bulk move is possible at all, and it is why this inventory does not have a
"preview collaborators must stay" section — the list is empty.

**The MCP server imports nothing.** `mcp-server/src` has no importer of the package
at all, so the MCP artefact carries the fixtures only through `:shared`'s own jar.

## The inventory, file by file

Consumer counts are the number of importing files per source set. "kit" means the
file's declarations are used only by other files of the same package.

| File | Decl. | Consumers | Class | Disposition |
|---|---|---|---|---|
| `FakeRepositories.kt` | 36 | `commonTest` 281, `jvmTest` 290, `desktopApp` 41, `androidApp/debug` 2, `androidHostTest` 1, `androidMain` 1 | production + test | **Move** — split the one production consumer (`FakeOnboardingSettingsRepository`) out of the package first |
| `FakeAppDatabase.kt` | 42 | `jvmTest` 26, `commonTest` 6, `desktopApp` 3 | test | **Move** |
| `FakeClock.kt` | 1 | `commonTest` 56, `jvmTest` 42, `desktopApp` 53, `androidApp/debug` 1 | production (debug) + test | **Move**; the debug consumer gets a small local clock |
| `CommonFakes.kt` | 4 | `commonTest` 21, `jvmTest` 14, `desktopApp` 11 | test | **Move** |
| `TestUsers.kt` | 1 | `commonTest` 32, `jvmTest` 14, `desktopApp` 11 | test | **Move** |
| `FakeUnitOfWork.kt` | 1 | `jvmTest` 39, `commonTest` 13, `desktopApp` 2 | test | **Move** — see #3558, the KDoc has to say it is pass-through |
| `FakeProposalRepository.kt` | 1 | `commonTest` 15, `jvmTest` 9, `desktopApp` 1 | test | **Move** |
| `FakeTimeTrackingRepository.kt` | 1 | `commonTest` 11, `jvmTest` 9 | test | **Move** |
| `RecordingCrashReportingPort.kt` | 1 | `commonTest` 10, `jvmTest` 6, `androidApp/test` 2, `desktopApp` 1 | test | **Move** |
| `MapFileSystem.kt` | 1 | `commonTest` 9, `jvmTest` 7, `androidHostTest` 1 | test | **Move** |
| `FakeIdGenerator.kt` | 2 | `commonTest` 8, `jvmTest` 5, `desktopApp` 3 | test | **Move** |
| `FakeSearchTextIndex.kt` | 1 | `commonTest` 7, `jvmTest` 1, `desktopApp` 2 | test | **Move** |
| `FakeReadSnapshot.kt` | 1 | `jvmTest` 7 | test | **Move** |
| `FakeSecureStorage.kt` | 1 | `commonTest` 2, `jvmTest` 2, `androidHostTest` 1 | test | **Move** |
| `FakeDeviceKeyStore.kt` | 1 | `commonTest` 1, `jvmTest` 2 | test | **Move** |
| `FakeNotifier.kt` | 1 | `commonTest` 3, `jvmTest` 2 | test | **Move** |
| `FakeReminderScheduler.kt` | 1 | `commonTest` 3 | test | **Move** |
| `FakeDateGroupingSettingsRepository.kt` | 1 | `commonTest` 3 | test | **Move** |
| `AgendaSeed.kt` | 2 | `commonTest` 2, `desktopApp` 1 | test | **Move** |
| `ArchiveCryptoGolden.kt` | 5 | `commonTest` 4 | test | **Move** |
| `FakeChatConversationRepository.kt` | 1 | `commonTest` 1 | test | **Move** |
| `FakeTextGen.kt` | 1 | `commonTest` 1, `jvmTest` 1, `desktopApp` 2 | test | **Move** |
| `FakeRefreshDependencies.kt` | 3 | `desktopApp` 6, `jvmTest` 5 | test | **Move** |
| `FakeDependencyValidator.kt` | 1 | `desktopApp` 1 | test | **Move** |
| `FakeTaskReads.kt` | 1 | kit | test | **Move** with the kit |
| `FakeTaskSeriesMutations.kt` | 1 | kit | test | **Move** with the kit |
| `FakeTaskSeriesWrites.kt` | 1 | kit | test | **Move** with the kit |
| `FakeTaskTagWrites.kt` | 1 | kit | test | **Move** with the kit |
| `FakeTaskWrites.kt` | 1 | kit | test | **Move** with the kit |
| `FakeWriteBoundary.kt` | 2 | kit | test | **Move** with the kit |
| `InMemoryStore.kt` | 1 | kit | test | **Move** with the kit |
| `FakeCurrentUser.kt` | 1 | kit | test | **Move** with the kit |
| `FakeKnowledgeArticles.kt` | 2 | kit | test | **Move** with the kit |
| `FakeTextMatch.kt` | 1 | kit | test | **Move** with the kit |
| `NoSuchFileException.kt` | 1 | kit | test | **Move** with the kit |
| `FakePomodoroAlarmScheduler.kt` | 1 | **none** | **dead** | **Delete** — no consumer anywhere; the only other mention is the KDoc of the production `PomodoroScheduler` interface, which names a class that nothing uses |

`SharedSyncServer.kt` is not in the table: it left `commonMain` in #2686 and now lives
in `:shared-test-fixtures`.

### Dead code, checked rather than assumed

One file is dead: `FakePomodoroAlarmScheduler.kt`. `FakePomodoroScheduler` is declared
there and referenced nowhere except its own KDoc and the KDoc of the production
`PomodoroScheduler` interface. Every other file in the package has at least one
importer, or is used by another file of the package that is.

### The two production consumers, and what they cost

**`shared/src/androidMain` — `TestOnboardingModule.android.kt`.** The E2E build binds
an onboarding repository whose tour is already seen. It wraps
`FakeOnboardingSettingsRepository(initialSeenVersion = …)`. This is the one consumer
that puts a fake into a release Android artefact. The smallest fix is to give the E2E
module its own tiny `OnboardingSettingsRepository` — the fake's only used behaviour is
`seenSpotlightVersion` and `markSpotlightSeen`, and the wrapper already replaces the
only behaviour the E2E build does not want (`resetSpotlight`). After that, the file
holds no fake at all.

**`androidApp/src/debug` — `TagsOverlayHostActivity.kt`.** The debug overlay renders
tags over the app; it uses `FakeClock`, `FakeProfileAwareCurrentUser` and
`FakeTagsRepository`. The debug variant is not a release artefact, so this is not a
leak of the same kind — but the overlay is a *product* of the debug build, and the
fake it draws from is a shipped-in-debug copy of a test double with 4609 lines of
state. The overlay wants a fixed clock, a fixed user and a small tag list: three local
implementations replace three package imports, and the debug build stops carrying the
whole fake repository.

## What the toolchain actually supports

Pinned: **Kotlin 2.4.10**, **Gradle 9.9.1**, KMP with `jvm` and `android` targets,
Android Gradle Plugin as pinned in `gradle/libs.versions.toml`.

Three facts were **measured**, not inferred (the measurement is recorded in the ADR
of #2686 and repeated here, because the whole plan rests on it):

1. **A `testFixtures` source set inside `:shared` publishes nothing.** The KMP plugin
   folds it into the target's *test* compilation ("Kotlin Source Set 'testFixtures' is
   included to 'test' compilation of 'jvm' target"). `dependsOn(commonMain)` is refused
   outright ("can't depend on 'commonMain' as they are from different Source Set
   Trees"), and the repository's own source-roots collector refuses the shape too:
   a source set is either production code or test code, and the inventory has one flag
   for it.
2. **A cross-project consumer cannot see it.** With that source set in place,
   `:desktopApp:compileTestKotlin` failed with "Unresolved reference
   'SharedSyncServer'": the cross-project consumer resolves the production variant and
   nothing else.
3. **A separate module works.** `:shared-test-fixtures` (plain JVM) depends on
   `:shared`'s production jar; `:shared:jvmTest` and `:desktopApp:test` depend on the
   fixture jar. Gradle accepts the graph, the task graph stays one-way, and both test
   compilations pass. `java-test-fixtures` is not an alternative: it is a plugin of the
   `java` plugin, and `:shared` is an Android Multiplatform library — the JVM world's
   mechanism does not reach a KMP project whose consumers are a JVM project and an
   Android application.

### The constraint the inventory exposes

The fixture module of #2686 is a **JVM** module, and the consumer table shows who it
cannot reach yet:

| Consumer source set | Fixture module as it is | What it needs |
|---|---|---|
| `:shared:jvmTest` | reachable (the fixture module's jar) | — |
| `:desktopApp:test` | reachable (the fixture module's jar) | — |
| `:shared:commonTest` (121 files) | **not reachable** — a JVM class is invisible to common code | a **KMP** fixture module with a `commonMain` |
| `:shared:androidHostTest` (3 files) | **not reachable** — no JVM variant for an Android source set | an `android` target in the fixture module |

So the bulk move has a precondition the narrow #2686 move did not have:
**`:shared-test-fixtures` has to become a KMP module** (`commonMain` + `jvm` +
`android`), with `:shared` declaring it in `commonTest` and `androidHostTest`.
That is the smallest configuration that serves every consumer, and it is the one the
plan below names. Converting the module is a mechanical step of its own and belongs to
the follow-up slice, not to this investigation.

## The proposed source-set and dependency graph

```
                 ┌──────────────────────────────────────────┐
                 │ :shared-test-fixtures  (KMP: commonMain, │
                 │                    jvm, android)         │
                 │  holds everything that was under          │
                 │  shared/src/commonMain/**/test/fakes/     │
                 └───────────────┬──────────────────────────┘
                                 │ (depends on :shared's *main*)
   ┌─────────────────────────────┼──────────────────────────────┐
   │                             │                              │
   ▼                             ▼                              ▼
:shared:commonTest          :shared:jvmTest            :desktopApp:test
:shared:androidHostTest     :shared:androidHostTest
```

The arrow points one way: the fixture module compiles against `:shared`'s production
jar, and `:shared`'s **test** compilations compile against the fixture module. No
production source set of `:shared`, `:desktopApp`, `:androidApp` or `:mcp-server`
declares a dependency on the fixture module.

Exact Gradle changes the follow-up slices make:

```kotlin
// :shared-test-fixtures/build.gradle.kts — from plain JVM to KMP
plugins { kotlin("multiplatform") }
kotlin {
    jvm()
    androidTarget()
    sourceSets {
        commonMain.dependencies {
            implementation(project(":shared"))
            implementation(project(":core-database"))
        }
    }
}

// :shared/build.gradle.kts
commonTest.dependencies { implementation(project(":shared-test-fixtures")) }
androidHostTest.dependencies { implementation(project(":shared-test-fixtures")) }
jvmTest.dependencies { implementation(project(":shared-test-fixtures")) }

// :desktopApp/build.gradle.kts
testImplementation(project(":shared-test-fixtures"))
```

The package name stays `com.singularity.todo.test.fakes`, so no test import changes.
The `:shared` module keeps its own production jar free of the package: the fixture
module depends on `:shared`, not the other way round.

## Proving the boundary from the artefacts

A source-set rule proves the *source* is clean; it does not prove the *artefact* is
clean. Both are needed, and the artefact side is the one that catches a leak nobody
thought about — a source set wired into the release variant by accident, a transitive
`api` dependency, a fat jar that packages the fixture jar because it is on the runtime
classpath.

**This is the plan, not a delivered gate.** The inspection below is slice D of the
plan at the end of this document, and it lands *after* slice A has freed the two
remaining production consumers: while the E2E onboarding module and the debug tags
overlay still import from the package, an inspection of the real artefacts would fire
on documented consumers rather than on leaks. A detector that reports known cases is
a detector whose clean answer means nothing — so the artefact side waits for the tree
it is meant to read.

The artefact tasks, per shipped surface:

| Surface | Task | Artefact |
|---|---|---|
| Android library | `:shared:bundleAndroidMainAar` | `shared/build/outputs/aar/*.aar` → `classes.jar` |
| Android app | `:androidApp:assembleRelease` | `androidApp/build/outputs/apk/release/*.apk` → `classes*.dex` |
| Desktop | `:desktopApp:createDistributable` | `desktopApp/build/compose/binaries/main/app/*/lib/*.jar` |
| MCP | `:mcp-server:installDist` | `mcp-server/build/install/*/lib/*.jar` |
| JVM (`:shared`) | `:shared:jvmJar` | `shared/build/libs/shared-jvm-*.jar` |

The inspection is one question: *does the artefact carry a class under
`com/singularity/todo/test/fakes/`?* A jar answers it with `unzip -l`, an AAR with one
more `unzip -p … classes.jar | unzip -l -`, and a dex answers it with
`dexdump`/`strings` over `classes.dex` (the package path survives into the dex as the
type descriptor `Lcom/singularity/todo/test/fakes/…;`).

**The check has to fail on a deliberately included class.** A leak detector that has
never been shown a leak is a detector of nothing: the verification is to add one
fixture class to a production source set on purpose, rebuild, and see the inspection
report it. That negative control is what makes the positive result mean something.

## What is left for the follow-up slices

| Slice | Work |
|---|---|
| A | Free the two production consumers: the E2E onboarding module and the debug tags overlay get their own small collaborators, and `FakePomodoroAlarmScheduler.kt` is deleted |
| B | Convert `:shared-test-fixtures` to a KMP module and wire `commonTest`/`androidHostTest` to it |
| C | Move the remaining fakes, in dependency order (the kit first, then the repositories), keeping the package name |
| D | The artefact inspection as a gate, with the negative control kept in the gate's own test |

Nothing in slices A–D changes a public repository contract, a sync protocol or a
production behaviour. The fixtures keep their semantics; only their source set moves.

## Links

- #3553 (parent), #3554 (this investigation), #2686 (the sync server extraction)
- ADR `2026-09-09-preview-with-koin-helper` — the decision this inventory supersedes
  for the files it covers
- ADR `2026-12-16-the-shared-sync-server-lives-in-a-fixture-module` — the module, and
  the measurements above
- `shared/src/jvmTest/kotlin/com/singularity/todo/arch/SharedSyncServerStaysOutOfShippedArtefactsTest.kt`
  — the source-set gate of #2686
