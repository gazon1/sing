package com.singularity.todo.feature.profile

import com.singularity.todo.core.auth.CurrentUser
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.NoteEntity
import com.singularity.todo.core.database.ProfileEntity
import com.singularity.todo.core.database.RoomUnitOfWork
import com.singularity.todo.core.database.textIndex
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.repository.ProfileScopeGoneException
import com.singularity.todo.core.sync.FakeSyncRepository
import com.singularity.todo.core.sync.SyncDeadLetterEntity
import com.singularity.todo.core.sync.SyncStateEntity
import com.singularity.todo.core.wipe.ContentResetResult
import com.singularity.todo.core.wipe.ContentResetter
import com.singularity.todo.feature.notes.data.NotesRepositoryImpl
import com.singularity.todo.feature.notes.toNote
import com.singularity.todo.feature.profile.domain.port.ProfileDeleteOutcome
import com.singularity.todo.test.fakes.FakeAuthRepository
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AutoClose
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The other side of the race: the pull committed first, and the delete comes after.
 *
 * ## What this pins
 *
 * The other half of the ordering is already pinned by
 * `SyncProfileLivenessGuardTest`: the delete commits first, and the pull's writes
 * that follow are refused. This suite pins the other order — the pull commits
 * first, and the delete comes after — because a guard that only ever sees one
 * order proves half a thing.
 *
 * The delete is the production one: [ProfileRepositoryImpl.deleteWithUnsentChanges]
 * over the real database, the real profile DAO, the real queue and the real unit
 * of work. What it does to the sync engine's rows is not a matter of taste — it is
 * what the code does, and this suite reads the code's behaviour rather than a
 * description of it.
 *
 * ## What the delete really takes
 *
 * The delete is the profile's content plus the profile's row: the content reset
 * empties the profile (its documents go with it), and then the profile's row is
 * removed. The sync engine's bookkeeping is a different thing — the reset's own
 * inventory says so (`docs/architecture/wipe-inventory.md`): the cursor, the
 * shadow, the queue and the shelf are the engine's rows, not the profile's
 * content, and a reset must not touch them. The queue has to stay for a second
 * reason: the tombstones the wipe enqueues are how the server learns that the
 * rows are gone, and clearing the queue would throw them away.
 *
 * So the rows of the sync engine survive the delete of the profile they are
 * keyed by. They are inert: the guard refuses every write for a profile that is
 * not there, so nothing can move the cursor, shelve an event or stamp a
 * successful sync for a profile that has been deleted. What the cursor of a
 * deleted profile is worth, and who should take it, is the open half of #3713 -
 * this suite says what happens today, and does not decide it.
 *
 * ## Why a real database
 *
 * The claim under test is a claim about statements: what the delete's SQL takes
 * and what it leaves. A fake cannot answer it.
 */
@Tag("slow")
@Tag("slow:data")
class ProfileDeleteSyncStateTest {
    @field:AutoClose
    private val fixture = DatabaseTestFixture.onDisk()

    private val db: AppDatabase by lazy { fixture.database("profile-delete-sync") }

    /**
     * A pull that committed before the delete, and a delete that comes after it.
     *
     * The order is the whole point: the pull's writes land while the profile is
     * there, and the delete takes the profile away afterwards. The delete must
     * not leave the pull able to write into a profile that is gone, and the pull's
     * rows must not keep the cursor moving for a profile that is gone.
     */
    @Test
    fun `a pull that committed before the delete leaves a profile that cannot be written to`() =
        runTest {
            seedProfiles()
            val writerDb = fixture.anotherInstance("profile-delete-sync")
            val profiles =
                ProfileRepositoryImpl(
                    profileDao = writerDb.profileDao(),
                    profileStateStore = null,
                    clock = FakeClock(),
                    scope = backgroundScope,
                    fixedProfileId = ProfileId.fromString(WORK),
                )
            val identity =
                ProfileAwareCurrentUser(
                    CurrentUser(FakeAuthRepository(Session.Anonymous(UserId(OWNER))), backgroundScope),
                    profiles,
                    backgroundScope,
                )
            val notes =
                NotesRepositoryImpl(
                    noteDao = writerDb.noteDao(),
                    textIndex = writerDb.textIndex(identity),
                    clock = FakeClock(),
                    currentUser = identity,
                    syncRepository = FakeSyncRepository(),
                    unitOfWork = RoomUnitOfWork(writerDb),
                )
            notes.upsert(note().toNote())
            assertEquals(1, db.noteDao().listAllForUser(SCOPED_USER).size)

            writeThePullsRows()
            deleteTheProfile()
            assertTheProfileAndItsContentAreGone()
            assertThePullIsRefused()
            assertFailsWith<ProfileScopeGoneException> { notes.upsert(note().toNote()) }
            assertTheProfileAndItsContentAreGone()
        }

