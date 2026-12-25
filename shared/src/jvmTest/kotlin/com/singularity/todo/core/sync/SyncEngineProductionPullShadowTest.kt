@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.core.sync

import com.singularity.todo.core.auth.AuthRepository
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.coroutines.testScope
import com.singularity.todo.core.di.syncEngine
import com.singularity.todo.core.ids.IdGenerator
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.core.observability.NoOpCrashReportingPort
import com.singularity.todo.core.platform.DeviceMetadata
import com.singularity.todo.core.serialization.StableJson
import com.singularity.todo.core.sync.work.FakeHlcFactory
import com.singularity.todo.core.sync.work.FakeSyncWorkScheduler
import com.singularity.todo.core.sync.work.SyncWorkScheduler
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.test.fakes.FakeTaskRepository
import com.singularity.todo.test.fakes.TestUsers
import com.singularity.todo.test.helpers.MutableClock
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Tag
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Clock
import kotlin.time.Instant

// ── fixtures ─────────────────────────────────────────────────────────────────────
//
// Top level on purpose: a nested class cannot reach its outer class's companion
// members, and the alternative — a fixture reachable only from inside the class —
// is a fixture the next reader has to look for.

private val SCOPE = SyncScope("owner-shadow", "profile-1")
private val ENTITY_ID = TaskId.fromString("entity-1")
private const val PATCH_ID = "p1"
private const val SERVER_TITLE = "title from the server"
private const val SERVER_TITLE_BEFORE = "title from the server, before the other device"
private const val SERVER_TITLE_NOW = "title from the server, now"
private const val LOSING_TITLE = "title this device lost"

/** A task document as the server holds it. */
private fun serverDocument(title: String): String =
    StableJson.encodeToString(
        Task(
            id = ENTITY_ID,
            title = title,
            userId = TestUsers.DEFAULT,
            createdAt = Instant.fromEpochMilliseconds(0),
            updatedAt = Instant.fromEpochMilliseconds(0),
        ),
    )

/** The task as this device holds it while its edit is in flight. */
private fun localTask(title: String): Task =
    Task(
        id = ENTITY_ID,
        title = title,
        userId = TestUsers.DEFAULT,
        createdAt = Instant.fromEpochMilliseconds(0),
        updatedAt = Instant.fromEpochMilliseconds(0),
    )

/** A task event carrying the server's document. */
private fun taskEvent(document: String) =
    syncEvent {
        serverLsn = 10L
        entityId = ENTITY_ID.value
        entityType = DocType.Task
        profileId = SCOPE.profileId
        data = StableJson.parseToJsonElement(document).jsonObject
    }

/**
 * The pull's shadow, wired the way production wires it (#2241).
 *
 * ## The defect this file exists for
 *
 * The production graph built its own `PullPhase` and left the shadow out of it. The
 * shadow parameter was nullable with a default, so the omission compiled, and the
 * pull silently skipped the shadow refresh: the next push diffed against an empty
 * base, and a lost-race revert restored a document the server had already replaced.
 *
 * Every test still passed, because every test built its own engine with the shadow
 * wired — the wiring that was missing was the production one.
 *
 * ## What this file does that the old tests did not
 *
 * It drives the **production composition path**: the same `Scope.syncEngine()` the
 * production DI module calls, with the collaborators it resolves from the graph. A
 * test that builds its own `PullPhase` proves nothing about production — that is
 * exactly the gap the defect lived in.
 *
 * The guard that keeps it that way is `PullPhaseShadowWiringTest`: the shadow is a
 * required parameter now, so leaving it out is a compile error, and the guard reads
 * the production source to say so as well.
 */
@Tag("fast")
class SyncEngineProductionPullShadowTest {
    // ── the pull writes the server's document into the shadow ─────────────────────

    @Test
    fun `the production pull phase writes the server's document into the shadow`() =
        runTest {
            val graph = productionGraph(this, pullEvents = listOf(taskEvent(serverDocument(SERVER_TITLE))))
            val document = serverDocument(SERVER_TITLE)
            graph.registerTaskHandler()

            val result = graph.engine.pullPhase.pull(SCOPE, sinceLsn = 0)

            assertEquals(1, result.getOrThrow().applied, "the event was not applied: $result")
            val row =
                graph.shadow.state(
                    SCOPE.ownerId,
                    SCOPE.profileId,
                    DocType.Task.key,
                    ENTITY_ID.value,
                )
            assertNotNull(
                row,
                "the production pull left no shadow: the next push would diff against " +
                    "an empty base, and a lost-race revert would restore nothing",
            )
            assertEquals(
                document,
                row.confirmedJson,
                "the shadow must hold the document the server sent",
            )
            graph.close()
        }

