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
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * Tests for [PushPhase] — the shelf that holds a patch the server refused for good.
 *
 * The refusal that reaches the shelf is `profile_deleted`: the profile the patch
 * belongs to is gone on the server, and its id is never given back. The patch can
 * therefore never be delivered — the server would answer the same question with the
 * same answer for as long as the profile stays gone.
 *
 * What the shelf does with it:
 *
 * - the patch is shelved on the first refusal, not deferred with a backoff and not
 *   left to spend the retry budget;
 * - it is shelved under the **terminal** key (`reject:`), so it is never offered to
 *   the server again — a plain-keyed row would be returned to the queue;
 * - it is filed under the **row's** own owner and profile, not under the scope of the
 *   plan that carried it.
 *
 * See ADR `2026-12-21-the-server-refuses-to-resurrect-a-deleted-profile` and ADR
 * `2026-12-21-a-terminally-rejected-change-is-kept-and-never-resent`.
 */
@Tag("fast")
class PushPhaseProfileDeletedTest {
    private val log = Logger.withTag("PushPhaseProfileDeletedTest")

    private fun TestScope.phase(
        api: FakeSyncApiClient = FakeSyncApiClient(),
        auth: FakeSyncAuthRepository =
            FakeSyncAuthRepository(
                Session.SignedIn(UserId("owner-push"), "t@x.com", "access", "refresh"),
            ),
        outbox: FakeSyncOutboxDao = FakeSyncOutboxDao(),
        deadLetter: FakeSyncDeadLetterDao = FakeSyncDeadLetterDao(),
        shadow: FakeSyncShadowDao = FakeSyncShadowDao(),
        scopeProvider: SyncScopeProvider =
            FakeSyncScopeProvider(
                SyncScope("owner-push", "profile-1"),
            ),
        retryPolicy: PatchRetryPolicy = SyncWorkBudget.patchRetryPolicy,
    ): Pair<PushPhase, AutoCloseableCoroutineScope> {
        val phaseScope = testScope(this)
        val phases = SyncEngineState(log, NoOpCrashReportingPort()).phases
        val p =
            PushPhase(
                api = api,
                authRepository = auth,
                outboxDao = outbox,
                deadLetterDao = deadLetter,
                shadowDao = shadow,
                idGenerator = SequentialIdGenerator(),
                scopeProvider = scopeProvider,
                patchBuilder = productionPatchBuilder(shadow),
                monoNow = { System.currentTimeMillis() },
                phases = phases,
                writerProvider = { fakeSyncDocumentWriter() },
                retryPolicy = retryPolicy,
                scope = phaseScope,
            )
        return p to phaseScope
    }

    private suspend fun outboxRow(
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

    // ─── The server refuses to resurrect a deleted profile ──────────────────

    /**
     * A patch the server refused because its profile is gone is **shelved**, not
     * retried.
     *
     * `profile_deleted` is terminal: the profile id is never given back, so the
     * patch can never be delivered. The branch that reads the code sits before the
     * retriable one, so a patch that has never failed before is shelved on the
     * first refusal — it is not deferred with a backoff and it is not left to
     * spend the retry budget.
     *
     * The row is a **profile document**, so it lives in the account scope: its
     * scope is not the plan's scope, and the shelf must still file it under the
     * row's own owner and profile. A shelf that filed it under the plan's scope
     * would file an account's work under one of its profiles.
     */
    @Test
    fun `a patch refused with profile_deleted is shelved and not retried`() =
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
                    profileId = "",
                    entityId = "profile-1",
                    entityType = DocType.Profile.key,
                    payload =
                        StableJson.encodeToString(
                            DeltaPatch(
                                patchId = "p1",
                                entityId = "profile-1",
                                entityType = DocType.Profile,
                                baseVersion = 0,
                            ),
                        ),
                    createdAt = 1L,
                    attempts = 0,
                )
            outbox.insert(row)

            // The shadow of the queued patch, in the row's own scope.
            shadow.upsert(
                SyncShadowEntity(
                    ownerId = "owner-push",
                    profileId = "",
                    entityType = DocType.Profile.key,
                    entityId = "profile-1",
                    confirmedJson = "{}",
                    inFlightJson = "{\"name\":\"home\"}",
                    inFlightPatchId = "p1",
                ),
            )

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

            val result = p.push()
            advanceUntilIdle()
            phaseScope.close()

            val ok = assertIs<PhaseResult.Ok<PushSummary>>(result)
            assertEquals(1, ok.value.failed)
            assertEquals(0, ok.value.succeeded)

            // Shelved, under the row's own scope.
            assertEquals(1, dead.rows.size)
            assertEquals(SyncProtocol.PROFILE_DELETED, dead.rows.first().lastError)
            assertEquals("owner-push", dead.rows.first().ownerId)

            // The outbox row is gone: the patch is not offered again.
            assertEquals(0, outbox.rows.size, "a refused-forever patch must not stay on the queue")

            // The in-flight marker is released under the row's scope, and the
            // confirmed state — what the server really holds — is kept.
            val shadowRow = shadow.state("owner-push", "", DocType.Profile.key, "profile-1")
            assertNull(shadowRow?.inFlightPatchId, "the in-flight marker must be released")
            assertEquals("{}", shadowRow?.confirmedJson, "the confirmed state must survive")
        }

    /**
     * A refusal that is *not* `profile_deleted` and is not retriable keeps its own
     * meaning: it is shelved as a terminal rejection too, under its own reason.
     *
     * The branch that reads the code must not swallow the other terminal errors —
     * the codes the server already refused with keep their own meaning, and the
     * shelf says which one it was.
     */
    @Test
    fun `another terminal error is shelved under its own reason`() =
        runTest {
            val api = FakeSyncApiClient()
            val outbox = FakeSyncOutboxDao()
            val dead = FakeSyncDeadLetterDao()
            val shadow = FakeSyncShadowDao()
            val (p, phaseScope) = phase(api, outbox = outbox, deadLetter = dead, shadow = shadow)

            outbox.insert(outboxRow("p1"))
            api.pushResponses.addLast(
                BatchPushResponse(
                    listOf(PatchResult("p1", ok = false, error = SyncProtocol.NOT_FOUND)),
                ),
            )

            val result = p.push()
            advanceUntilIdle()
            phaseScope.close()

            val ok = assertIs<PhaseResult.Ok<PushSummary>>(result)
            assertEquals(1, ok.value.failed)
            assertEquals(1, dead.rows.size, "a terminal refusal is shelved")
            assertEquals(
                SyncProtocol.NOT_FOUND,
                dead.rows.first().lastError,
                "the shelf says which refusal it was",
            )
            assertEquals(0, outbox.rows.size)
        }
}
