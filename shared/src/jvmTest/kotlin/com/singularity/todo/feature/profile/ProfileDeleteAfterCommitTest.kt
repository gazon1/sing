package com.singularity.todo.feature.profile

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.singularity.todo.core.attachments.AttachmentDao
import com.singularity.todo.core.attachments.AttachmentEntity
import com.singularity.todo.core.attachments.AttachmentStorage
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.ProfileEntity
import com.singularity.todo.core.database.RoomUnitOfWork
import com.singularity.todo.core.files.JvmFileSystem
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.sync.FakeSyncRepository
import com.singularity.todo.core.sync.SyncOutboxDao
import com.singularity.todo.core.sync.SyncRepository
import com.singularity.todo.core.wipe.ContentResetResult
import com.singularity.todo.core.wipe.ContentResetter
import com.singularity.todo.feature.profile.domain.port.ProfileDeleteOutcome
import com.singularity.todo.feature.profile.scopedUserIdFor
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The delete that committed, and the cleanup that did not.
 *
 * ## The two failures that look alike
 *
 * A delete is one transaction, and the transaction is followed by work that lives
 * outside it: the attachment files, the editor drafts. Two things can go wrong, and
 * they look the same from the outside — an exception comes out of the same call:
 *
 * - the **transaction** fails: the rows are back, the profile is still there, and
 *   the caller may try again;
 * - the **cleanup after the commit** fails: the rows are gone, the profile is gone,
 *   and what is left is work that is still owed.
 *
 * A caller that reads the second as the first leaves the application working as a
 * profile the database has already forgotten, and invites a second destructive run
 * over content that is already gone.
 *
 * ## Why a real database and a real store
 *
 * The transaction is a property of SQLite, and the active profile is a file. A fake
 * transaction cannot roll back, and a fake store cannot be left pointing at a
 * profile that is not there.
 */
@Tag("fast")
class ProfileDeleteAfterCommitTest {
    @Test
    fun `a cleanup that fails after the commit leaves the profile deleted and the process on the default profile`(
        @TempDir dir: File,
    ) = runTest {
        withFixture { fixture ->
            val database = fixture.database()
            seedProfiles(database)
            val storeScope = CoroutineScope(SupervisorJob() + testScheduler)
            try {
                val store = profileStateStore(storeScope, dir)
                store.edit { it[ACTIVE_PROFILE_KEY] = WORK }
                val repository =
                    repository(
                        database,
                        profileStateStore = store,
                        contentResetterProvider = { FailingCleanupResetter() },
                    )

                // The repository learns which profile the process works as from the
                // store, and it learns it asynchronously. The switch after the delete
                // is guarded by that value, so the test waits for it: a test that
                // raced it would read the guard as broken.
                repository.activeProfileId.first { it.value == WORK }

                val outcome =
                    repository
                        .deleteWithUnsentChanges(ProfileId.fromString(WORK), 0)
                        .getOrThrow()

                assertTrue(
                    outcome is ProfileDeleteOutcome.DeletedWithPendingCleanup,
                    "the delete committed and the cleanup after it is owed — the outcome " +
                        "must say that, and not that the delete failed: $outcome",
                )
                assertNull(
                    database.profileDao().getById(WORK),
                    "the transaction committed: the profile is gone",
                )
                assertEquals(
                    DEFAULT_PROFILE,
                    store.data.first()[ACTIVE_PROFILE_KEY],
                    "the process must not keep working as a profile the database has " +
                        "already forgotten",
                )
            } finally {
                storeScope.cancel()
            }
        }
    }

    @Test
    fun `a rollback leaves the profile and the active profile alone`(
        @TempDir dir: File,
    ) = runTest {
        withFixture { fixture ->
            val database = fixture.database()
            seedProfiles(database)
            val storeScope = CoroutineScope(SupervisorJob() + testScheduler)
            try {
                val store = profileStateStore(storeScope, dir)
                store.edit { it[ACTIVE_PROFILE_KEY] = WORK }
                val repository =
                    repository(
                        database,
                        profileStateStore = store,
                        contentResetterProvider = { ThrowingResetter() },
                    )

                repository.activeProfileId.first { it.value == WORK }

                val result = repository.deleteWithUnsentChanges(ProfileId.fromString(WORK), 0)

                assertTrue(result.isFailure, "the transaction failed, so the delete did not happen")
                assertNotNull(
                    database.profileDao().getById(WORK),
                    "the profile is still there: the transaction rolled back",
                )
                assertEquals(
                    WORK,
                    store.data.first()[ACTIVE_PROFILE_KEY],
                    "the process keeps working as the profile it was working as — the " +
                        "delete never happened",
                )
            } finally {
                storeScope.cancel()
            }
        }
    }