    @Test
    fun `the shadow is created for an entity this device never pushed`() =
        runTest {
            // The other half of the same defect: an entity the server holds and this
            // device never pushed has no shadow at all, so the first push diffs
            // against nothing and sends the whole row as if the server were empty.
            val graph = productionGraph(this, pullEvents = listOf(taskEvent(serverDocument(SERVER_TITLE))))
            graph.registerTaskHandler()

            graph.engine.pullPhase.pull(SCOPE, sinceLsn = 0)

            val row =
                graph.shadow.state(
                    SCOPE.ownerId,
                    SCOPE.profileId,
                    DocType.Task.key,
                    ENTITY_ID.value,
                )
            assertNotNull(
                row,
                "an entity this device never pushed must still get a shadow, so the " +
                    "first push diffs against what the server holds",
            )
            assertEquals(0, row.serverVersion, "the server confirmed no version of this row")
            graph.close()
        }

    // ── the consequence: a lost race restores the server's CURRENT document ──────

    @Test
    fun `a later lost race returns the row to the server's current document, not to a stale shadow`() =
        runTest {
            // The chain the missing shadow broke:
            //
            //   the server held D1, and this device had a queued edit on top of it;
            //   another device pushed D2, and this device pulled D2 — which must land
            //   in the shadow;
            //   this device's edit then lost the race, and the revert restores what
            //   the shadow says the server holds.
            //
            // With the shadow unwired, the pull left D1 in the shadow, and the revert
            // restored D1 — a document the server had already replaced.
            val graph = productionGraph(this, pullEvents = listOf(taskEvent(serverDocument(SERVER_TITLE_NOW))))
            graph.registerTaskHandler()
            graph.raceInProgress(serverDocument(SERVER_TITLE_BEFORE))

            graph.engine.pullPhase.pull(SCOPE, sinceLsn = 0)

            val settled =
                graph.shadow.state(
                    SCOPE.ownerId,
                    SCOPE.profileId,
                    DocType.Task.key,
                    ENTITY_ID.value,
                )!!
            assertEquals(
                serverDocument(SERVER_TITLE_NOW),
                settled.confirmedJson,
                "the pull must leave the server's current document in the shadow",
            )

            // The server refuses this device's edit: every field lost to a newer one.
            graph.api.pushResponses.addLast(
                BatchPushResponse(listOf(PatchResult(patchId = PATCH_ID, ok = true, lost = true))),
            )
            graph.engine.push().getOrThrow()

            assertEquals(
                SERVER_TITLE_NOW,
                graph.tasks.tasks.value[ENTITY_ID.value]
                    ?.title,
                "the lost race restored a document the server had already replaced",
            )
            graph.close()
        }

    // ── the production composition path ───────────────────────────────────────────

