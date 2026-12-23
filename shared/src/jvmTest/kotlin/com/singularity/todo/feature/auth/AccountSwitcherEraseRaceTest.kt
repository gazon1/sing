@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.auth

import com.singularity.todo.core.auth.AuthRepository
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.NoteEntity
import com.singularity.todo.core.database.RoomUnitOfWork
import com.singularity.todo.core.database.UnitOfWork
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.sync.FakeSyncRepository
import com.singularity.todo.core.sync.PullSummary
import com.singularity.todo.core.sync.PushSummary
import com.singularity.todo.core.sync.SyncCoordinator
import com.singularity.todo.core.sync.SyncOutcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The race between the sync cycle and the erase of the account it belongs to.
 *
 * ## What this is about
 *
 * Switching accounts delivers the departing account's queued work, erases its rows
 * and signs the new account in. A sync cycle that runs in the middle of that undoes
 * the erase: it reads the incarnation the erase has just rotated, so the guard that
 * rejects work captured before the erase does not reject it, and the departing
 * account's documents come back.
 *
 * The cycle that was already running when the switch started is not the only one. A
 * request that arrives during a cycle leaves a follow-up behind it, and the requester
 * is answered with the cycle that was already running — so waiting for one delivery
 * is not waiting for the work.
 *
 * ## Why this is a separate file and not a case in the fake-based suite
 *
 * The claim of this class is about the *database*: the departing account's rows are
 * gone when the switch is over, and nothing brings them back. A fake holds its rows
 * in maps and undoes nothing, so the outcome has to be read back from a real
 * database — with the real eraser, the real coordinator, and the real switcher doing
 * the work.
 */
@Tag("slow")
@Tag("slow:data")
class AccountSwitcherEraseRaceTest {
    private val departing = UserId("u-departing")
    private val email = "new@example.com"
    private val password = "correct-horse-battery"

    @Test
    fun `a switch that runs while a cycle is in flight leaves no cycle that can restore the erased account`() =
        runTest {
            DatabaseTestFixture.onDisk().use { fixture ->
                val db = fixture.database()
                db.noteDao().upsert(localNote(LOCAL_NOTE, departing.value))

                val eraseCommitted = CompletableDeferred<Unit>()
                val backgroundGate = CompletableDeferred<Unit>()
                val delivery = DeliveryMarker()
                val server = FakeServer(db, departing, backgroundGate, eraseCommitted, delivery)
                val coordinator = SyncCoordinator(runCycle = { server.run() }, scope = coordinatorScope())
                val repository = CoordinatorSyncRepository(coordinator, delivery)
                val switcher =
                    AccountSwitcher(
                        authRepository = SessionAuthRepository(departing),
                        syncRepository = repository,
                        resolver = OwnerRowIdResolver(db),
                        eraser = OwnerScopedEraser(db, unitOfWork = erasingUnitOfWork(db, eraseCommitted)),
                        calculator = OwnerCountsCalculator(db),
                    )

                // A background cycle is in flight.
                val background = async { repository.syncOnce() }
                runCurrent()
                // Another trigger arrives during it and leaves a follow-up behind.
                val during = async { repository.syncOnce() }
                runCurrent()

                // The switch starts while that cycle is running.
                val switch = async { switcher.switchTo(email, password) }
                runCurrent()

                backgroundGate.complete(Unit)
                advanceUntilIdle()

                val outcome = switch.await()
                assertTrue(outcome.isSuccess, "the switch failed: ${outcome.exceptionOrNull()}")
                assertTrue(background.isCompleted, "the background request was never released")
                assertTrue(during.isCompleted, "the request that was waiting was never released")

                // Let anything that is still queued run, and wait for it: a cycle that
                // writes after the erase is the failure this test is about, and the
                // write happens on the database's own thread.
                advanceUntilIdle()
                server.awaitLastCycle()

                assertEquals(
                    2,
                    server.started,
                    "a cycle ran that the switch did not account for",
                )
                assertEquals(
                    emptyList(),
                    db.noteDao().listAllForUser(departing.value).map { it.id },
                    "the departing account's document came back after the erase",
                )
            }
        }