    /**
     * A repeated delete of a profile that is already gone does not wipe it again.
     *
     * The second request finds no profile: there is nothing to delete, and nothing
     * to wipe. A second destructive run over content that is already gone is how a
     * delete turns into damage.
     */
    @Test
    fun `a repeated delete of a profile that is already gone does not wipe it again`() =
        runTest {
            withFixture { fixture ->
                val database = fixture.database()
                seedProfiles(database)
                val resetter = RecordingResetter()
                val repository = repository(database, contentResetterProvider = { resetter })

                repository.deleteWithUnsentChanges(ProfileId.fromString(WORK), 0).getOrThrow()
                assertEquals(1, resetter.wipes, "the first delete wipes the content")

                val outcome = repository.deleteWithUnsentChanges(ProfileId.fromString(WORK), 0).getOrThrow()

                assertEquals(
                    ProfileDeleteOutcome.Deleted,
                    outcome,
                    "the profile is gone, and that is what the second request reports",
                )
                assertEquals(
                    1,
                    resetter.wipes,
                    "the second request must not run the destructive path again — there " +
                        "is nothing left to wipe",
                )
            }
        }

    /**
     * The plain delete reports success when the cleanup after the commit failed.
     *
     * The profile is gone. Saying the delete failed would invite a second attempt
     * at deleting a profile that is not there.
     */
    @Test
    fun `the plain delete reports success when the cleanup after the commit failed`() =
        runTest {
            withFixture { fixture ->
                val database = fixture.database()
                seedProfiles(database)
                val repository =
                    repository(
                        database,
                        contentResetterProvider = { FailingCleanupResetter() },
                    )

                val result = repository.delete(ProfileId.fromString(WORK))

                assertTrue(result.isSuccess, "the profile is gone: the delete happened")
                assertNull(
                    database.profileDao().getById(WORK),
                    "the profile is gone",
                )
            }
        }

    /**
     * A cancellation after the commit does not leave the process on a profile that
     * is gone.
     *
     * The transaction committed, and the work that waits for the commit was
     * interrupted — the caller stopped listening halfway through the cleanup. The
     * profile is gone from the database, and the process must not go on working as
     * it: the switch to the default profile is the first thing that waits for the
     * commit, so an interruption of the cleanup cannot take it away.
     */
    @Test
    fun `a cancellation after the commit leaves the profile deleted and the process on the default profile`(
        @TempDir dir: File,
    ) = runTest {
        withFixture { fixture ->
            val database = fixture.database()
            seedProfiles(database)
            val storeScope = CoroutineScope(SupervisorJob() + testScheduler)
            try {
                val store = profileStateStore(storeScope, dir)
                store.edit { it[ACTIVE_PROFILE_KEY] = WORK }
                val repository =
                    repository(
                        database,
                        profileStateStore = store,
                        contentResetterProvider = { CancellingCleanupResetter() },
                    )

                repository.activeProfileId.first { it.value == WORK }

                assertFailsWith<CancellationException> {
                    repository.deleteWithUnsentChanges(ProfileId.fromString(WORK), 0)
                }

                assertNull(
                    database.profileDao().getById(WORK),
                    "the transaction committed before the interruption: the profile is gone",
                )
                assertEquals(
                    DEFAULT_PROFILE,
                    store.data.first()[ACTIVE_PROFILE_KEY],
                    "the process must not keep working as a profile the database has " +
                        "already forgotten, even when the cleanup after the commit was " +
                        "interrupted",
                )
            } finally {
                storeScope.cancel()
            }
        }
    }

