package com.singularity.todo.core.sync

import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.ProfileEntity
import com.singularity.todo.feature.auth.OwnerRowIds
import com.singularity.todo.feature.auth.OwnerScopedEraser
import com.singularity.todo.test.helpers.MutableClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.AutoClose
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The pull's writes, against a profile that is being deleted underneath them.
 *
 * ## What this suite is for
 *
 * A profile can be deleted while a pull is running: the user deletes a profile on one
 * screen while the sync cycle is halfway through a page of events. The delete takes
 * the profile's rows with it — its content, its dead-letter shelf, its sync state — and
 * a pull that writes afterwards puts rows back under a profile nobody holds any more.
 * A cursor written after the delete is the worst of them: it says the events before
 * it are done, for a history that has just been erased, so the events before it are
 * never delivered again.
 *
 * The guard against that is the profile's own row: the delete removes it, and a write
 * that finds it missing refuses. The check has to be inside the write's own
 * transaction — a check that reads the profile and then writes in a second statement
 * leaves exactly the window the delete walks through.
 *
 * So these tests run against Room itself: the guarantee is a transactional one, and a
 * fake cannot show it.
 */
@Tag("slow")
@Tag("slow:data")
class SyncProfileLivenessGuardTest {
    @field:AutoClose
    private val fixture = DatabaseTestFixture.inMemory()

    private val db: AppDatabase by lazy { fixture.database("profile-liveness") }

    // ─── the shelf ──────────────────────────────────────────────────────────

    /**
     * The shelf takes nothing for a profile that is not there.
     *
     * A row under a deleted profile is a row nobody reads, and it says the event is
     * on record when the profile's erase has just taken the record away. So the write
     * is refused, and the pull is told the event is not shelved — which is what keeps
     * the cursor before it.
     */
    @Test
    fun `the shelf refuses a row for a profile that is not there`() =
        runTest {
            val dao = db.syncDeadLetterDao()

            val shelved = dao.shelveInboundAndTrim(inboundRow(profileId = "gone"), keep = 200)

            assertFalse(shelved, "the row is not shelved for a profile that does not exist")
            assertTrue(dao.getAll().isEmpty(), "and nothing is left behind")
        }

    /**
     * The shelf takes the row for a profile that is there.
     *
     * The guard is a guard, not a switch that is always on: the ordinary case — a
     * profile that exists — must still shelve the event.
     */
    @Test
    fun `the shelf takes a row for a profile that is there`() =
        runTest {
            db.profileDao().upsert(profile("alive"))
            val dao = db.syncDeadLetterDao()

            val shelved = dao.shelveInboundAndTrim(inboundRow(profileId = "alive"), keep = 200)

            assertTrue(shelved, "the row is shelved for a profile that exists")
            assertEquals(1, dao.getAll().size, "and the row is on the shelf")
        }

    /**
     * The default profile is alive even without a row.
     *
     * The default profile is the account's own namespace, it cannot be deleted, and
     * its row may not even exist yet on a fresh install — before the bootstrapper has
     * created it. A guard that refused it would refuse the very first pull of every
     * account.
     */
    @Test
    fun `the default profile is alive without a row`() =
        runTest {
            val dao = db.syncDeadLetterDao()

            val shelved = dao.shelveInboundAndTrim(inboundRow(profileId = DEFAULT_PROFILE_ID), keep = 200)

            assertTrue(shelved, "the default profile is always alive")
            assertEquals(1, dao.getAll().size)
        }

    /**
     * The shelf takes a row for the account scope.
     *
     * The account scope names no profile: it holds the rows that belong to the
     * account itself — the profile documents among them — so there is no profile row
     * to ask about, and no profile that could have been deleted under it. A guard
     * that asked anyway would refuse every row the account scope writes, and the pull
     * would stop on the first unreadable event of the account's own.
     */
    @Test
    fun `the shelf takes a row for the account scope`() =
        runTest {
            val dao = db.syncDeadLetterDao()

            val shelved = dao.shelveInboundAndTrim(inboundRow(profileId = ""), keep = 200)

            assertTrue(shelved, "the account scope has no profile row and is always alive")
            val row = assertNotNull(dao.getAll().firstOrNull())
            assertEquals("", row.profileId, "and the row stays in the account namespace")
        }

