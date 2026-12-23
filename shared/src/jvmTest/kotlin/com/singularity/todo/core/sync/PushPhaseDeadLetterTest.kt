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
import kotlin.test.assertNull
import kotlin.test.assertTrue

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
 *
 * ## The key the row is filed under
 *
 * `profile_deleted` is a **terminal** refusal: the id of a deleted profile is
 * never given back, so the same bytes would be refused again. A terminal
 * refusal is filed under the `reject:` key, and a row under that key is never
 * returned to the queue on its own -- a plain-keyed row would be returned by
 * the next reachable cycle and refused again, for as long as the profile stays
 * gone. See ADR `2026-12-21-a-terminally-rejected-change-is-kept-and-never-resent`.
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
                // The refusal is terminal, so the retry budget is never spent on it;
                // the numbers only have to be a real policy.
                retryPolicy = PatchRetryPolicy(baseDelayMs = 1, maxDelayMs = 1, maxAttempts = 3),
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
     * The shadow of a queued patch: the row that says "this patch is in flight".
     *
     * The dead-letter move releases that marker, so a test about the move has to
     * have one to release.
     */
    private fun inFlightShadow(
        patchId: String,
        ownerId: String = "owner-push",
        profileId: String = "profile-1",
        entityId: String = "entity-$patchId",
    ): SyncShadowEntity =
        SyncShadowEntity(
            ownerId = ownerId,
            profileId = profileId,
            entityType = DocType.Task.key,
            entityId = entityId,
            confirmedJson = "{}",
            inFlightJson = "{}",
            inFlightPatchId = patchId,
        )

    /** The server's answer to a patch of a profile that is gone for good. */
    private fun refusal(patchId: String): BatchPushResponse =
        BatchPushResponse(
            listOf(
                PatchResult(
                    patchId,
                    ok = false,
                    conflict = true,
                    error = SyncProtocol.PROFILE_DELETED,
                ),
            ),
        )

    /**
     * A shelved patch keeps the profile it was queued under.
     *
     * A patch that says nothing about its scope is a patch that was queued
     * before the scope was a field of the patch. The outbox row is the only
     * thing left that says which profile it belonged to, and the shelf row
     * carries that profile in its own column -- so putting the patch back
     * where it came from is not guesswork. The payload itself is kept as it
     * was queued: it is the user's patch, byte for byte.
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
            val shelvedRow = dead.rows.first()
            assertEquals(
                "profile-1",
                shelvedRow.profileId,
                "the shelved row must say which profile the patch was queued under",
            )
            assertEquals(
                SyncDeadLetterEntity.rejectedKey("p1"),
                shelvedRow.patchId,
                "a terminal refusal is filed under the rejected key",
            )
            val shelved = StableJson.decodeFromString<DeltaPatch>(shelvedRow.payload)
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
                        shelvedAtDelete = dead.rows.any { it.patchId == SyncDeadLetterEntity.rejectedKey(id) }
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

            // The shelf's insert is keyed by the patch id, so the second shelving
            // lands on the row the first one wrote. What that row holds is the
            // content of the last shelving -- and the content is carried from
            // the outbox row, so the repeat cannot quietly lose the payload or
            // the owner of the patch.
            val shelved = dead.rows.first()
            assertEquals("owner-push", shelved.ownerId)
            assertEquals(SyncProtocol.PROFILE_DELETED, shelved.lastError)
            assertEquals(
                SyncDeadLetterEntity.rejectedKey("p1"),
                shelved.patchId,
                "the row is filed under the rejected key, and there is only one of them",
            )
            val payload = StableJson.decodeFromString<DeltaPatch>(shelved.payload)
            assertEquals("p1", payload.patchId)
            assertEquals("entity-p1", payload.entityId)
            assertEquals(
                "profile-1",
                shelved.profileId,
                "the shelved row keeps the scope the patch was queued under",
            )
        }

    /**
     * A shelf write that fails leaves the queue and the shadow alone.
     *
     * The move touches three stores, and they are not one transaction. The order
     * is what makes it safe: the patch goes on the shelf first, so nothing is
     * given up before the patch is in a durable place.
     *
     * The other order -- release the marker, then write the shelf -- leaves the
     * local sync state half changed when the write fails: the queue still holds
     * the patch, the shelf does not, and the marker says that nothing is in
     * flight. The next edit of that row would then be diffed against a confirmed
     * state the marker has already disowned.
     */
    @Test
    fun `a dead-letter write that fails leaves the queue and the shadow alone`() =
        runTest {
            val api = FakeSyncApiClient()
            val outbox = FakeSyncOutboxDao()
            val shadow = FakeSyncShadowDao()
            val dead =
                object : FakeSyncDeadLetterDao() {
                    override suspend fun insert(entity: SyncDeadLetterEntity) = error("the shelf is not available")
                }
            val (p, phaseScope) = phase(api, outbox = outbox, deadLetter = dead, shadow = shadow)

            outbox.insert(outboxRow("p1"))
            shadow.upsert(inFlightShadow("p1"))
            api.pushResponses.addLast(refusal("p1"))

            val result = p.push()
            advanceUntilIdle()
            phaseScope.close()

            assertTrue(result.isFailure(), "a shelf that cannot be written to fails the push")
            assertEquals(1, outbox.rows.size, "the patch stays in the queue: the shelf never took it")
            assertEquals(0, dead.rows.size, "nothing was shelved")
            assertEquals(
                "p1",
                shadow.state("owner-push", "profile-1", DocType.Task.key, "entity-p1")?.inFlightPatchId,
                "the in-flight marker survives a failed shelf write: the patch is still queued",
            )
        }

    /**
     * The patch is shelved on the next run, after a shelf write that failed.
     *
     * Nothing was lost, so nothing has to be rebuilt: the queue still holds the
     * patch, and the next cycle shelves it as it would have the first time.
     */
    @Test
    fun `the patch is shelved on the next run after a failed shelf write`() =
        runTest {
            val api = FakeSyncApiClient()
            val outbox = FakeSyncOutboxDao()
            val shadow = FakeSyncShadowDao()
            val dead =
                object : FakeSyncDeadLetterDao() {
                    var failNextWrite = true

                    override suspend fun insert(entity: SyncDeadLetterEntity) {
                        if (failNextWrite) {
                            failNextWrite = false
                            error("the shelf is not available")
                        }
                        super.insert(entity)
                    }
                }
            val (p, phaseScope) = phase(api, outbox = outbox, deadLetter = dead, shadow = shadow)

            outbox.insert(outboxRow("p1"))
            shadow.upsert(inFlightShadow("p1"))
            api.pushResponses.addLast(refusal("p1"))

            // The first run: the shelf cannot be written to.
            p.push()
            advanceUntilIdle()
            assertEquals(1, outbox.rows.size, "the patch stays queued after a failed shelf write")
            assertEquals(0, dead.rows.size)

            // The second run: the shelf works, and the patch moves.
            api.pushResponses.addLast(refusal("p1"))
            val result = p.push()
            advanceUntilIdle()
            phaseScope.close()

            assertTrue(result.isSuccess())
            assertEquals(1, dead.rows.size, "the patch is on the shelf")
            assertEquals(0, outbox.rows.size, "the patch left the queue")
            assertNull(
                shadow.state("owner-push", "profile-1", DocType.Task.key, "entity-p1")?.inFlightPatchId,
                "the in-flight marker is released once the shelf holds the patch",
            )
        }

    /**
     * A shadow release that fails keeps the patch on the queue.
     *
     * The shelf write came first, so the patch is already in a durable place;
     * the queue still holds it, and the next cycle shelves it again -- onto the
     * same row, because the shelf is keyed by the patch id.
     */
    @Test
    fun `a shadow release that fails keeps the patch on the queue`() =
        runTest {
            val api = FakeSyncApiClient()
            val outbox = FakeSyncOutboxDao()
            val dead = FakeSyncDeadLetterDao()
            val shadow =
                object : FakeSyncShadowDao() {
                    override suspend fun release(
                        ownerId: String,
                        profileId: String,
                        entityType: String,
                        entityId: String,
                        patchId: String,
                    ): Int = error("the shadow store is not available")
                }
            val (p, phaseScope) = phase(api, outbox = outbox, deadLetter = dead, shadow = shadow)

            outbox.insert(outboxRow("p1"))
            shadow.upsert(inFlightShadow("p1"))
            api.pushResponses.addLast(refusal("p1"))

            val result = p.push()
            advanceUntilIdle()
            phaseScope.close()

            assertTrue(result.isFailure())
            assertEquals(1, dead.rows.size, "the patch is on the shelf: the write came first")
            assertEquals(1, outbox.rows.size, "the queue keeps the patch: the marker is not released")
            assertEquals(
                "p1",
                shadow.state("owner-push", "profile-1", DocType.Task.key, "entity-p1")?.inFlightPatchId,
                "the marker survives a failed release",
            )
        }

    /**
     * A queue delete that fails does not lose the shelved patch.
     *
     * The shelf holds the patch, the queue still holds the row, and the repeat
     * is safe: the shelf's insert is keyed by the patch id, so the second run
     * lands on the same row and the queue finally lets the row go.
     */
    @Test
    fun `an outbox delete that fails does not lose the shelved patch`() =
        runTest {
            val api = FakeSyncApiClient()
            val dead = FakeSyncDeadLetterDao()
            val shadow = FakeSyncShadowDao()
            val outbox =
                object : FakeSyncOutboxDao() {
                    var failNextDelete = true

                    override suspend fun delete(id: String) {
                        if (failNextDelete) {
                            failNextDelete = false
                            error("the queue is not available")
                        }
                        super.delete(id)
                    }
                }
            val (p, phaseScope) = phase(api, outbox = outbox, deadLetter = dead, shadow = shadow)

            outbox.insert(outboxRow("p1"))
            shadow.upsert(inFlightShadow("p1"))
            api.pushResponses.addLast(refusal("p1"))

            // The first run: the queue cannot let the row go.
            val first = p.push()
            advanceUntilIdle()

            assertTrue(first.isFailure())
            assertEquals(1, dead.rows.size, "the patch is on the shelf")
            assertEquals(1, outbox.rows.size, "the queue still holds the row")
            assertNull(
                shadow.state("owner-push", "profile-1", DocType.Task.key, "entity-p1")?.inFlightPatchId,
                "the marker is released: the shelf holds the patch",
            )

            // The second run: the queue lets the row go, and the shelf still
            // holds one row for the patch.
            api.pushResponses.addLast(refusal("p1"))
            val second = p.push()
            advanceUntilIdle()
            phaseScope.close()

            assertTrue(second.isSuccess())
            assertEquals(1, dead.rows.size, "the shelf holds one row per patch")
            assertEquals(0, outbox.rows.size, "the row left the queue")
        }

    /**
     * The patch is shelved on the next run, after a marker release that failed.
     *
     * The shelf write came first, so the patch is already in a durable place and
     * nothing was lost: the queue still holds the row and the marker still says
     * the patch is in flight. The next cycle shelves the patch again -- onto the
     * same row, because the shelf is keyed by the patch id -- and this time the
     * marker is released and the queue lets the row go.
     */
    @Test
    fun `the patch is shelved on the next run after a failed marker release`() =
        runTest {
            val api = FakeSyncApiClient()
            val outbox = FakeSyncOutboxDao()
            val dead = FakeSyncDeadLetterDao()
            val shadow =
                object : FakeSyncShadowDao() {
                    var failNextRelease = true

                    override suspend fun release(
                        ownerId: String,
                        profileId: String,
                        entityType: String,
                        entityId: String,
                        patchId: String,
                    ): Int {
                        if (failNextRelease) {
                            failNextRelease = false
                            error("the shadow store is not available")
                        }
                        return super.release(ownerId, profileId, entityType, entityId, patchId)
                    }
                }
            val (p, phaseScope) = phase(api, outbox = outbox, deadLetter = dead, shadow = shadow)

            outbox.insert(outboxRow("p1"))
            shadow.upsert(inFlightShadow("p1"))
            api.pushResponses.addLast(refusal("p1"))

            // The first run: the shelf takes the patch, the marker cannot let go.
            val first = p.push()
            advanceUntilIdle()

            assertTrue(first.isFailure())
            assertEquals(1, dead.rows.size, "the patch is on the shelf: the write came first")
            assertEquals(1, outbox.rows.size, "the queue keeps the patch")
            assertEquals(
                "p1",
                shadow.state("owner-push", "profile-1", DocType.Task.key, "entity-p1")?.inFlightPatchId,
                "the marker survives a failed release",
            )

            // The second run: the marker lets go and the queue lets the row go.
            api.pushResponses.addLast(refusal("p1"))
            val second = p.push()
            advanceUntilIdle()
            phaseScope.close()

            assertTrue(second.isSuccess())
            assertEquals(1, dead.rows.size, "the shelf holds one row per patch")
            assertEquals(0, outbox.rows.size, "the row left the queue")
            assertNull(
                shadow.state("owner-push", "profile-1", DocType.Task.key, "entity-p1")?.inFlightPatchId,
                "the in-flight marker is released once the shelf holds the patch",
            )
        }
}