    /**
     * A cancellation during the first cleanup does not skip the rest of the work.
     *
     * The transaction committed, and the caller stopped listening while the first
     * piece of work after the commit was still running. The work that waits for the
     * commit is a set of obligations — the drafts, then the attachment files — and
     * the caller going away is not a reason to leave the rest of the set unstarted:
     * the drafts have no journal of their own, so a set that stops halfway leaves
     * the drafts of a deleted profile in the store for good, with nobody left to
     * clear them.
     *
     * So every obligation runs, and the cancellation still reaches the caller: the
     * profile is gone, the process is on the default profile, and the operation says
     * it was cancelled.
     */
    @Test
    fun `a cancellation during the first cleanup does not skip the remaining post-commit work`(
        @TempDir dir: File,
    ) = runTest {
        withFixture { fixture ->
            val database = fixture.database()
            seedProfiles(database)
            val storeScope = CoroutineScope(SupervisorJob() + testScheduler)
            try {
                val store = profileStateStore(storeScope, dir)
                store.edit { it[ACTIVE_PROFILE_KEY] = WORK }
                val firstStarted = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val secondRan = CompletableDeferred<Unit>()
                val resetter = TwoStepCleanupResetter(firstStarted, release, secondRan)
                val repository =
                    repository(
                        database,
                        profileStateStore = store,
                        contentResetterProvider = { resetter },
                    )

                repository.activeProfileId.first { it.value == WORK }

                // The delete runs in its own coroutine, so the test can stop
                // listening the way a caller that goes away does.
                val call = async { repository.deleteWithUnsentChanges(ProfileId.fromString(WORK), 0) }

                // The transaction has committed and the first piece of work after it
                // has begun.
                firstStarted.await()

                // The caller stops listening.
                call.cancel()

                // The work that waits for the commit is not the caller's to
                // interrupt: it runs to the end, so the first piece of it is let go
                // and the rest of the set still gets its turn.
                release.complete(Unit)
                call.join()

                assertFailsWith<CancellationException> {
                    call.await()
                }
                assertTrue(
                    secondRan.isCompleted,
                    "the second piece of work after the commit still owed its turn, and " +
                        "a cancellation of the caller is not a reason to skip it",
                )
                assertNull(
                    database.profileDao().getById(WORK),
                    "the transaction committed before the interruption: the profile is gone",
                )
                assertEquals(
                    DEFAULT_PROFILE,
                    store.data.first()[ACTIVE_PROFILE_KEY],
                    "the process must not keep working as a profile the database has " +
                        "already forgotten, even when the cleanup after the commit was " +
                        "interrupted",
                )
                assertEquals(
                    1,
                    resetter.wipes,
                    "the profile was wiped once: the interruption is not a reason to " +
                        "run the destructive path again",
                )
            } finally {
                storeScope.cancel()
            }
        }
    }

    /**
     * A cancellation before the commit leaves everything alone.
     *
     * The interruption happened inside the transaction, so the transaction rolled
     * back: the profile is still there, the process still works as it, and there is
     * nothing to clean up and nothing to retry.
     */
    @Test
    fun `a cancellation before the commit leaves the profile and the active profile alone`(
        @TempDir dir: File,
    ) = runTest {
        withFixture { fixture ->
            val database = fixture.database()
            seedProfiles(database)
            val storeScope = CoroutineScope(SupervisorJob() + testScheduler)
            try {
                val store = profileStateStore(storeScope, dir)
                store.edit { it[ACTIVE_PROFILE_KEY] = WORK }
                val repository =
                    repository(
                        database,
                        profileStateStore = store,
                        contentResetterProvider = { CancellingResetter() },
                    )

                repository.activeProfileId.first { it.value == WORK }

                assertFailsWith<CancellationException> {
                    repository.deleteWithUnsentChanges(ProfileId.fromString(WORK), 0)
                }

                assertNotNull(
                    database.profileDao().getById(WORK),
                    "the transaction rolled back: the profile is still there",
                )
                assertEquals(
                    WORK,
                    store.data.first()[ACTIVE_PROFILE_KEY],
                    "the process keeps working as the profile it was working as — the " +
                        "delete never happened",
                )
            } finally {
                storeScope.cancel()
            }
        }
    }

    /** The fixture the tests run against: a real database in a file of its own. */
    private suspend fun TestScope.withFixture(block: suspend (DatabaseTestFixture) -> Unit) {
        val fixture = DatabaseTestFixture.onDisk()
        try {
            block(fixture)
        } finally {
            fixture.close()
        }
    }

