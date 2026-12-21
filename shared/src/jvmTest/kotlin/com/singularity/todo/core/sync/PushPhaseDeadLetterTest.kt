package com.singularity.todo.core.sync

import co.touchlab.kermit.Logger
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.coroutines.testScope
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.observability.NoOpCrashReportingPort
import com.singularity.todo.core.serialization.StableJson
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Tests for the dead-letter shelf of [PushPhase].
 *
 * The shelf is where a patch goes when the server refuses it for good. The
 * refusal that reaches it is `profile_deleted`: the profile the patch belongs
 * to is gone on the server, and its id is never given back.
 *
 * ## What the shelf has to keep
 *
 * - the patch itself, with the scope it was queued under -- a shelved patch
 *   that no longer says which profile it belongs to cannot be put back;
 * - the order of the move: the shelf first, the queue second, so a crash
 *   between the two loses nothing;
 * - the repeatability of the move: the patch id is what makes a second move
 *   land on the same row instead of a second row.
 */
@Tag("fast")
class PushPhaseDeadLetterTest {
    private val log = Logger.withTag("PushPhaseDeadLetterTest")

    private fun TestScope.phase(
        api: FakeSyncApiClient = FakeSyncApiClient(),
        outbox: FakeSyncOutboxDao = FakeSyncOutboxDao(),
        deadLetter: FakeSyncDeadLetterDao = FakeSyncDeadLetterDao(),
        shadow: FakeSyncShadowDao = FakeSyncShadowDao(),
    ): Pair<PushPhase, AutoCloseableCoroutineScope> {
        val phaseScope = testScope(this)
        val phases = SyncEngineState(log, NoOpCrashReportingPort()).phases
        val p =
            PushPhase(
                api = api,
                authRepository =
                    FakeSyncAuthRepository(
                        Session.SignedIn(UserId("owner-push"), "t@x.com", "access", "refresh"),
                    ),
                outboxDao = outbox,
                deadLetterDao = deadLetter,
                shadowDao = shadow,
                idGenerator = SequentialIdGenerator(),
                scopeProvider = FakeSyncScopeProvider(SyncScope("owner-push", "profile-1")),
                patchBuilder = productionPatchBuilder(shadow),
                monoNow = { System.currentTimeMillis() },
                phases = phases,
                writerProvider = { fakeSyncDocumentWriter() },
                retryPolicy = PatchRetryPolicy(),
                scope = phaseScope,
            )
        return p to phaseScope
    }

    private fun outboxRow(
        patchId: String,
        ownerId: String = "owner-push",
        profileId: String = "profile-1",
        entityId: String = "entity-$patchId",
        attempts: Int = 0,
    ): SyncOutboxEntity =
        SyncOutboxEntity(
            patchId = patchId,
            ownerId = ownerId,
            profileId = profileId,
            entityId = entityId,
            entityType = DocType.Task.key,
            payload =
                StableJson.encodeToString(
                    DeltaPatch(
                        patchId = patchId,
                        entityId = entityId,
                        entityType = DocType.Task,
                        baseVersion = 0,
                    ),
                ),
            createdAt = 1L,
            attempts = attempts,
        )

    /**
     * A shelved patch keeps the profile it was queued under.
     *
     * A patch that says nothing about its scope is a patch that was queued
     * before the scope was a field of the patch. The outbox row is the only
     * thing left that says which profile it belonged to, and the shelf keeps
     * the payload as it is -- so without the scope being filled in, the shelved
     * patch would no longer say which profile it belongs to, and putting it
     * back where it came from would be guesswork.
     */
    @Test
    fun `a shelved legacy patch keeps the profile it was queued under`() =
        runTest {
            val api = FakeSyncApiClient()
            val outbox = FakeSyncOutboxDao()
            val dead = FakeSyncDeadLetterDao()
            val shadow = FakeSyncShadowDao()
            val (p, phaseScope) = phase(api, outbox = outbox, deadLetter = dead, shadow = shadow)

            // A legacy patch: it says nothing about its scope.
            val row =
                SyncOutboxEntity(
                    patchId = "p1",
                    ownerId = "owner-push",
                    profileId = "profile-1",
                    entityId = "entity-p1",
                    entityType = DocType.Task.key,
                    payload =
                        StableJson.encodeToString(
                            DeltaPatch(
                                patchId = "p1",
                                entityId = "entity-p1",
                                entityType = DocType.Task,
                                baseVersion = 0,
                                profileId = null,
                            ),
                        ),
                    createdAt = 1L,
                    attempts = 0,
                )
            outbox.insert(row)

            api.pushResponses.addLast(
                BatchPushResponse(
                    listOf(
                        PatchResult(
                            "p1",
                            ok = false,
                            conflict = true,
                            error = SyncProtocol.PROFILE_DELETED,
                        ),
                    ),
                ),
            )

            p.push()
            advanceUntilIdle()
            phaseScope.close()

            assertEquals(1, dead.rows.size)
            val shelved = StableJson.decodeFromString<DeltaPatch>(dead.rows.first().payload)
            assertEquals(
                "profile-1",
                shelved.profileId,
                "the shelved patch must say which profile it belongs to",
            )
            // Nothing else about the patch is lost.
            assertEquals("p1", shelved.patchId)
            assertEquals("entity-p1", shelved.entityId)
            assertEquals(DocType.Task, shelved.entityType)
        }

