package com.singularity.todo.feature.profile

import com.singularity.todo.core.auth.CurrentUser
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.ProfileEntity
import com.singularity.todo.core.database.RoomUnitOfWork
import com.singularity.todo.core.database.textIndex
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.repository.ProfileScopeGoneException
import com.singularity.todo.core.sync.FakeSyncRepository
import com.singularity.todo.feature.profile.domain.port.ProfileDeleteOutcome
import com.singularity.todo.feature.profile.domain.port.ProfileRepository
import com.singularity.todo.feature.tasks.data.TaskRepositoryImpl
import com.singularity.todo.feature.tasks.domain.logic.DependencyValidatorImpl
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import com.singularity.todo.test.fakes.FakeAuthRepository
import com.singularity.todo.test.fakes.FakeClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AutoClose
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock

/**
 * A writer that still holds a deleted profile's identity must not save into it.
 *
 * ## The defect this exists for
 *
 * The scoped identity is a `StateFlow`, and a profile switch — or a delete — is
 * seen by the writers one dispatch later. A writer that holds the old identity
 * would save its rows into a profile that is gone: the rows are unreachable
 * (no reader holds that namespace any more) and unsent (nothing will ever push
 * them), so the user's work is simply gone.
 *
 * The guard cannot be a process-local one: a second graph — another window, a
 * second process — holds its own identity and its own copy of the truth. So the
 * guard asks the **database** whether the profile is still there, and it asks
 * inside the writer's own transaction: the delete and the write are then two
 * writes to one database, and the database serializes them.
 *
 * ## Why a real database
 *
 * The guarantee is a property of the database — of what a second connection sees
 * after the delete committed — and not of the guard's arithmetic. A fake profile
 * repository would only prove that the fake says the profile is gone.
 */
@Tag("fast")
class ProfileStaleWriterGuardTest {
    @field:AutoClose
    private val fixture = DatabaseTestFixture.onDisk()

    private val db: AppDatabase by lazy { fixture.database() }

