package com.singularity.todo.feature.auth

import com.singularity.todo.core.auth.AuthRepository
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.NoteEntity
import com.singularity.todo.core.database.RoomUnitOfWork
import com.singularity.todo.core.database.UnitOfWork
import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.sync.FakeSyncRepository
import com.singularity.todo.core.sync.PullSummary
import com.singularity.todo.core.sync.PushSummary
import com.singularity.todo.core.sync.SyncOutcome
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The switch whose erase fails after the sign-in has already succeeded.
 *
 * ## Why this is a case of its own
 *
 * The switch is delivery, then sign-in, then erase. The first two can fail with the
 * device untouched; the third cannot — by the time the erase runs, the device is signed
 * in to the *new* account. So a failed erase is the one outcome that is neither of the
 * two the switch knows how to describe: the old account's rows are still there, the new
 * session is in place, and the operation has not done what it said it would do.
 *
 * Two things have to be true of that outcome, and neither is visible from the return
 * value alone:
 *
 * - **nothing is half erased.** The erase removes rows from many tables, and it does so
 *   in one transaction. A failure in the middle of it has to leave every one of those
 *   tables as it was — which is a claim about the database, and can only be checked
 *   against a real one.
 * - **the failure says what is true.** It cannot claim the user is still signed in to the
 *   old account, because they are not.
 *
 * ## Why a real database
 *
 * The rollback is the claim under test, and a fake database has no rollback behind it:
 * `FakeUnitOfWork` runs the block and returns, so a fake that failed half way through an
 * erase would leave the rows it had already deleted deleted. The guarantee is carried by
 * the real unit of work over a real database, which is what this binds.
 */
@Tag("slow")
@Tag("slow:data")
class AccountSwitcherEraseFailureTest {
    private val departing = UserId("u-departing")
    private val other = UserId("u-other")
    private val email = "new@example.com"
    private val password = "correct-horse-battery"

    @Test
    fun `an erase that fails after the sign-in leaves every row and says what happened`() =
        runTest {
            DatabaseTestFixture.inMemory().use { fixture ->
                val db = fixture.database()
                db.noteDao().upsert(note("mine", departing.value))
                db.noteDao().upsert(note("theirs", other.value))

                val auth = SigningInAuthRepository(departing)
                val sync =
                    FakeSyncRepository().apply {
                        syncOnceResult =
                            Result.success(
                                SyncOutcome.Completed(
                                    push = Result.success(PushSummary(0, 0, 0)),
                                    pull = Result.success(PullSummary(0, 0, 0)),
                                ),
                            )
                    }
                val subject =
                    AccountSwitcher(
                        authRepository = auth,
                        syncRepository = sync,
                        resolver = OwnerRowIdResolver(db),
                        eraser = OwnerScopedEraser(db, unitOfWork = failingUnitOfWork(db)),
                        calculator = OwnerCountsCalculator(db),
                    )

                val result = subject.switchTo(email, password)

                assertTrue(result.isFailure, "a failed erase reported success")
                val failure = result.exceptionOrNull()
                assertIs<AppError>(failure, "the failure is not an error the app can name")
                assertEquals("auth.switch_cleanup_failed", failure.code)
                assertTrue(
                    failure.message.orEmpty().contains("Signed in to the new account"),
                    "the failure does not say that the sign-in already happened: ${failure.message}",
                )

                // The sign-in is not rolled back by the failed erase: the user is in the
                // new account, and the old account's rows are still there — a state the
                // switch cannot undo, and one the failure has to describe honestly.
                assertEquals(
                    UserId("u-new"),
                    auth.currentSession.value.ownerIdOrNull(),
                    "the failed erase changed the session",
                )
                assertEquals(
                    listOf("mine"),
                    db.noteDao().listAllForUser(departing.value).map { it.id },
                    "the departing account's row was half erased",
                )
                assertEquals(
                    listOf("theirs"),
                    db.noteDao().listAllForUser(other.value).map { it.id },
                    "another account's row was touched by the failed erase",
                )

                assertFalse(subject.progress.value is SwitchStep.Done, "the switch claimed to be done")
                assertIs<SwitchStep.Refused>(subject.progress.value)
            }
        }

    /**
     * The erase, with a failure inside the transaction that removes the rows.
     *
     * The failure is raised *after* the eraser has done its deleting, so the transaction
     * has something to roll back: a failure before the first delete would prove nothing
     * about the half that matters.
     */
    private fun failingUnitOfWork(db: AppDatabase): UnitOfWork {
        val transaction = RoomUnitOfWork(db)
        return object : UnitOfWork by transaction {
            override suspend fun <R> write(block: suspend () -> R): R =
                transaction.write {
                    val erased = block()
                    error("the erase failed after it removed the rows: $erased")
                }
        }
    }

    private fun note(
        id: String,
        userId: String,
    ) = NoteEntity(
        id = id,
        userId = userId,
        title = id,
        bodyMarkdown = null,
        bodyHtml = null,
        parentNoteId = null,
        createdAt = 1_000L,
        updatedAt = 1_000L,
        deletedAt = null,
        archivedAt = null,
    )

    /** A session that starts signed in to the departing account and signs in to the new one. */
    private class SigningInAuthRepository(signedInAs: UserId) : AuthRepository {
        private val session =
            MutableStateFlow<Session>(Session.SignedIn(signedInAs, "old@example.com", "access", "refresh"))
        override val currentSession: StateFlow<Session> = session.asStateFlow()
        override val isLoading = MutableStateFlow(false)

        override suspend fun signUp(
            email: String,
            password: String,
        ): Result<Unit> = Result.success(Unit)

        override suspend fun signIn(
            email: String,
            password: String,
        ): Result<Unit> {
            session.value = Session.SignedIn(UserId("u-new"), email, "a", "r")
            return Result.success(Unit)
        }

        override suspend fun startLocalSession(): Result<Unit> = Result.success(Unit)

        override suspend fun signOut(): Result<Unit> = Result.success(Unit)

        override suspend fun updatePassword(newPassword: String): Result<Unit> = Result.success(Unit)

        override suspend fun sendMagicLink(email: String): Result<Unit> = Result.success(Unit)

        override suspend fun verifyMagicLink(
            email: String,
            token: String,
        ): Result<Unit> = Result.success(Unit)
    }
}

private fun Session.ownerIdOrNull(): UserId? =
    when (this) {
        is Session.SignedIn -> userId
        is Session.Anonymous -> userId
        Session.Loading, Session.SignedOut -> null
    }