    /**
     * A patch that names its own scope keeps it: the shelf does not overwrite
     * what the patch said with what the row happened to say.
     */
    @Test
    fun `a shelved patch keeps the profile it names`() =
        runTest {
            val api = FakeSyncApiClient()
            val outbox = FakeSyncOutboxDao()
            val dead = FakeSyncDeadLetterDao()
            val shadow = FakeSyncShadowDao()
            val (p, phaseScope) = phase(api, outbox = outbox, deadLetter = dead, shadow = shadow)

            val row =
                SyncOutboxEntity(
                    patchId = "p1",
                    ownerId = "owner-push",
                    profileId = "profile-1",
                    entityId = "entity-p1",
                    entityType = DocType.Task.key,
                    payload =
                        StableJson.encodeToString(
                            DeltaPatch(
                                patchId = "p1",
                                entityId = "entity-p1",
                                entityType = DocType.Task,
                                baseVersion = 0,
                                profileId = "profile-of-the-patch",
                            ),
                        ),
                    createdAt = 1L,
                    attempts = 0,
                )
            outbox.insert(row)

            api.pushResponses.addLast(
                BatchPushResponse(
                    listOf(
                        PatchResult(
                            "p1",
                            ok = false,
                            conflict = true,
                            error = SyncProtocol.PROFILE_DELETED,
                        ),
                    ),
                ),
            )

            p.push()
            advanceUntilIdle()
            phaseScope.close()

            assertEquals(1, dead.rows.size)
            val shelved = StableJson.decodeFromString<DeltaPatch>(dead.rows.first().payload)
            assertEquals(
                "profile-of-the-patch",
                shelved.profileId,
                "the profile the patch named is the profile it keeps",
            )
        }

    /**
     * The outbox row is deleted only after the dead-letter row is written.
     *
     * The other order loses the patch: the row is gone from the queue and the
     * shelf never received it. The move has to be repeatable after a crash,
     * and the patch id is what makes it so -- the shelf's insert replaces the
     * row of the same patch id.
     */
    @Test
    fun `the outbox row is deleted only after the dead-letter row is written`() =
        runTest {
            val api = FakeSyncApiClient()
            val dead = FakeSyncDeadLetterDao()
            val shadow = FakeSyncShadowDao()
            var shelvedAtDelete: Boolean? = null
            val outbox =
                object : FakeSyncOutboxDao() {
                    override suspend fun delete(id: String) {
                        shelvedAtDelete = dead.rows.any { it.patchId == id }
                        super.delete(id)
                    }
                }
            val (p, phaseScope) = phase(api, outbox = outbox, deadLetter = dead, shadow = shadow)

            outbox.insert(outboxRow("p1"))
            api.pushResponses.addLast(
                BatchPushResponse(
                    listOf(
                        PatchResult(
                            "p1",
                            ok = false,
                            conflict = true,
                            error = SyncProtocol.PROFILE_DELETED,
                        ),
                    ),
                ),
            )

            p.push()
            advanceUntilIdle()
            phaseScope.close()

            assertEquals(true, shelvedAtDelete, "the shelf must hold the patch before the queue lets it go")
            assertEquals(1, dead.rows.size)
            assertEquals(0, outbox.rows.size)
        }

    /**
     * Shelving the same patch twice does not leave two rows on the shelf.
     *
     * The move is repeatable after a crash, and the patch id is what makes it
     * so: the shelf's insert replaces the row of the same patch id.
     */
    @Test
    fun `shelving the same patch twice does not duplicate it`() =
        runTest {
            val api = FakeSyncApiClient()
            val outbox = FakeSyncOutboxDao()
            val dead = FakeSyncDeadLetterDao()
            val shadow = FakeSyncShadowDao()
            val (p, phaseScope) = phase(api, outbox = outbox, deadLetter = dead, shadow = shadow)

            val refusal =
                BatchPushResponse(
                    listOf(
                        PatchResult(
                            "p1",
                            ok = false,
                            conflict = true,
                            error = SyncProtocol.PROFILE_DELETED,
                        ),
                    ),
                )

            // The first move.
            outbox.insert(outboxRow("p1"))
            api.pushResponses.addLast(refusal)
            p.push()
            advanceUntilIdle()
            assertEquals(1, dead.rows.size)

            // The second move: the patch is on the shelf again -- the queue row
            // is put back by a restore, and the refusal says the same thing.
            outbox.insert(outboxRow("p1"))
            api.pushResponses.addLast(refusal)
            p.push()
            advanceUntilIdle()
            phaseScope.close()

            assertEquals(1, dead.rows.size, "the shelf holds one row per patch")
            assertEquals(0, outbox.rows.size)
        }
}