    // ─── the cursor ─────────────────────────────────────────────────────────

    /**
     * The cursor does not move for a profile that is not there.
     *
     * The cursor says where this account has read up to. A cursor written for a
     * profile that was just deleted says the events before it are done — for a history
     * that has just been erased, so they are never delivered again.
     */
    @Test
    fun `the cursor does not move for a profile that is not there`() =
        runTest {
            val dao = db.syncStateDao()

            val moved =
                dao.setLastLsnForLiveProfile(
                    ownerId = OWNER,
                    profileId = "gone",
                    lsn = 42L,
                    adopted = stateRow(profileId = "gone"),
                )

            assertFalse(moved, "the cursor is not moved for a profile that does not exist")
            assertNull(dao.get(OWNER, "gone"), "and no orphan row is created for it")
        }

    /**
     * The cursor moves for a profile that is there.
     */
    @Test
    fun `the cursor moves for a profile that is there`() =
        runTest {
            db.profileDao().upsert(profile("alive"))
            val dao = db.syncStateDao()

            val moved =
                dao.setLastLsnForLiveProfile(
                    ownerId = OWNER,
                    profileId = "alive",
                    lsn = 42L,
                    adopted = stateRow(profileId = "alive"),
                )

            assertTrue(moved, "the cursor is moved for a profile that exists")
            assertEquals(42L, assertNotNull(dao.get(OWNER, "alive")).lastLsn)
        }

    /**
     * The successful-sync mark is not stamped for a profile that is not there.
     *
     * The mark says "this account is up to date". It must not be stamped for a
     * profile that does not exist, and it must not leave an orphan row behind either.
     */
    @Test
    fun `the successful-sync mark is not stamped for a profile that is not there`() =
        runTest {
            val dao = db.syncStateDao()

            val stamped =
                dao.recordSuccessfulSyncForLiveProfile(
                    ownerId = OWNER,
                    profileId = "gone",
                    at = 1_000L,
                    adopted = stateRow(profileId = "gone"),
                )

            assertFalse(stamped, "the mark is not stamped for a profile that does not exist")
            assertNull(dao.get(OWNER, "gone"), "and no orphan row is created for it")
        }

    /**
     * A row of state is not created for a profile that is not there.
     *
     * The row is created on the first write of a scope that has never synced. A pull
     * that is still running when the profile is deleted must not put the row back: an
     * account switch erases every row of an owner, and a row that comes back after the
     * erase says the account still has a cursor.
     */
    @Test
    fun `a row of state is not created for a profile that is not there`() =
        runTest {
            val dao = db.syncStateDao()

            val row = dao.ensureRowForLiveProfile(OWNER, "gone", stateRow(profileId = "gone"))

            assertNull(row, "no row is created for a profile that does not exist")
            assertNull(dao.get(OWNER, "gone"), "and none is left behind")
        }

    /**
     * The cursor moves for the account scope.
     *
     * The account scope names no profile, so there is no profile whose delete could
     * have taken the scope with it — and a pull in the account scope would otherwise
     * never get a cursor, and would ask the server for the same events for ever.
     */
    @Test
    fun `the cursor moves for the account scope`() =
        runTest {
            val dao = db.syncStateDao()

            val moved =
                dao.setLastLsnForLiveProfile(
                    ownerId = OWNER,
                    profileId = "",
                    lsn = 42L,
                    adopted = stateRow(profileId = ""),
                )

            assertTrue(moved, "the account scope has no profile row and is always alive")
            assertEquals(42L, assertNotNull(dao.get(OWNER, "")).lastLsn)
        }

    // ─── the shadow ─────────────────────────────────────────────────────────