    /**
     * The production graph, with the collaborators the production DI resolves.
     *
     * The engine comes from `Scope.syncEngine()` — the function the production
     * module calls — so a collaborator left out of it is missing here exactly as it
     * would be in the application.
     */
    private fun productionGraph(
        testScope: TestScope,
        pullEvents: List<SyncEvent> = emptyList(),
    ): Graph {
        val clock = MutableClock()
        val engineScope = testScope(testScope.backgroundScope)
        val auth =
            FakeSyncAuthRepository(
                Session.SignedIn(UserId(SCOPE.ownerId), "t@x.com", "access", "refresh"),
            )
        val api = FakeSyncApiClient(pullEvents = pullEvents)
        val shadow = FakeSyncShadowDao()
        val outbox = FakeSyncOutboxDao()
        val tasks = FakeTaskRepository()
        val writer = fakeSyncDocumentWriter(tasks = tasks)
        val koin =
            koinApplication {
                modules(
                    module {
                        single<SyncApiClient> { api }
                        single<AuthRepository> { auth }
                        single<SyncStateRepository> { FakeSyncStateRepository() }
                        single<SyncScopeProvider> { FakeSyncScopeProvider(SCOPE) }
                        single<SyncOutboxDao> { outbox }
                        single<SyncDeadLetterDao> { FakeSyncDeadLetterDao() }
                        single<SyncShadowDao> { shadow }
                        single<IdGenerator> { SequentialIdGenerator() }
                        single<SyncPatchBuilder> { productionPatchBuilder(shadow) }
                        single { writer }
                        single<AutoCloseableCoroutineScope> { engineScope }
                        single<HlcFactory> { FakeHlcFactory() }
                        single<PatchRetryPolicy> { SyncWorkBudget.patchRetryPolicy }
                        single<CrashReportingPort> { NoOpCrashReportingPort() }
                        single<Clock> { clock }
                        single<SyncWorkScheduler> { FakeSyncWorkScheduler() }
                        single<DeviceIdProvider> {
                            object : DeviceIdProvider {
                                override suspend fun getOrInitDeviceId(): String = "device-1"
                            }
                        }
                        single<DeviceMetadata> {
                            object : DeviceMetadata {
                                override val platform: DevicePlatform = DevicePlatform.Desktop
                                override val deviceName: String = "test device"
                            }
                        }
                        single<SyncDeviceApi> {
                            object : SyncDeviceApi {
                                override suspend fun registerDevice(registration: DeviceRegistration) = Unit

                                override suspend fun listDevices(): DeviceRegistrySnapshot =
                                    DeviceRegistrySnapshot(emptyList())

                                override suspend fun deleteDevice(deviceId: String): Boolean = true
                            }
                        }
                        single {
                            DeviceRegistrationService(
                                deviceIdProvider = get(),
                                metadata = get(),
                                api = get(),
                                appVersionName = "test",
                                clock = get(),
                            )
                        }
                        single { SyncAuthBridge(authRepository = get(), scheduler = get(), scope = get()) }
                        // The production composition, called the way the production
                        // module calls it.
                        single { syncEngine() }
                    },
                )
            }.koin
        return Graph(
            engine = koin.get(),
            api = api,
            shadow = shadow,
            outbox = outbox,
            tasks = tasks,
            writer = writer,
            close = { engineScope.close() },
        )
    }

    /** The graph the production composition produced, and the fakes behind it. */
    private class Graph(
        val engine: SyncEngine,
        val api: FakeSyncApiClient,
        val shadow: FakeSyncShadowDao,
        val outbox: FakeSyncOutboxDao,
        val tasks: FakeTaskRepository,
        val writer: SyncDocumentWriter,
        val close: () -> Unit,
    ) {
        /**
         * A handler for task events, like the one the bootstrapper registers.
         *
         * It writes the document the server sent, because that is what the real
         * handler does — and the shadow refresh that follows the write is the thing
         * under test.
         */
        fun registerTaskHandler() {
            engine.registerHandler(DocType.Task) { event ->
                val document = event.data as? JsonObject ?: return@registerHandler ApplyOutcome.Skipped("no document")
                writer.upsert(DocType.Task, document)
                ApplyOutcome.Applied
            }
        }

        /**
         * A row mid-race: the server confirmed one document, a queued patch carries
         * another, and the repository holds the queued one.
         */
        suspend fun raceInProgress(confirmed: String) {
            tasks.seed(localTask(LOSING_TITLE))
            shadow.upsert(
                SyncShadowEntity(
                    ownerId = SCOPE.ownerId,
                    profileId = SCOPE.profileId,
                    entityType = DocType.Task.key,
                    entityId = ENTITY_ID.value,
                    confirmedJson = confirmed,
                    inFlightJson = StableJson.encodeToString(localTask(LOSING_TITLE)),
                    inFlightPatchId = PATCH_ID,
                ),
            )
            outbox.insert(
                SyncOutboxEntity(
                    patchId = PATCH_ID,
                    ownerId = SCOPE.ownerId,
                    profileId = SCOPE.profileId,
                    entityId = ENTITY_ID.value,
                    entityType = DocType.Task.key,
                    payload =
                        StableJson.encodeToString(
                            DeltaPatch(
                                patchId = PATCH_ID,
                                entityId = ENTITY_ID.value,
                                entityType = DocType.Task,
                                baseVersion = 1,
                                ops = listOf(FieldChange("title", FieldOp.SET, JsonPrimitive(LOSING_TITLE))),
                            ),
                        ),
                    createdAt = 1L,
                ),
            )
        }
    }
}