    @Test
    fun `a write into a deleted profile is refused and nothing is saved`() =
        runTest {
            val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
            try {
                seedProfiles(db)
                val owner = Graph(db, scope)

                val outcome =
                    owner.repository
                        .deleteWithUnsentChanges(ProfileId.fromString(WORK), 0)
                        .getOrThrow()
                assertEquals(
                    ProfileDeleteOutcome.Deleted,
                    outcome,
                    "the profile is gone before the writer arrives",
                )

                // Another part of the app still holds the deleted profile's identity:
                // its scoped user id is the one the profile had.
                val stale = currentUser(owner.repository, scope)
                stale.switchToProfileNow(ProfileId.fromString(WORK))
                val sync = FakeSyncRepository()
                val tasks = taskRepository(db, stale, sync)

                val result = tasks.create(task("t1", stale.scopedUserId.value))

                assertTrue(result.isFailure, "the write into a deleted profile is refused")
                assertTrue(
                    result.exceptionOrNull() is ProfileScopeGoneException,
                    "the refusal says the profile is gone: ${result.exceptionOrNull()}",
                )
                assertNull(
                    db.taskDao().getByIdForUser("t1", "$WORK/$ACCOUNT"),
                    "no row is left in the deleted profile",
                )
                assertTrue(
                    sync.enqueuedEntities.isEmpty(),
                    "nothing is queued for a profile that does not exist: ${sync.enqueuedEntities}",
                )
                assertNotNull(
                    db.profileDao().getById(DEFAULT_PROFILE),
                    "the profile that is still there is untouched",
                )
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `a second graph over the same file cannot write into a deleted profile either`() =
        runTest {
            val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
            try {
                seedProfiles(db)
                val owner = Graph(db, scope)
                owner.repository.deleteWithUnsentChanges(ProfileId.fromString(WORK), 0).getOrThrow()

                // The second graph has its own database instance, its own profile
                // repository and its own identity — the guard cannot be a lock in
                // one process, or the second graph would walk past it.
                val other = fixture.anotherInstance()
                val otherOwner = Graph(other, scope)
                val stale = currentUser(otherOwner.repository, scope)
                stale.switchToProfileNow(ProfileId.fromString(WORK))
                val tasks = taskRepository(other, stale, FakeSyncRepository())

                val result = tasks.create(task("t1", stale.scopedUserId.value))

                assertTrue(result.isFailure, "the write into a deleted profile is refused")
                assertTrue(
                    result.exceptionOrNull() is ProfileScopeGoneException,
                    "the refusal says the profile is gone: ${result.exceptionOrNull()}",
                )
                assertNull(
                    db.taskDao().getByIdForUser("t1", "$WORK/$ACCOUNT"),
                    "no row is left in the deleted profile",
                )
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `a write into a profile that is still there goes through`() =
        runTest {
            val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
            try {
                seedProfiles(db)
                val owner = Graph(db, scope)
                val identity = owner.identity
                identity.switchToProfileNow(ProfileId.fromString(WORK))
                val tasks = taskRepository(db, identity, FakeSyncRepository())

                val result = tasks.create(task("t1", identity.scopedUserId.value))

                assertTrue(result.isSuccess, "a live profile takes the write: ${result.exceptionOrNull()}")
                assertNotNull(
                    db.taskDao().getByIdForUser("t1", "$WORK/$ACCOUNT"),
                    "the row is in the profile that is still there",
                )
            } finally {
                scope.cancel()
            }
        }

    /**
     * A write into the default profile goes through.
     *
     * The default profile cannot be deleted, so the guard that refuses a write
     * into a profile that is gone must not refuse a write into the default one:
     * it is the account's own namespace, and it is alive as long as the account is.
     */
    @Test
    fun `a write into the default profile goes through`() =
        runTest {
            val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
            try {
                seedProfiles(db)
                val owner = Graph(db, scope)
                val identity = owner.identity
                identity.switchToProfileNow(ProfileId.default)
                val tasks = taskRepository(db, identity, FakeSyncRepository())

                val result = tasks.create(task("t1", identity.scopedUserId.value))

                assertTrue(result.isSuccess, "the default profile takes the write: ${result.exceptionOrNull()}")
                assertNotNull(
                    db.taskDao().getByIdForUser("t1", ACCOUNT),
                    "the row is in the default profile's namespace",
                )
            } finally {
                scope.cancel()
            }
        }

    // ─── The pieces under test ──────────────────────────────────────────────────

    /**
     * One graph: a database, a profile repository and the identity that goes with it.
     *
     * The repository needs the identity (it counts the queue of the account the
     * process works as) and the identity needs the repository (it asks whether the
     * profile behind a scoped id is still there), so the two are built together.
     */
    private class Graph(database: AppDatabase, scope: CoroutineScope) {
        val repository: ProfileRepositoryImpl
        val identity: ProfileAwareCurrentUser

        init {
            val holder = arrayOfNulls<ProfileAwareCurrentUser>(1)
            repository =
                ProfileRepositoryImpl(
                    profileDao = database.profileDao(),
                    profileStateStore = null,
                    clock = FakeClock(),
                    scope = scope,
                    collaborators =
                        ProfileRepositoryCollaborators(
                            currentUserProvider = { holder[0] },
                            syncOutboxDaoProvider = { database.syncOutboxDao() },
                            unitOfWorkProvider = { RoomUnitOfWork(database) },
                            // The queue the deleted profile's tombstone is written to.
                            syncRepositoryProvider = { FakeSyncRepository() },
                        ),
                )
            identity = currentUser(repository, scope)
            holder[0] = identity
        }
    }

    /** The task repository of one graph, over one database. */
    private fun taskRepository(
        database: AppDatabase,
        identity: ProfileAwareCurrentUser,
        sync: FakeSyncRepository,
    ): TaskRepository =
        TaskRepositoryImpl(
            taskDao = database.taskDao(),
            textIndex = database.textIndex(identity),
            clock = Clock.System,
            currentUser = identity,
            syncRepository = sync,
            dependencyValidator = DependencyValidatorImpl(database.taskDao(), identity),
            unitOfWork = RoomUnitOfWork(database),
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

    /** A task as the writer hands it over, stamped with the identity it holds. */
    private fun task(
        id: String,
        userId: UserId,
    ) = Task(
        id = TaskId(id),
        title = "Pay the rent",
        userId = userId,
        createdAt = Clock.System.now(),
        updatedAt = Clock.System.now(),
    )

    private companion object {
        const val ACCOUNT = "account-a"
        const val DEFAULT_PROFILE = "default"
        const val WORK = "work"

        /** The identity of one graph: the account, and the profile it works as. */
        fun currentUser(
            profileRepository: ProfileRepository,
            scope: CoroutineScope,
        ): ProfileAwareCurrentUser =
            ProfileAwareCurrentUser(
                currentUser = CurrentUser(FakeAuthRepository(Session.Anonymous(UserId(ACCOUNT))), scope),
                profileRepository = profileRepository,
                scope = scope,
            )
    }
}