    /**
     * The shadow is not written for a profile that is not there.
     *
     * The shadow is what the next push diffs against. A shadow written under a
     * deleted profile is a row about a namespace nobody reads, and a patch built
     * against it would be a diff from a base that is not there.
     */
    @Test
    fun `the shadow is not written for a profile that is not there`() =
        runTest {
            val dao = db.syncShadowDao()

            val written =
                dao.confirmPulledEntity(
                    ownerId = OWNER,
                    profileId = "gone",
                    entityType = "task",
                    entityId = "e-1",
                    json = "{}",
                )

            assertFalse(written, "the shadow is not written for a profile that does not exist")
            assertNull(
                dao.get(OWNER, "gone", "task", "e-1"),
                "and no orphan row is created for it",
            )
        }

    /**
     * The shadow is written for a profile that is there.
     */
    @Test
    fun `the shadow is written for a profile that is there`() =
        runTest {
            db.profileDao().upsert(profile("alive"))
            val dao = db.syncShadowDao()

            val written =
                dao.confirmPulledEntity(
                    ownerId = OWNER,
                    profileId = "alive",
                    entityType = "task",
                    entityId = "e-1",
                    json = "{}",
                )

            assertTrue(written, "the shadow is written for a profile that exists")
            assertNotNull(dao.get(OWNER, "alive", "task", "e-1"))
        }

    /**
     * The account scope is alive without a row.
     *
     * The account scope names no profile: it holds the rows that belong to the
     * account itself — the profile documents among them — so there is no profile
     * row to ask about. A guard that asked anyway would find nothing and refuse
     * every write the pull makes for the account's own rows, and the pull would
     * stop on the first profile document it received.
     */
    @Test
    fun `the account scope is alive without a row`() =
        runTest {
            val dao = db.syncShadowDao()

            val written =
                dao.confirmPulledEntity(
                    ownerId = OWNER,
                    profileId = "",
                    entityType = "profile",
                    entityId = "p-1",
                    json = "{}",
                )

            assertTrue(written, "the account scope has no profile row and is always alive")
            assertNotNull(dao.get(OWNER, "", "profile", "p-1"), "and the shadow is written")
        }

    /**
     * The profile's owner does not decide whether it is alive.
     *
     * The guard asks one question: is the profile's row still there? It does not
     * ask whose the row is, and it must not — the owner column of a profile is
     * nullable, and it is null for an ordinary profile: a profile created before
     * an account signed in, and a profile created while one was signed in, both
     * carry no owner until a claim gives them one. A guard that asked for the
     * owner would refuse the pull of every account whose profiles were never
     * claimed, and it would refuse it in the one way nobody can see: the pull
     * would simply stop.
     *
     * The ownership question is answered elsewhere. The rows the pull writes are
     * keyed by the scope's own owner, so a scope that names another account's
     * profile writes into its own namespace and reads nobody else's rows; and
     * the profile's id is the primary key of the table, so one id is one profile
     * row and there is nothing for the check to confuse.
     */
    @Test
    fun `a profile is alive whoever its row says it belongs to`() =
        runTest {
            db.profileDao().upsert(profile("unowned", userId = null))
            db.profileDao().upsert(profile("other", userId = "another-account"))
            val shelf = db.syncDeadLetterDao()

            assertTrue(
                shelf.shelveInboundAndTrim(inboundRow(profileId = "unowned"), keep = 200),
                "a profile that belongs to nobody is alive",
            )
            assertTrue(
                shelf.shelveInboundAndTrim(inboundRow(profileId = "other"), keep = 200),
                "a profile that belongs to another account is alive as well",
            )
            assertTrue(
                db.syncStateDao().setLastLsnForLiveProfile(
                    ownerId = OWNER,
                    profileId = "unowned",
                    lsn = 7L,
                    adopted = stateRow(profileId = "unowned"),
                ),
                "and the cursor moves for a profile that belongs to nobody",
            )
            assertTrue(
                db.syncShadowDao().confirmPulledEntity(
                    ownerId = OWNER,
                    profileId = "other",
                    entityType = "task",
                    entityId = "e-1",
                    json = "{}",
                ),
                "and the shadow is written for a profile that belongs to another account",
            )
        }

    // ─── the helpers ────────────────────────────────────────────────────────

    // ─── the order of the delete and the writes ─────────────────────────────

