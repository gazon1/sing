package com.singularity.todo.core.sync

import co.touchlab.kermit.Logger
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.coroutines.testScope
import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.serialization.StableJson
import com.singularity.todo.core.sync.work.FakeHlcFactory
import com.singularity.todo.feature.profile.ProfileDocument
import com.singularity.todo.test.fakes.RecordingCrashReportingPort
import com.singularity.todo.test.fakes.SharedSyncServer
import com.singularity.todo.test.helpers.MutableClock
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A legacy client can advance its cursor past profile events it was never sent.
 * Updating to a capabilities-aware build must reconcile the profiles and their
 * tombstones instead of leaving the device permanently behind the cursor.
 */
@Tag("fast")
class ProfileRecoveryAfterLegacyUpgradeTest {
    private val clock = MutableClock()
    private val log = Logger.withTag("ProfileRecoveryAfterLegacyUpgradeTest")
    private val account = "account-a"
    private val scope = SyncScope(account, "profile-1")

    @Test
    fun `an upgraded legacy client recovers a profile missed below its cursor`() =
        runTest {
            val server = SharedSyncServer()
            val writer = server.client(account)
            val oldClient = server.client(account)
            writer.batchPush(
                BatchPushRequest(
                    deviceId = "device-b",
                    profileId = "default",
                    patches =
                        listOf(
                            profilePatch("p-profile", "work", name = "Work", clock = Hlc.of(1_000, 0, "b")),
                            taskPatch("p-task", "task-1", clock = Hlc.of(2_000, 0, "b")),
                        ),
                ),
            )

            val legacyEvents = oldClient.getEventsSince(0)
            assertTrue(legacyEvents.none { it.entityType == DocType.Profile })
            val savedCursor = legacyEvents.maxOf { it.serverLsn }
            assertEquals(2L, savedCursor, "the legacy cursor moved past the profile event")

            val profiles = mutableMapOf<String, ProfileDocument>()
            val (phase, phaseScope) = phase(oldClient, profiles)

            val result = assertIs<PhaseResult.Ok<PullSummary>>(phase.pull(scope, sinceLsn = savedCursor))

            assertTrue(result.value.applied == 0, "the feed itself has nothing after the saved cursor")
            assertEquals(setOf("work"), profiles.keys, "the profile snapshot restored the missed profile")
            phaseScope.close()
        }

    @Test
    fun `an upgraded legacy client applies a missed tombstone and does not resurrect the profile`() =
        runTest {
            val server = SharedSyncServer()
            val writer = server.client(account)
            val oldClient = server.client(account)
            writer.batchPush(
                BatchPushRequest(
                    deviceId = "device-b",
                    profileId = "default",
                    patches =
                        listOf(
                            profilePatch("p-profile", "gone", name = "Gone", clock = Hlc.of(1_000, 0, "b")),
                            taskPatch("p-task", "task-1", clock = Hlc.of(2_000, 0, "b")),
                        ),
                ),
            )
            val firstLegacyCursor = oldClient.getEventsSince(0).maxOf { it.serverLsn }

            writer.batchPush(
                BatchPushRequest(
                    deviceId = "device-b",
                    profileId = "default",
                    patches =
                        listOf(
                            profilePatch(
                                "p-delete",
                                "gone",
                                name = "Gone",
                                clock = Hlc.of(3_000, 0, "b"),
                                deletedAt = "2026-01-02T00:00:00Z",
                            ),
                            taskPatch("p-task-2", "task-2", clock = Hlc.of(4_000, 0, "b")),
                        ),
                ),
            )
            val legacyEvents = oldClient.getEventsSince(firstLegacyCursor)
            assertTrue(legacyEvents.none { it.entityType == DocType.Profile })
            val savedCursor = legacyEvents.maxOf { it.serverLsn }
            assertEquals(4L, savedCursor, "the legacy cursor moved past the tombstone")

            val profiles = mutableMapOf<String, ProfileDocument>()
            // The old device still holds the profile locally.
            profiles["gone"] =
                StableJson.decodeFromString(
                    ProfileDocument.serializer(),
                    profilePatch("seed", "gone", name = "Gone", clock = Hlc.of(500, 0, "a"))
                        .toSnapshotDocument("gone", account)
                        .toString(),
                )
            val (phase, phaseScope) = phase(oldClient, profiles)

            assertIs<PhaseResult.Ok<PullSummary>>(phase.pull(scope, sinceLsn = savedCursor))

            assertFalse("gone" in profiles, "the snapshot tombstone removed the stale local profile")
            phaseScope.close()
        }

