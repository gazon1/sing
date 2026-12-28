package com.singularity.todo.feature.profile

import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.ProfileEntity
import com.singularity.todo.core.database.RoomUnitOfWork
import com.singularity.todo.core.database.UnitOfWork
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.sync.FakeSyncRepository
import com.singularity.todo.core.sync.SyncOutboxDao
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The delete of a profile, bound to the account it belongs to.
 *
 * ## Why the account is checked against the row
 *
 * A profile is a namespace of an **account**, and the profile row is found by its
 * id — an id that says nothing about whose profile it is. The ordinary delete of
 * a user-scoped repository resolves the namespace from the session at the moment
 * of the call, and the session can change under a cycle that is still running:
 * the delete of a profile the *other* account announced would then take the
 * profile of *this* account — the profile whose id happens to be the same.
 *
 * So the delete names the account it happens for, and the row has to belong to
 * that account: the delete either takes the profile of the account it names or
 * changes nothing.
 *
 * These tests run against a real Room database, because the guarantee they check
 * is a property of the database — the row, its owner and its absence — and not
 * of the repository's arithmetic.
 */
@Tag("fast")
class ProfileNamespaceBoundDeleteTest {
    @Test
    fun `the delete of a profile of another account is refused and the profile stays`() =
        runTest {
            withFixture { fixture ->
                val database = fixture.database()
                seedProfiles(database)
                val repository = repository(database)

                val result = repository.deleteInNamespace(ProfileId.fromString(WORK), UserId.fromString(ACCOUNT_A))

                assertTrue(
                    result.isFailure,
                    "the delete of another account's profile must not be reported as applied",
                )
                assertNotNull(
                    database.profileDao().getById(WORK),
                    "the profile of the other account was deleted by a delete that belongs to this one",
                )
            }
        }

    @Test
    fun `the delete of a profile of its own account goes`() =
        runTest {
            withFixture { fixture ->
                val database = fixture.database()
                seedProfiles(database)
                val outbox = FakeSyncRepository(this)
                val repository = repository(database, syncRepository = outbox)

                val result = repository.deleteInNamespace(ProfileId.fromString(WORK), UserId.fromString(ACCOUNT_B))

                assertTrue(result.isSuccess, "the delete of the profile of its own account goes: $result")
                assertNull(
                    database.profileDao().getById(WORK),
                    "the profile of its own account is still there",
                )
                assertNotNull(
                    database.profileDao().getById(DEFAULT_PROFILE),
                    "the delete of a profile took the default profile of the account with it",
                )
                assertTrue(
                    outbox.enqueuedEntities.isEmpty(),
                    "a delete that arrived queued a tombstone of its own: the server already " +
                        "holds the delete, and the echo of it would travel back under a new identity",
                )
            }
        }

    /**
     * A profile row that does not say whose profile it is is not confirmed to belong
     * to anybody, and a delete that names an account may not remove it: the row
     * could be the profile of another account whose id happens to be the same.
     *
     * The refusal happens before the wipe, so the profile and its content stay.
     */
    @Test
    fun `the delete of a profile whose owner is unknown is refused and the profile stays`() =
        runTest {
            withFixture { fixture ->
                val database = fixture.database()
                seedProfiles(database)
                database.profileDao().upsert(
                    ProfileEntity(
                        id = ORPHAN,
                        name = "Orphan",
                        emoji = "CASE",
                        colorIdx = 2,
                        isDefault = false,
                        createdAt = 2L,
                        updatedAt = 2L,
                        userId = null,
                    ),
                )
                val repository = repository(database)

                val result = repository.deleteInNamespace(ProfileId.fromString(ORPHAN), UserId.fromString(ACCOUNT_B))

                assertTrue(
                    result.isFailure,
                    "the delete of a profile whose owner is unknown must not be reported as applied",
                )
                assertNotNull(
                    database.profileDao().getById(ORPHAN),
                    "a profile whose owner is unknown was deleted by a delete that names an account",
                )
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

    /** The repository under test, over the fixture's database. */
    private fun TestScope.repository(
        database: AppDatabase,
        currentUserProvider: () -> ProfileAwareCurrentUser? = {
            FakeProfileAwareCurrentUser(initialUserId = UserId.fromString(ACCOUNT_B))
        },
        syncOutboxDaoProvider: () -> SyncOutboxDao? = { database.syncOutboxDao() },
        unitOfWorkProvider: () -> UnitOfWork? = { RoomUnitOfWork(database) },
        syncRepository: FakeSyncRepository = FakeSyncRepository(this),
    ): ProfileRepositoryImpl =
        ProfileRepositoryImpl(
            profileDao = database.profileDao(),
            profileStateStore = null,
            clock = FakeClock(),
            scope = backgroundScope,
            collaborators =
                ProfileRepositoryCollaborators(
                    contentResetterProvider = { null },
                    currentUserProvider = currentUserProvider,
                    syncOutboxDaoProvider = syncOutboxDaoProvider,
                    unitOfWorkProvider = unitOfWorkProvider,
                    syncRepositoryProvider = { syncRepository },
                ),
        )

    /**
     * The two profiles a delete needs: the one it removes and the one it keeps.
     *
     * The two belong to two different accounts — the default profile of the first
     * and the work profile of the second — because the delete of a profile is the
     * delete of an account's namespace, and the question these tests ask is whose
     * namespace the row is.
     */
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
                userId = ACCOUNT_A,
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
                userId = ACCOUNT_B,
            ),
        )
    }

    private companion object {
        const val ACCOUNT_A: String = "account-a"
        const val ACCOUNT_B: String = "account-b"
        const val DEFAULT_PROFILE: String = "default"
        const val WORK: String = "work"

        /** A profile whose owner nobody knows. */
        const val ORPHAN: String = "orphan"
    }
}