    /**
     * A rollback of the delete leaves the attachment row and its file in step.
     *
     * ## The hole this closes
     *
     * The delete's content wipe used to delete the attachment **files** inside the
     * delete's transaction. A file is not a row: a rollback brings the row back and
     * cannot bring the file back. The rows and the files were left out of step -
     * the bytes gone, the row back, a row pointing at a file that is not there.
     *
     * The wipe now deletes the files only after the commit that made them
     * necessary, and this carrier says what that buys: the rollback of the delete's
     * transaction leaves the row **and** the file, so the two are still talking about
     * the same attachment afterwards.
     *
     * The wipe here is a double that does what the production wipe does - the row
     * goes inside the transaction, the file waits for the commit - and then fails, so
     * the transaction rolls back.
     */
    @Test
    fun `a rollback of the delete leaves the attachment row and its file in step`() =
        runTest {
            withFixture { fixture ->
                val database = fixture.database()
                seedProfiles(database)
                val storage =
                    AttachmentStorage(
                        fs = JvmFileSystem(),
                        dir = fixture.directory().absolutePath,
                    )
                val path =
                    storage
                        .saveBytes(
                            taskId = "task-1",
                            id = ATTACHMENT_ID,
                            data = "bytes".encodeToByteArray(),
                            ext = "txt",
                        ).getOrThrow()
                val scoped =
                    scopedUserIdFor(
                        ProfileId.fromString(WORK),
                        UserId.fromString(ACCOUNT),
                    ).value
                database.attachmentDao().upsert(
                    AttachmentEntity(
                        id = ATTACHMENT_ID,
                        taskId = "task-1",
                        userId = scoped,
                        type = "File",
                        localPath = path,
                        createdAt = 0L,
                        updatedAt = 0L,
                    ),
                )

                val repository =
                    repository(
                        database,
                        contentResetterProvider = {
                            FailingAfterDeletingTheRowResetter(
                                dao = database.attachmentDao(),
                                storage = storage,
                                path = path,
                                scopedUserId = scoped,
                            )
                        },
                    )

                val result = repository.deleteWithUnsentChanges(ProfileId.fromString(WORK), 0)

                assertTrue(result.isFailure, "the transaction failed, so the delete did not happen")
                assertNotNull(
                    database.profileDao().getById(WORK),
                    "the profile is still there: the transaction rolled back",
                )
                assertEquals(
                    1,
                    database.attachmentDao().listAllForUser(scoped).size,
                    "the attachment row is back after the rollback - it was deleted inside " +
                        "the transaction that rolled back",
                )
                assertTrue(
                    storage.fileExists(path),
                    "the file is still there too: the deletion of the file waits for the " +
                        "commit, so a rollback cannot leave a row pointing at bytes that " +
                        "are not there",
                )
            }
        }

    /**
     * A wipe that deletes the row inside the transaction and the file after the
     * commit - and then fails, so the transaction rolls back.
     */
    private class FailingAfterDeletingTheRowResetter(
        private val dao: AttachmentDao,
        private val storage: AttachmentStorage,
        private val path: String,
        private val scopedUserId: String,
    ) : ContentResetter {
        override suspend fun resetContent(afterCommit: ((suspend () -> Unit) -> Unit)?): ContentResetResult {
            dao.deleteAllForUser(scopedUserId)
            afterCommit?.invoke { storage.deleteFile(path) }
            error("the transaction fails after the wipe")
        }
    }

    /** The file that says which profile the process works as. */
    private fun profileStateStore(
        scope: CoroutineScope,
        dir: File,
    ) = PreferenceDataStoreFactory.create(scope = scope) {
        File(dir, "profile_state.preferences_pb")
    }

    /** The repository under test, over the fixture's database. */
    private fun TestScope.repository(
        database: AppDatabase,
        profileStateStore: androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>? = null,
        currentUserProvider: () -> ProfileAwareCurrentUser? = {
            FakeProfileAwareCurrentUser(initialUserId = UserId.fromString(ACCOUNT))
        },
        syncOutboxDaoProvider: () -> SyncOutboxDao? = { database.syncOutboxDao() },
        unitOfWorkProvider: () -> com.singularity.todo.core.database.UnitOfWork? = { RoomUnitOfWork(database) },
        // The queue the deleted profile's tombstone is written to: a profile that is
        // deleted locally and never announced is a profile the other devices keep.
        syncRepositoryProvider: () -> SyncRepository? = { FakeSyncRepository(this) },
        contentResetterProvider: () -> ContentResetter? = { null },
    ): ProfileRepositoryImpl =
        ProfileRepositoryImpl(
            profileDao = database.profileDao(),
            profileStateStore = profileStateStore,
            clock = FakeClock(),
            scope = backgroundScope,
            collaborators =
                ProfileRepositoryCollaborators(
                    contentResetterProvider = contentResetterProvider,
                    currentUserProvider = currentUserProvider,
                    syncOutboxDaoProvider = syncOutboxDaoProvider,
                    unitOfWorkProvider = unitOfWorkProvider,
                    syncRepositoryProvider = syncRepositoryProvider,
                ),
        )