    // ── wiring ────────────────────────────────────────────────────────────────

    private fun TestScope.coordinatorScope(): AutoCloseableCoroutineScope =
        AutoCloseableCoroutineScope(StandardTestDispatcher(testScheduler))

    private fun localNote(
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

    /**
     * The erase, with the commit announced.
     *
     * The announcement is what makes the order of the test's events certain: a cycle
     * that runs after the erase has committed is a cycle that captured the incarnation
     * the erase has just rotated.
     */
    private fun erasingUnitOfWork(
        db: AppDatabase,
        eraseCommitted: CompletableDeferred<Unit>,
    ): UnitOfWork {
        val transaction = RoomUnitOfWork(db)
        return object : UnitOfWork by transaction {
            override suspend fun <R> write(block: suspend () -> R): R {
                val result = transaction.write(block)
                eraseCommitted.complete(Unit)
                return result
            }
        }
    }

    /**
     * Marks the cycle the switch asked for.
     *
     * The switch's own cycle is the delivery: it sends the departing account's work
     * and it does not pull anything back. Every other cycle is an ordinary one, and
     * an ordinary cycle that runs after the erase brings the server's copy of the
     * departing account's document back — which is the failure being pinned down.
     */
    private class DeliveryMarker {
        var held: Boolean = false
    }

    /**
     * The server, as the cycle sees it.
     *
     * The server still holds the departing account's document, and a cycle that runs
     * under the departing account's session applies it. The first cycle is the
     * background one the test holds; every later cycle waits for the erase to have
     * committed, so a cycle that runs after the erase is a cycle that captured the
     * rotated incarnation.
     */
    private class FakeServer(
        private val db: AppDatabase,
        private val departing: UserId,
        private val backgroundGate: CompletableDeferred<Unit>,
        private val eraseCommitted: CompletableDeferred<Unit>,
        private val delivery: DeliveryMarker,
    ) {
        private val completions = mutableListOf<CompletableDeferred<Unit>>()

        var started = 0
            private set

        suspend fun run(): SyncOutcome {
            val index = ++started
            val completion = CompletableDeferred<Unit>()
            completions += completion
            try {
                if (index == 1) {
                    backgroundGate.await()
                } else if (!delivery.held) {
                    eraseCommitted.await()
                }
                db.noteDao().upsert(
                    NoteEntity(
                        id = SERVER_NOTE,
                        userId = departing.value,
                        title = SERVER_NOTE,
                        bodyMarkdown = null,
                        bodyHtml = null,
                        parentNoteId = null,
                        createdAt = 1_000L,
                        updatedAt = 1_000L,
                        deletedAt = null,
                        archivedAt = null,
                    ),
                )
                return SyncOutcome.Completed(
                    push = Result.success(PushSummary(0, 0, 0)),
                    pull = Result.success(PullSummary(0, 0, 0)),
                )
            } finally {
                completion.complete(Unit)
            }
        }

        /** Waits for the last cycle that started, so its write is on disk. */
        suspend fun awaitLastCycle() {
            completions.lastOrNull()?.await()
        }
    }

    /**
     * The repository the switcher talks to: the real coordinator behind the facade.
     *
     * The barrier is marked while it is held, so the fake cycle can tell the switch's
     * own delivery from an ordinary cycle.
     */
    private class CoordinatorSyncRepository(
        private val coordinator: SyncCoordinator,
        private val delivery: DeliveryMarker,
    ) : FakeSyncRepository() {
        override suspend fun syncOnce(): SyncOutcome = coordinator.request()

        override suspend fun <T> withExclusiveCycle(block: suspend (delivery: SyncOutcome) -> T): T {
            delivery.held = true
            try {
                return coordinator.withExclusiveCycle(block)
            } finally {
                delivery.held = false
            }
        }
    }

    /** A session that starts signed in to the departing account and signs in to the new one. */
    private class SessionAuthRepository(signedInAs: UserId) : AuthRepository {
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

    private companion object {
        const val LOCAL_NOTE = "local-note"
        const val SERVER_NOTE = "server-note"
    }
}
