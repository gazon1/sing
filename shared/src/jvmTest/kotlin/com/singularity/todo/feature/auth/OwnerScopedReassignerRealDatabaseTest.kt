package com.singularity.todo.feature.auth

import androidx.sqlite.execSQL
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.NoteEntity
import com.singularity.todo.core.database.ProfileEntity
import com.singularity.todo.core.database.RoomUnitOfWork
import com.singularity.todo.core.database.TaskEntity
import com.singularity.todo.core.database.UnitOfWork
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.sync.SyncDeadLetterEntity
import com.singularity.todo.core.sync.SyncOutboxEntity
import com.singularity.todo.core.sync.SyncShadowEntity
import com.singularity.todo.core.sync.SyncStateEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

/**
 * The transfer of a local account onto a signed-in one, against a real database.
 *
 * ## Why this is a separate file and not a case in the fake-based suite
 *
 * The claim of this class is that a failed transfer leaves the database as it was —
 * and a fake cannot carry that claim: it holds its rows in maps and undoes nothing.
 * The failure has to be planted in the database itself (a trigger that refuses the
 * second UPDATE) and the outcome has to be read back from the database, or the test
 * proves only that an exception was thrown.
 */
@Tag("slow")
@Tag("slow:data")
class OwnerScopedReassignerRealDatabaseTest {
    @Test
    fun `a transfer that fails on its second table leaves every row with its old owner`() =
        runTest {
            DatabaseTestFixture.onDisk().use { fixture ->
                val db = fixture.database()
                val local = UserId(LOCAL_OWNER)
                val account = UserId(ACCOUNT_OWNER)
                seed(db, local)
                // The first table moved; the second one refuses to.
                refuse(
                    fixture,
                    "CREATE TRIGGER fail_reassign_notes BEFORE UPDATE ON notes " +
                        "BEGIN SELECT RAISE(ABORT, 'transfer failed'); END",
                )

                assertFailsWith<Exception> {
                    OwnerScopedReassigner(db).reassign(mapping(db, local, account))
                }

                assertEquals(LOCAL_OWNER, db.taskDao().getById(TASK_ID)?.userId, "the moved task stayed put")
                assertEquals(
                    LOCAL_OWNER,
                    db
                        .noteDao()
                        .listAllForUser(LOCAL_OWNER)
                        .first()
                        .userId,
                )
                assertEquals(LOCAL_OWNER, db.profileDao().getById(PROFILE_ID)?.userId, "the profile stayed put")
                assertEquals(1, db.syncOutboxDao().countForOwner(LOCAL_OWNER))
                assertEquals(0, db.syncOutboxDao().countForOwner(ACCOUNT_OWNER))
                assertEquals(1, db.syncDeadLetterDao().countForOwner(LOCAL_OWNER))
                assertEquals(0, db.syncDeadLetterDao().countForOwner(ACCOUNT_OWNER))
                assertEquals(1, db.syncShadowDao().countForOwner(LOCAL_OWNER))
                assertEquals(0, db.syncShadowDao().countForOwner(ACCOUNT_OWNER))
                assertNotNull(db.syncStateDao().get(LOCAL_OWNER, DEFAULT_PROFILE), "the local cursor stayed")
                assertEquals(99L, db.syncStateDao().get(ACCOUNT_OWNER, DEFAULT_PROFILE)?.lastLsn)
                assertEquals(
                    ACCOUNT_OWNER,
                    db.taskDao().getById(ACCOUNT_TASK_ID)?.userId,
                    "the account's own row is untouched",
                )
            }
        }

    @Test
    fun `a transfer that fails on the profiles leaves the sync tables where they were`() =
        runTest {
            DatabaseTestFixture.onDisk().use { fixture ->
                val db = fixture.database()
                val local = UserId(LOCAL_OWNER)
                val account = UserId(ACCOUNT_OWNER)
                seed(db, local)
                // Every data table and every sync table moved; the ownership did not.
                refuse(
                    fixture,
                    "CREATE TRIGGER fail_reassign_profiles BEFORE UPDATE ON profiles " +
                        "BEGIN SELECT RAISE(ABORT, 'transfer failed'); END",
                )

                assertFailsWith<Exception> {
                    OwnerScopedReassigner(db).reassign(mapping(db, local, account))
                }

                assertEquals(LOCAL_OWNER, db.taskDao().getById(TASK_ID)?.userId)
                assertEquals(
                    LOCAL_OWNER,
                    db
                        .noteDao()
                        .listAllForUser(LOCAL_OWNER)
                        .first()
                        .userId,
                )
                assertEquals(LOCAL_OWNER, db.profileDao().getById(PROFILE_ID)?.userId)
                assertEquals(1, db.syncOutboxDao().countForOwner(LOCAL_OWNER))
                assertEquals(0, db.syncOutboxDao().countForOwner(ACCOUNT_OWNER))
                assertEquals(1, db.syncDeadLetterDao().countForOwner(LOCAL_OWNER))
                assertEquals(0, db.syncDeadLetterDao().countForOwner(ACCOUNT_OWNER))
                assertEquals(1, db.syncShadowDao().countForOwner(LOCAL_OWNER))
                assertEquals(0, db.syncShadowDao().countForOwner(ACCOUNT_OWNER))
                assertNotNull(db.syncStateDao().get(LOCAL_OWNER, DEFAULT_PROFILE), "the local cursor stayed")
                assertEquals(99L, db.syncStateDao().get(ACCOUNT_OWNER, DEFAULT_PROFILE)?.lastLsn)
                assertEquals(ACCOUNT_OWNER, db.taskDao().getById(ACCOUNT_TASK_ID)?.userId)
            }
        }

