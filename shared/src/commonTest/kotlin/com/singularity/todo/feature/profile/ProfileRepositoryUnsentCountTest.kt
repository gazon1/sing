package com.singularity.todo.feature.profile

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.sync.SyncOutboxDao
import com.singularity.todo.core.sync.SyncOutboxEntity
import com.singularity.todo.test.fakes.FakeAppDatabase
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * How many of a profile's changes are still waiting to be sent.
 *
 * The count is what a profile's deletion stands on: the queue is per profile,
 * and a profile that goes while its changes are queued takes them with it — the
 * scope they belong to is never active again, so nothing ever sends them.
 *
 * So the count has to be *trustworthy*, and two things make it untrustworthy:
 * a queue that is scoped to the wrong pair (one account's row counted for
 * another), and an answer of zero produced by a process that could not count
 * at all. The second is the dangerous one — zero is a claim, and a process
 * that could not look has no claim to make.
 */
@Tag("fast")
class ProfileRepositoryUnsentCountTest {
    @Test
    fun `the count is scoped by the account and the profile alike`() =
        runTest {
            val database = FakeAppDatabase()
            database.syncOutboxDao().insert(outbox("patch-1", owner = ACCOUNT, profile = WORK))
            database.syncOutboxDao().insert(outbox("patch-2", owner = ACCOUNT, profile = PERSONAL))
            database.syncOutboxDao().insert(outbox("patch-3", owner = OTHER_ACCOUNT, profile = WORK))

            val asAccountA = repository(database, scope = backgroundScope, owner = ACCOUNT)
            val asAccountB = repository(database, scope = backgroundScope, owner = OTHER_ACCOUNT)

            assertEquals(
                1,
                asAccountA.unsentChangeCount(ProfileId.fromString(WORK)),
                "the other account's row of the same profile is not this account's business",
            )
            assertEquals(
                1,
                asAccountA.unsentChangeCount(ProfileId.fromString(PERSONAL)),
                "the profile's own row is counted under the profile it belongs to",
            )
            assertEquals(
                1,
                asAccountB.unsentChangeCount(ProfileId.fromString(WORK)),
                "the other account counts its own queue, and sees one row there",
            )
        }

    @Test
    fun `a repository without a queue cannot count and says so`() =
        runTest {
            val repository =
                repository(
                    FakeAppDatabase(),
                    scope = backgroundScope,
                    owner = ACCOUNT,
                    withQueue = false,
                )

            val failure =
                assertFailsWith<IllegalStateException> {
                    repository.unsentChangeCount(ProfileId.fromString(WORK))
                }
            assertTrue(
                failure.message?.contains("queue") == true,
                "the failure must say what was missing: ${failure.message}",
            )
        }

    @Test
    fun `a repository without a current user cannot count and says so`() =
        runTest {
            val repository =
                repository(
                    FakeAppDatabase(),
                    scope = backgroundScope,
                    owner = null,
                )

            val failure =
                assertFailsWith<IllegalStateException> {
                    repository.unsentChangeCount(ProfileId.fromString(WORK))
                }
            assertTrue(
                failure.message?.contains("user") == true,
                "the failure must say what was missing: ${failure.message}",
            )
        }

    /**
     * A cancelled count is a cancellation, and it travels on.
     *
     * Cancellation is structured concurrency working: the caller is going
     * away, and the count that was running with it is not a defect. A
     * repository that turned it into a failure would report a broken queue
     * for a queue that was merely closed — and the delete that waits on the
     * count would be told that the profile is in trouble when nothing is.
     */
    @Test
    fun `a cancelled count travels on and is not a failure of its own`() =
        runTest {
            val database = FakeAppDatabase()
            val repository =
                ProfileRepositoryImpl(
                    profileDao = database.profileDao(),
                    profileStateStore = null,
                    clock = FakeClock(),
                    scope = backgroundScope,
                    collaborators =
                        ProfileRepositoryCollaborators(
                            currentUserProvider = {
                                FakeProfileAwareCurrentUser(
                                    initialUserId = UserId.fromString(ACCOUNT),
                                )
                            },
                            syncOutboxDaoProvider =
                                {
                                    FailingCountDao(
                                        database.syncOutboxDao(),
                                        CancellationException("the count was cancelled"),
                                    )
                                },
                        ),
                )

            assertFailsWith<CancellationException> {
                repository.unsentChangeCount(ProfileId.fromString(WORK))
            }
        }

    /**
     * The repository under test, with the collaborators a test chooses.
     *
     * @param owner the account the process works as, or null for a process that
     *   has no session to name one.
     * @param withQueue whether the process has a queue to look at.
     */
    private fun repository(
        database: FakeAppDatabase,
        scope: CoroutineScope,
        owner: String?,
        withQueue: Boolean = true,
    ): ProfileRepositoryImpl {
        val currentUserProvider: () -> ProfileAwareCurrentUser? =
            if (owner == null) {
                { null }
            } else {
                { FakeProfileAwareCurrentUser(initialUserId = UserId.fromString(owner)) }
            }
        return ProfileRepositoryImpl(
            profileDao = database.profileDao(),
            profileStateStore = null,
            clock = FakeClock(),
            scope = scope,
            collaborators =
                ProfileRepositoryCollaborators(
                    currentUserProvider = currentUserProvider,
                    syncOutboxDaoProvider = { if (withQueue) database.syncOutboxDao() else null },
                ),
        )
    }

    /** One queued patch, owned by [owner] and belonging to [profile]. */
    private fun outbox(
        patchId: String,
        owner: String,
        profile: String,
    ): SyncOutboxEntity =
        SyncOutboxEntity(
            patchId = patchId,
            ownerId = owner,
            profileId = profile,
            entityId = "task-$patchId",
            entityType = "task",
            payload = "{}",
            createdAt = 0L,
        )

    private companion object {
        const val ACCOUNT = "account-a"
        const val OTHER_ACCOUNT = "account-b"
        const val WORK = "work"
        const val PERSONAL = "personal"
    }
}

/**
 * A queue whose count fails.
 *
 * Everything else is the real fake's: the test is about the one read that
 * fails, not about a queue that behaves differently everywhere else.
 */
private class FailingCountDao(private val delegate: SyncOutboxDao, private val failure: Throwable) :
    SyncOutboxDao by delegate {
    override suspend fun countForScope(
        ownerId: String,
        profileId: String,
    ): Int = throw failure
}