    /**
     * The pull's writes, while the profile is still there.
     *
     * The order is the point: these land first, and the delete comes after.
     */
    private suspend fun writeThePullsRows() {
        assertTrue(
            db.syncDeadLetterDao().shelveInboundAndTrim(inboundRow(), keep = 200),
            "the event is shelved for a profile that is there",
        )
        assertTrue(
            db.syncShadowDao().confirmPulledEntity(
                ownerId = OWNER,
                profileId = WORK,
                entityType = "task",
                entityId = "e-1",
                json = "{}",
            ),
            "the shadow is written for a profile that is there",
        )
        assertTrue(
            db.syncStateDao().setLastLsnForLiveProfile(
                ownerId = OWNER,
                profileId = WORK,
                lsn = 42L,
                adopted = stateRow(),
            ),
            "the cursor moves for a profile that is there",
        )
    }

    /** The delete, through the production repository. */
    private suspend fun deleteTheProfile() {
        val outcome = repository().deleteWithUnsentChanges(ProfileId.fromString(WORK), 0)

        assertEquals(
            ProfileDeleteOutcome.Deleted,
            outcome.getOrThrow(),
            "the delete goes through: the profile's queue holds what the caller was shown",
        )
    }

    /** The profile is gone, and its content went with it. */
    private suspend fun assertTheProfileAndItsContentAreGone() {
        assertNull(db.profileDao().getById(WORK), "the profile's row is gone")
        assertTrue(
            db.noteDao().listAllForUser(SCOPED_USER).isEmpty(),
            "the profile's documents are gone: the delete emptied the profile before it removed its row",
        )
    }

    /** And nothing the pull can do reaches the gone profile any more. */
    private suspend fun assertThePullIsRefused() {
        assertFalse(
            db.syncDeadLetterDao().shelveInboundAndTrim(inboundRow(), keep = 200),
            "the shelf takes nothing for a profile that is gone",
        )
        assertFalse(
            db.syncShadowDao().confirmPulledEntity(
                ownerId = OWNER,
                profileId = WORK,
                entityType = "task",
                entityId = "e-2",
                json = "{}",
            ),
            "the shadow is not written for a profile that is gone",
        )
        assertFalse(
            db.syncStateDao().setLastLsnForLiveProfile(
                ownerId = OWNER,
                profileId = WORK,
                lsn = 99L,
                adopted = stateRow(),
            ),
            "the cursor does not move for a profile that is gone",
        )
        assertFalse(
            db.syncStateDao().recordSuccessfulSyncForLiveProfile(
                ownerId = OWNER,
                profileId = WORK,
                at = 1_000L,
                adopted = stateRow(),
            ),
            "the successful-sync mark is not stamped for a profile that is gone",
        )
        assertNull(
            db.syncShadowDao().get(OWNER, WORK, "task", "e-2"),
            "and the refused shadow was not created",
        )
        assertEquals(
            42L,
            assertNotNull(db.syncStateDao().get(OWNER, WORK)).lastLsn,
            "and the cursor is where the pull left it",
        )
        assertNull(
            db.syncStateDao().get(OWNER, WORK)?.lastSuccessfulSyncAt,
            "and the successful-sync mark was not stamped",
        )
        assertEquals(
            1,
            db.syncDeadLetterDao().getAll().size,
            "and the refused event was not shelved",
        )
    }

    /**
     * What the delete leaves of the sync engine's rows.
     *
     * The delete empties the profile and removes its row. The sync engine's rows
     * are the engine's, and the reset's inventory says a reset must not touch
     * them — so they are still there after the delete, keyed by a profile that is
     * gone.
     *
     * This is the row the open half of #3713 is about: the cursor of a deleted
     * profile is a position in a history that has been erased, and the profile id
     * is the only way back to it (a restore that brings the profile row back
     * would find the old cursor waiting). Whether the delete should take it is a
     * decision about what a profile delete removes, and it is not this PR's to
     * make — so this suite says what happens today.
     */
    @Test
    fun `the delete leaves the sync engine's rows of the deleted profile`() =
        runTest {
            seedProfiles()
            db.noteDao().upsert(note())
            db.syncDeadLetterDao().shelveInboundAndTrim(inboundRow(), keep = 200)
            db.syncShadowDao().confirmPulledEntity(
                ownerId = OWNER,
                profileId = WORK,
                entityType = "task",
                entityId = "e-1",
                json = "{}",
            )
            db.syncStateDao().setLastLsnForLiveProfile(
                ownerId = OWNER,
                profileId = WORK,
                lsn = 42L,
                adopted = stateRow(),
            )

            val outcome = repository().deleteWithUnsentChanges(ProfileId.fromString(WORK), 0)

            assertEquals(
                ProfileDeleteOutcome.Deleted,
                outcome.getOrThrow(),
                "the delete goes through",
            )

            assertNull(db.profileDao().getById(WORK), "the profile's row is gone")
            assertEquals(
                1,
                db.syncDeadLetterDao().getAll().size,
                "the shelf's row is the engine's, and the delete does not take it",
            )
            assertNotNull(
                db.syncShadowDao().get(OWNER, WORK, "task", "e-1"),
                "the shadow's row is the engine's, and the delete does not take it",
            )
            assertEquals(
                42L,
                assertNotNull(db.syncStateDao().get(OWNER, WORK)).lastLsn,
                "the cursor's row is the engine's, and the delete does not take it",
            )
        }