    /** The two profiles a delete needs: the one it removes and the one it keeps. */
    private suspend fun seedProfiles(database: AppDatabase) {
        database.profileDao().upsert(
            ProfileEntity(
                id = DEFAULT_PROFILE,
                name = "Default",
                emoji = "HOME",
                colorIdx = 0,
                isDefault = true,
                createdAt = 0L,
                updatedAt = 0L,
                userId = ACCOUNT,
            ),
        )
        database.profileDao().upsert(
            ProfileEntity(
                id = WORK,
                name = "Work",
                emoji = "CASE",
                colorIdx = 1,
                isDefault = false,
                createdAt = 1L,
                updatedAt = 1L,
                userId = ACCOUNT,
            ),
        )
    }

    /**
     * A resetter whose cleanup after the commit fails.
     *
     * The failure is in the work that waits for the commit, not in the rows: the
     * transaction commits, and then the cleanup trips.
     */
    private class FailingCleanupResetter : ContentResetter {
        override suspend fun resetContent(afterCommit: ((suspend () -> Unit) -> Unit)?): ContentResetResult {
            afterCommit?.invoke { throw CleanupUnavailable() }
            return ContentResetResult(emptyList())
        }
    }

    /** A resetter whose own work fails, so the transaction never commits. */
    private class ThrowingResetter : ContentResetter {
        override suspend fun resetContent(afterCommit: ((suspend () -> Unit) -> Unit)?): ContentResetResult {
            error("the wipe fails")
        }
    }

    /**
     * A resetter whose cleanup after the commit is interrupted.
     *
     * The interruption is in the work that waits for the commit, not in the rows:
     * the transaction commits, and then the cleanup is cut short.
     */
    private class CancellingCleanupResetter : ContentResetter {
        override suspend fun resetContent(afterCommit: ((suspend () -> Unit) -> Unit)?): ContentResetResult {
            afterCommit?.invoke { throw CancellationException("the caller stopped listening") }
            return ContentResetResult(emptyList())
        }
    }

    /** A resetter that is interrupted inside the transaction, so it never commits. */
    private class CancellingResetter : ContentResetter {
        override suspend fun resetContent(afterCommit: ((suspend () -> Unit) -> Unit)?): ContentResetResult =
            throw CancellationException("the caller stopped listening")
    }

    /** A resetter that says how many times the destructive path ran. */
    private class RecordingResetter : ContentResetter {
        var wipes: Int = 0
            private set

        override suspend fun resetContent(afterCommit: ((suspend () -> Unit) -> Unit)?): ContentResetResult {
            wipes++
            return ContentResetResult(emptyList())
        }
    }

    /**
     * A resetter whose cleanup after the commit is two pieces of work.
     *
     * The first piece says it began and then waits for the test to let it go; the
     * second one says it ran. A set that skips the second piece when the caller
     * stops listening is the defect this test is about.
     */
    private class TwoStepCleanupResetter(
        private val firstStarted: CompletableDeferred<Unit>,
        private val release: CompletableDeferred<Unit>,
        private val secondRan: CompletableDeferred<Unit>,
    ) : ContentResetter {
        var wipes: Int = 0
            private set

        override suspend fun resetContent(afterCommit: ((suspend () -> Unit) -> Unit)?): ContentResetResult {
            wipes++
            afterCommit?.invoke {
                firstStarted.complete(Unit)
                release.await()
            }
            afterCommit?.invoke { secondRan.complete(Unit) }
            return ContentResetResult(emptyList())
        }
    }

    /** The failure the cleanup after the commit raises. */
    private class CleanupUnavailable : RuntimeException("the cleanup is down")

    private companion object {
        const val ACCOUNT = "account-a"
        const val DEFAULT_PROFILE = "default"
        const val WORK = "work"
        const val ATTACHMENT_ID = "attachment-1"

        /**
         * The key the active profile is stored under.
         *
         * Spelled out here rather than imported, because the *name* is the contract:
         * the file of a user who ran the previous version holds this key.
         */
        val ACTIVE_PROFILE_KEY = stringPreferencesKey("active_profile_id")
    }
}