    @Test
    fun `a snapshot failure leaves the cursor unchanged and fails the pull visibly`() =
        runTest {
            val api =
                object : FakeSyncApiClient() {
                    override suspend fun getProfileSnapshot(): ProfileSnapshot =
                        throw AppError.Network("snapshot unavailable", code = "sync.profile_snapshot_unavailable")
                }
            val profiles = mutableMapOf<String, ProfileDocument>()
            val stateRepo = FakeSyncStateRepository()
            val (phase, phaseScope) = phase(api, profiles, stateRepo)

            val failed = assertIs<PhaseResult.Failed<PullSummary>>(phase.pull(scope, sinceLsn = 7))

            assertEquals("sync.profile_snapshot_unavailable", assertIs<AppError>(failed.error).code)
            assertEquals(0L, stateRepo.lastLsn(scope), "no cursor was written")
            phaseScope.close()
        }

    private fun TestScope.phase(
        api: SyncApiClient,
        profiles: MutableMap<String, ProfileDocument>,
        stateRepository: FakeSyncStateRepository = FakeSyncStateRepository(),
    ): Pair<PullPhase, AutoCloseableCoroutineScope> {
        val phaseScope = testScope(this)
        val state = SyncEngineState(log, RecordingCrashReportingPort())
        val phase =
            PullPhase(
                api = api,
                authRepository =
                    FakeSyncAuthRepository(
                        Session.SignedIn(UserId(account), "a@x.com", "access", "refresh"),
                    ),
                stateRepository = stateRepository,
                clock = clock,
                scopeProvider = FakeSyncScopeProvider(scope),
                phases = state.phases,
                getHandlers = {
                    mapOf(
                        DocType.Profile to
                            EntityApply { event ->
                                val document =
                                    event.data as? JsonObject
                                        ?: return@EntityApply ApplyOutcome.Skipped("no document")
                                val decoded =
                                    try {
                                        StableJson.decodeFromString(
                                            ProfileDocument.serializer(),
                                            document.toString(),
                                        )
                                    } catch (e: Exception) {
                                        return@EntityApply ApplyOutcome.Skipped(
                                            "decode failed: ${e.message}",
                                        )
                                    }
                                if (decoded.deletedAt != null) {
                                    profiles.remove(decoded.id.value)
                                } else {
                                    profiles[decoded.id.value] = decoded
                                }
                                ApplyOutcome.Applied
                            },
                    )
                },
                scope = phaseScope,
                hlcFactory = FakeHlcFactory(),
                deadLetterDao = FakeSyncDeadLetterDao(),
                shadowDao = FakeSyncShadowDao(),
            )
        return phase to phaseScope
    }

    private fun profilePatch(
        patchId: String,
        id: String,
        name: String,
        clock: Hlc,
        deletedAt: String? = null,
    ): DeltaPatch =
        DeltaPatch(
            patchId = patchId,
            entityId = id,
            entityType = DocType.Profile,
            baseVersion = 0L,
            ops =
                buildList {
                    add(FieldChange("name", FieldOp.SET, JsonPrimitive(name)))
                    add(FieldChange("emoji", FieldOp.SET, JsonPrimitive("🏠")))
                    add(FieldChange("colorIdx", FieldOp.SET, JsonPrimitive(0)))
                    add(FieldChange("isDefault", FieldOp.SET, JsonPrimitive(false)))
                    add(FieldChange("createdAt", FieldOp.SET, JsonPrimitive("2026-01-01T00:00:00Z")))
                    add(FieldChange("updatedAt", FieldOp.SET, JsonPrimitive("2026-01-01T00:00:00Z")))
                    if (deletedAt != null) {
                        add(FieldChange("deletedAt", FieldOp.SET, JsonPrimitive(deletedAt)))
                    }
                },
            hlc = clock,
            profileId = "",
        )

    private fun taskPatch(
        patchId: String,
        id: String,
        clock: Hlc,
    ): DeltaPatch =
        DeltaPatch(
            patchId = patchId,
            entityId = id,
            entityType = DocType.Task,
            baseVersion = 0L,
            ops = listOf(FieldChange("title", FieldOp.SET, JsonPrimitive("Task"))),
            hlc = clock,
            profileId = "default",
        )
}

private fun DeltaPatch.toSnapshotDocument(
    id: String,
    account: String,
): JsonObject =
    JsonObject(
        ops.associate { it.field to (it.value ?: JsonPrimitive(null)) } +
            mapOf("id" to JsonPrimitive(id), "userId" to JsonPrimitive(account)),
    )