    // -- the helpers ---------------------------------------------------------

    /**
     * The production delete, over the fixture's database.
     *
     * The content resetter is the one thing that is not production here: the real
     * one coordinates twenty repositories and seventeen DAOs, and the wipe it
     * performs over the profile's documents is pinned by
     * `ProfileContentWipeTest`. What this suite is about is the delete's own
     * statements — the reset, then the profile's row — and the sync engine's rows
     * around them, so the resetter stands in for the wipe and deletes the
     * profile's documents with the statement the wipe uses.
     */
    private fun repository(): ProfileRepositoryImpl =
        ProfileRepositoryImpl(
            profileDao = db.profileDao(),
            profileStateStore = null,
            clock = FakeClock(),
            scope = CoroutineScope(SupervisorJob()),
            collaborators =
                ProfileRepositoryCollaborators(
                    contentResetterProvider = { ProfileDocumentsResetter(db, SCOPED_USER) },
                    currentUserProvider = {
                        FakeProfileAwareCurrentUser(initialUserId = UserId.fromString(OWNER))
                    },
                    syncOutboxDaoProvider = { db.syncOutboxDao() },
                    unitOfWorkProvider = { RoomUnitOfWork(db) },
                    // The delete announces the profile's removal as a document in the
                    // account scope, so it needs a queue to write it to. The queue is a
                    // fake here: what this suite is about is the delete's own
                    // statements, not the patch they carry.
                    syncRepositoryProvider = { FakeSyncRepository() },
                ),
        )

    /** The two profiles a delete needs: the one it removes and the one it keeps. */
    private suspend fun seedProfiles() {
        db.profileDao().upsert(
            ProfileEntity(
                id = DEFAULT_PROFILE,
                name = "Default",
                emoji = "HOME",
                colorIdx = 0,
                isDefault = true,
                createdAt = 0L,
                updatedAt = 0L,
                userId = OWNER,
            ),
        )
        db.profileDao().upsert(
            ProfileEntity(
                id = WORK,
                name = "Work",
                emoji = "CASE",
                colorIdx = 1,
                isDefault = false,
                createdAt = 1L,
                updatedAt = 1L,
                userId = OWNER,
            ),
        )
    }

    /** A document of the profile: a note under the profile's scoped user id. */
    private fun note() =
        NoteEntity(
            id = "n-1",
            userId = SCOPED_USER,
            bodyMarkdown = "a note of the profile",
            bodyHtml = null,
            parentNoteId = null,
            createdAt = 0L,
            updatedAt = 0L,
            deletedAt = null,
            archivedAt = null,
        )

    /** The inbound row the pull shelves. */
    private fun inboundRow() =
        SyncDeadLetterEntity(
            patchId =
                SyncDeadLetterEntity.corruptEventId(
                    ownerId = OWNER,
                    profileId = WORK,
                    lsn = 10L,
                    entityType = "task",
                    entityId = "e-10",
                ),
            ownerId = OWNER,
            profileId = WORK,
            entityId = "e-10",
            entityType = "task",
            payload = "{}",
            createdAt = 0L,
            failedAt = 0L,
            attempts = 1,
        )

    /** The row of state a first write would create. */
    private fun stateRow() =
        SyncStateEntity(
            ownerId = OWNER,
            profileId = WORK,
            deviceId = "device-1",
        )

    /**
     * The wipe, standing in for the real one.
     *
     * It deletes the profile's documents with the statement the wipe uses, and it
     * touches nothing else — the sync engine's rows are the engine's, and the
     * wipe's inventory says a reset must not take them.
     */
    private class ProfileDocumentsResetter(private val db: AppDatabase, private val scopedUserId: String) :
        ContentResetter {
        override suspend fun resetContent(afterCommit: ((suspend () -> Unit) -> Unit)?): ContentResetResult {
            db.noteDao().deleteAllForUser(scopedUserId)
            return ContentResetResult(listOf("notes"))
        }
    }

    private companion object {
        const val OWNER = "account-a"
        const val DEFAULT_PROFILE = "default"
        const val WORK = "work"

        /** The scoped user id of the profile: the profile's rows are keyed by it. */
        const val SCOPED_USER = "$WORK/$OWNER"
    }
}