    @Test
    fun `a transfer that is cancelled before the commit leaves the rows where they were`() =
        runTest {
            DatabaseTestFixture.onDisk().use { fixture ->
                val db = fixture.database()
                val local = UserId(LOCAL_OWNER)
                val account = UserId(ACCOUNT_OWNER)
                seed(db, local)
                val transaction = RoomUnitOfWork(db)
                val cancelled =
                    object : UnitOfWork by transaction {
                        override suspend fun <R> write(block: suspend () -> R): R =
                            transaction.write {
                                val moved = block()
                                throw CancellationException("cancel the transfer before the commit: $moved")
                            }
                    }

                assertFailsWith<CancellationException> {
                    OwnerScopedReassigner(db, unitOfWork = cancelled).reassign(mapping(db, local, account))
                }

                assertEquals(LOCAL_OWNER, db.taskDao().getById(TASK_ID)?.userId)
                assertEquals(LOCAL_OWNER, db.profileDao().getById(PROFILE_ID)?.userId)
                assertEquals(1, db.syncOutboxDao().countForOwner(LOCAL_OWNER))
                assertNotNull(db.syncStateDao().get(LOCAL_OWNER, DEFAULT_PROFILE))
            }
        }

    // ── wiring ────────────────────────────────────────────────────────────────

    private suspend fun mapping(
        db: AppDatabase,
        local: UserId,
        account: UserId,
    ): OwnerIdMapping = OwnerRowIdResolver(db).resolveMapping(local, account)

    /** Plants a trigger that refuses the statement it is attached to. */
    private fun refuse(
        fixture: DatabaseTestFixture,
        sql: String,
    ) {
        fixture.connect().use { connection ->
            connection.execSQL(sql)
        }
    }

    /** A local owner with a profile, rows in two tables, and work in every sync table. */
    private suspend fun seed(
        db: AppDatabase,
        local: UserId,
    ) {
        db.profileDao().upsert(ProfileEntity(PROFILE_ID, "Work", "", 0, false, 1, 1, local.value))
        db.taskDao().upsert(task(TASK_ID, local.value))
        db.taskDao().upsert(task(ACCOUNT_TASK_ID, ACCOUNT_OWNER))
        db.noteDao().upsert(
            NoteEntity(
                id = NOTE_ID,
                userId = local.value,
                bodyMarkdown = "a note",
                bodyHtml = null,
                parentNoteId = null,
                createdAt = 1,
                updatedAt = 1,
                deletedAt = null,
                archivedAt = null,
            ),
        )
        db.syncOutboxDao().insert(
            SyncOutboxEntity(
                patchId = "queued",
                ownerId = local.value,
                profileId = DEFAULT_PROFILE,
                entityId = TASK_ID,
                entityType = "task",
                payload = "{}",
                createdAt = 1,
            ),
        )
        db.syncDeadLetterDao().insert(
            SyncDeadLetterEntity(
                patchId = "shelved",
                ownerId = local.value,
                profileId = DEFAULT_PROFILE,
                entityId = TASK_ID,
                entityType = "task",
                payload = "{}",
                createdAt = 1,
                failedAt = 2,
                attempts = 3,
            ),
        )
        db.syncShadowDao().upsert(
            SyncShadowEntity(
                ownerId = local.value,
                profileId = DEFAULT_PROFILE,
                entityType = "task",
                entityId = TASK_ID,
                confirmedJson = "{}",
            ),
        )
        db.syncStateDao().insertIfAbsent(SyncStateEntity(local.value, DEFAULT_PROFILE, lastLsn = 42))
        db.syncStateDao().insertIfAbsent(SyncStateEntity(ACCOUNT_OWNER, DEFAULT_PROFILE, lastLsn = 99))
    }

    private fun task(
        id: String,
        owner: String,
    ) = TaskEntity(
        id = id,
        title = "task $id",
        description = null,
        projectId = null,
        dueDate = null,
        dueTime = null,
        startDate = null,
        startTime = null,
        endDate = null,
        endTime = null,
        archivedAt = null,
        accentColor = null,
        emoji = null,
        completedAt = null,
        createdAt = 0L,
        updatedAt = 0L,
        userId = owner,
    )

    private companion object {
        const val LOCAL_OWNER = "local:dev-0"
        const val ACCOUNT_OWNER = "acct-1"
        const val PROFILE_ID = "prof-b"
        const val DEFAULT_PROFILE = "default"
        const val TASK_ID = "task-local"
        const val ACCOUNT_TASK_ID = "task-account"
        const val NOTE_ID = "note-local"
    }
}