    /**
     * The profile's row is deleted, and then the pull's writes are refused.
     *
     * This is the order that matters: the delete commits first, and the pull that
     * is still running writes afterwards. The write must find the profile gone and
     * refuse — every one of them, the shelf, the shadow, the cursor and the
     * successful-sync mark — because a row written now would outlive the profile it
     * describes, and a cursor written now would say the events before it are done
     * for a history that has just been erased.
     *
     * The delete here is the statement the production profile delete issues: the
     * profile's row is gone, and that is the truth about the profile's life.
     */
    @Test
    fun `the pull's writes are refused after the profile's row is deleted`() =
        runTest {
            db.profileDao().upsert(profile("alive"))

            // The pull writes while the profile is still there: all of it lands.
            assertTrue(db.syncDeadLetterDao().shelveInboundAndTrim(inboundRow(profileId = "alive"), keep = 200))
            assertTrue(
                db.syncShadowDao().confirmPulledEntity(
                    ownerId = OWNER,
                    profileId = "alive",
                    entityType = "task",
                    entityId = "e-1",
                    json = "{}",
                ),
            )
            assertTrue(
                db.syncStateDao().setLastLsnForLiveProfile(
                    ownerId = OWNER,
                    profileId = "alive",
                    lsn = 42L,
                    adopted = stateRow(profileId = "alive"),
                ),
            )

            // The delete commits: the profile's row is gone.
            db.profileDao().deleteById("alive")

            // Every write the pull could still make is refused.
            assertFalse(
                db.syncDeadLetterDao().shelveInboundAndTrim(inboundRow(profileId = "alive"), keep = 200),
                "the shelf takes nothing for a profile whose row is gone",
            )
            assertFalse(
                db.syncShadowDao().confirmPulledEntity(
                    ownerId = OWNER,
                    profileId = "alive",
                    entityType = "task",
                    entityId = "e-2",
                    json = "{}",
                ),
                "the shadow is not written for a profile whose row is gone",
            )
            assertFalse(
                db.syncStateDao().setLastLsnForLiveProfile(
                    ownerId = OWNER,
                    profileId = "alive",
                    lsn = 99L,
                    adopted = stateRow(profileId = "alive"),
                ),
                "the cursor does not move for a profile whose row is gone",
            )
            assertFalse(
                db.syncStateDao().recordSuccessfulSyncForLiveProfile(
                    ownerId = OWNER,
                    profileId = "alive",
                    at = 1_000L,
                    adopted = stateRow(profileId = "alive"),
                ),
                "the successful-sync mark is not stamped for a profile whose row is gone",
            )
            assertNull(
                db.syncStateDao().ensureRowForLiveProfile(OWNER, "alive", stateRow(profileId = "alive")),
                "and no row of state is created for a profile whose row is gone",
            )

            // Nothing of the refused writes is left behind: the cursor still says
            // where it said before, and the second shadow was not created.
            assertEquals(
                42L,
                assertNotNull(db.syncStateDao().get(OWNER, "alive")).lastLsn,
                "the cursor is where it was",
            )
            assertNull(
                db.syncStateDao().get(OWNER, "alive")?.lastSuccessfulSyncAt,
                "and the successful-sync mark was not stamped",
            )
            assertNull(
                db.syncShadowDao().get(OWNER, "alive", "task", "e-2"),
                "and the refused shadow was not created",
            )
            assertEquals(
                1,
                db.syncDeadLetterDao().getAll().size,
                "and the refused event was not shelved",
            )
        }

    @Test
    fun `a pull from an erased profile cannot shelve in its restored incarnation`() =
        runTest {
            SyncReliabilityFixture().use { disk ->
                disk.seed()
                val active = SyncReliabilitySeed.liveScope
                val event =
                    syncEvent {
                        serverLsn = 10
                        profileId = active.profileId
                        createdAt = 1L
                        data = JsonPrimitive("malformed")
                    }
                val api = HeldPull(event, active.ownerId)
                disk.engine(this, api, MutableClock(), active).use { engine ->
                    engine.registerApplyingHandler(DocType.Task, PullEventHandler(writer = fakeSyncDocumentWriter())) {
                        error("A malformed document must not be written")
                    }
                    val running = async { engine.syncOnce() }
                    api.requested.await()
                    val other = disk.anotherInstance()
                    val original = assertNotNull(other.profileDao().getById(active.profileId))
                    other.profileDao().deleteById(active.profileId)
                    other.profileDao().upsert(original)
                    api.resume.complete(Unit)

                    val pull = assertIs<SyncOutcome.Completed>(running.await()).pull
                    assertTrue(pull.isFailure)
                    assertTrue(
                        disk.db
                            .syncDeadLetterDao()
                            .getAll()
                            .isEmpty(),
                        "The old pull cannot write the restored profile's shelf",
                    )
                    assertNull(
                        disk.db
                            .syncStateDao()
                            .get(active.ownerId, active.profileId)
                            ?.lastSuccessfulSyncAt,
                    )
                }
            }
        }

    @Test
    fun `an account pull held across owner erase cannot restore erased diagnostics`() =
        runTest {
            SyncReliabilityFixture().use { disk ->
                disk.seed()
                val active = SyncScope.account(SyncReliabilitySeed.OWNER)
                val event =
                    syncEvent {
                        serverLsn = 10
                        entityType = DocType.Profile
                        createdAt = 1L
                        data = JsonPrimitive("malformed account document")
                    }
                val api = HeldPull(event, active.ownerId)
                disk.engine(this, api, MutableClock(), active).use { engine ->
                    engine.registerApplyingHandler(
                        DocType.Profile,
                        PullEventHandler(writer = fakeSyncDocumentWriter()),
                    ) {
                        error("A malformed document must not be written")
                    }
                    val running = async { engine.syncOnce() }
                    api.requested.await()
                    val other = disk.anotherInstance()
                    // AccountSwitcher erases while the departing account's session is still
                    // active. The database is shared, so the pull need not see any auth change.
                    OwnerScopedEraser(other).erase(OwnerRowIds(active.ownerId, emptyList(), listOf(active.ownerId)))
                    api.resume.complete(Unit)

                    val pull = assertIs<SyncOutcome.Completed>(running.await()).pull
                    assertTrue(pull.isFailure)
                    assertEquals(
                        0 to null,
                        disk.db
                            .syncDeadLetterDao()
                            .getAll()
                            .size to
                            disk.db.syncStateDao().get(active.ownerId, active.profileId),
                        "A completed owner erase must not be undone by in-flight work",
                    )
                }
            }
        }

    private class HeldPull(event: SyncEvent, ownerId: String) :
        FakeSyncApiClient(pullEvents = listOf(event), authenticatedAs = ownerId) {
        val requested = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()

        override suspend fun getEventsSince(
            sinceLsn: Long,
            limit: Int,
        ): List<SyncEvent> {
            requested.complete(Unit)
            resume.await()
            return super.getEventsSince(sinceLsn, limit)
        }
    }

    /** A profile row: the truth about a profile's life. */
    private fun profile(
        id: String,
        userId: String? = OWNER,
    ) = ProfileEntity(
        id = id,
        name = id,
        emoji = "🙂",
        colorIdx = 0,
        isDefault = false,
        createdAt = 0L,
        updatedAt = 0L,
        userId = userId,
    )

    /** An inbound row of the shelf. */
    private fun inboundRow(profileId: String) =
        SyncDeadLetterEntity(
            patchId =
                SyncDeadLetterEntity.corruptEventId(
                    ownerId = OWNER,
                    profileId = profileId,
                    lsn = 10L,
                    entityType = "task",
                    entityId = "e-10",
                ),
            ownerId = OWNER,
            profileId = profileId,
            entityId = "e-10",
            entityType = "task",
            payload = "{}",
            createdAt = 0L,
            failedAt = 0L,
            attempts = 1,
        )

    /** A row of sync state, used as the row a first write would create. */
    private fun stateRow(profileId: String) =
        SyncStateEntity(
            ownerId = OWNER,
            profileId = profileId,
            deviceId = "device-1",
        )

    private companion object {
        const val OWNER = "owner-1"
    }
}
