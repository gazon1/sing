@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.tasks

import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.RoomUnitOfWork
import com.singularity.todo.core.database.TaskDao
import com.singularity.todo.core.database.TaskEntity
import com.singularity.todo.core.database.UnitOfWork
import com.singularity.todo.core.database.textIndex
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.sync.FakeSyncRepository
import com.singularity.todo.feature.tasks.data.TaskRepositoryImpl
import com.singularity.todo.feature.tasks.data.toEntity
import com.singularity.todo.feature.tasks.domain.logic.DependencyValidatorImpl
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskSeriesId
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import com.singularity.todo.feature.tasks.domain.usecase.MergeTaskSeriesUseCase
import com.singularity.todo.test.fakes.FakeAuthRepository
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import io.qameta.allure.Epic
import io.qameta.allure.Feature
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Tag
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The three operations that read several rows and write them: the adoption, the
 * detach and the merge.
 *
 * ## What is under test
 *
 * Each of the three reads rows, decides what they become, and writes them. The
 * decision has to be made on the rows as the database holds them *now*:
 *
 * - the **adoption** puts a row into a series and materialises the window of
 *   that series beside it — the row and the window are one change, and a window
 *   that fails to arrive leaves a row no repair will ever pick up again;
 * - the **detach** takes one occurrence out of its series, and the rule it
 *   applies depends on the members the series has *now*;
 * - the **merge** joins two series into one, and it reads both of them.
 *
 * Reading before the write transaction is what loses the change: the read sees
 * the rows as they were, another writer changes them, and the write puts back
 * the rows the read saw — the other writer's change is gone, and both writes
 * report success.
 *
 * ## Why this is not in the repository contract test
 *
 * The contract test runs against the fake as well, and the fake has no write
 * transaction. The property that matters here — *the read is inside the write* —
 * lives in [TaskRepositoryImpl] and in the database's behaviour, and only a real
 * database has it.
 *
 * ## How the overlap is made
 *
 * Two repositories write the same rows, and they are told apart by their DAO:
 * the first writer's DAO holds its read open — the read happens inside its write
 * transaction, so the transaction is open while the read waits — and the second
 * writer's DAO only *counts* reads. The second writer must not read anything
 * while the first one's transaction is open: the database has one writer, so the
 * second writer cannot get past the first one's transaction.
 *
 * @see com.singularity.todo.feature.tasks.domain.port.TaskRepository
 */
@Tag("slow")
@Tag("slow:data")
@Epic("Tasks")
@Feature("Tasks")
class TaskRepositoryMultiRowWriteTest {
    private val alice = UserId("alice")
    private val seriesId = TaskSeriesId("series-1")
    private val otherSeriesId = TaskSeriesId("series-2")

    /** Three instants that make "which row is the latest" unambiguous. */
    private val old = kotlin.time.Instant.fromEpochMilliseconds(1_700_000_000_000)
    private val middle = old + 1.hours
    private val new = old + 2.hours

    /** A distinct due date per row, so the read's order is not a tie. */
    private fun day(n: Int) = LocalDate(2026, 10, n)

    private val fixture = DatabaseTestFixture.onDisk()
    private val db: AppDatabase by lazy { fixture.database() }

    @AfterTest
    fun tearDown() {
        fixture.close()
    }

    private fun repo(
        userId: UserId = alice,
        taskDao: TaskDao = db.taskDao(),
        unitOfWork: UnitOfWork = RoomUnitOfWork(db),
    ): TaskRepository {
        val auth = FakeAuthRepository(Session.Anonymous(userId))
        val currentUser = FakeProfileAwareCurrentUser(auth)
        return TaskRepositoryImpl(
            taskDao = taskDao,
            textIndex = db.textIndex(currentUser),
            clock = Clock.System,
            currentUser = currentUser,
            syncRepository = FakeSyncRepository(),
            dependencyValidator = DependencyValidatorImpl(db.taskDao(), currentUser),
            unitOfWork = unitOfWork,
        )
    }

    private fun task(
        id: String,
        title: String = "Pay the rent",
        seriesId: TaskSeriesId? = null,
        updatedAt: kotlin.time.Instant = Clock.System.now(),
        dueDate: LocalDate? = null,
    ) = Task(
        id = TaskId(id),
        title = title,
        userId = alice,
        seriesId = seriesId,
        dueDate = dueDate,
        createdAt = Clock.System.now(),
        updatedAt = updatedAt,
    )

    /**
     * Stores one row as the caller hands it over, bypassing the series write.
     *
     * The divergence the merge has to meet is a database state — another device's
     * push leaves it — and `createSeries` would repair it before storing it.
     */
    private suspend fun seedRow(row: Task) {
        db.taskDao().upsert(row.toEntity())
    }

    @Test
    fun `an adoption whose follow-up work fails leaves the row without a series id`() =
        runTest {
            val repo = repo()
            repo.create(task("t1")).getOrThrow()

            val result =
                repo.adoptIntoSeries(TaskId("t1"), seriesId) {
                    throw IllegalStateException("the window could not be materialised")
                }

            assertTrue(result.isFailure, "the adoption fails with the work that follows it")
            assertNull(
                repo.get(TaskId("t1"))?.seriesId,
                "the row is left as it was: a row that carries a series id with no " +
                    "occurrence in it is a row the repair will never pick up again",
            )
        }

    @Test
    fun `a row that already carries a series id is not adopted twice`() =
        runTest {
            val repo = repo()
            repo.createSeries(listOf(task("t1", seriesId = seriesId))).getOrThrow()
            var followed = false

            val result =
                repo
                    .adoptIntoSeries(TaskId("t1"), otherSeriesId) { followed = true }
                    .getOrThrow()

            assertFalse(followed, "the work that follows an adoption does not run for another writer's row")
            assertEquals(seriesId, result.seriesId, "the row keeps the series it already had")
        }

    @Test
    fun `a second adopter waits for the first adoption and sees the adopted row`() =
        runTest {
            val gated = GatedRowReadDao(db.taskDao())
            val counting = CountingRowReadDao(db.taskDao())
            val firstRepo = repo(taskDao = gated)
            val secondWork = SignallingUnitOfWork(RoomUnitOfWork(db))
            val secondRepo = repo(taskDao = counting, unitOfWork = secondWork)
            firstRepo.create(task("t1")).getOrThrow()

            // The gate holds the first writer's row read open — inside its write
            // transaction, so the transaction is open with it.
            gated.arm()
            val first =
                async(Dispatchers.Default) {
                    firstRepo.adoptIntoSeries(TaskId("t1"), seriesId) { }
                }
            gated.readStarted.await()

            val second =
                async(Dispatchers.Default) {
                    secondRepo.adoptIntoSeries(TaskId("t1"), otherSeriesId) { }
                }

            // The second writer is running before the observation is made: a writer
            // that had not been scheduled yet looks exactly like a writer that is
            // blocked by the first one's transaction.
            awaitStarted(secondWork.started)

            assertNull(
                readBeforeCommit { counting.reads.await() },
                "the second writer read the row while the first writer's transaction was open",
            )

            gated.releaseRead.complete(Unit)
            first.await().getOrThrow()
            val secondRow = second.await().getOrThrow()

            assertEquals(
                seriesId,
                secondRow.seriesId,
                "the second adopter saw the row the first adopter wrote: the row is not adopted twice",
            )
        }

    @Test
    fun `a detach decides on the members as the database holds them`() =
        runTest {
            val repo = repo()
            repo
                .createSeries(
                    listOf(
                        task("t1", title = "Pay the rent", seriesId = seriesId),
                        task("t2", title = "Pay the rent", seriesId = seriesId),
                    ),
                ).getOrThrow()
            var seen = 0

            val detached =
                repo
                    .detachFromSeries(TaskId("t2")) { row, members ->
                        seen = members.size
                        // A two-member series ends when one member leaves: the remaining
                        // row cannot stand for a series of one, so both leave.
                        members.map { it.copy(seriesId = null) }
                    }.getOrThrow()

            assertEquals(2, seen, "the rule is made on the members the series has now")
            assertNull(detached.seriesId, "the row leaves the series")
            assertEquals(
                emptyList(),
                repo.getSeries(seriesId).map { it.id.value },
                "a two-member series has no series left after one member leaves",
            )
            assertNull(repo.get(TaskId("t1"))!!.seriesId, "the remaining row also stands alone")
        }

    @Test
    fun `a detach that refuses writes nothing`() =
        runTest {
            val repo = repo()
            repo
                .createSeries(
                    listOf(
                        task("t1", seriesId = seriesId),
                        task("t2", seriesId = seriesId),
                    ),
                ).getOrThrow()

            val result =
                repo.detachFromSeries(TaskId("t2")) { _, _ ->
                    throw IllegalArgumentException("the series may not be left with one member")
                }

            assertTrue(result.isFailure, "the refusal is a failure")
            assertEquals(
                listOf("t1", "t2"),
                repo.getSeries(seriesId).map { it.id.value }.sorted(),
                "and the series is left as it was",
            )
        }

    @Test
    fun `a detach that reaches outside the series writes nothing`() =
        runTest {
            val repo = repo()
            repo
                .createSeries(
                    listOf(
                        task("t1", seriesId = seriesId),
                        task("t2", seriesId = seriesId),
                    ),
                ).getOrThrow()
            repo.create(task("outsider")).getOrThrow()

            val result =
                repo.detachFromSeries(TaskId("t2")) { row, _ ->
                    listOf(row.copy(seriesId = null), task("outsider"))
                }

            assertTrue(
                result.isFailure,
                "the decision reaches a row that is not in the series of the addressed task",
            )
            assertEquals(
                listOf("t1", "t2"),
                repo.getSeries(seriesId).map { it.id.value }.sorted(),
                "and the series is left as it was",
            )
        }

    @Test
    fun `a second writer waits for the first detach's transaction`() =
        runTest {
            val gated = GatedSeriesReadDao(db.taskDao())
            val counting = CountingSeriesReadDao(db.taskDao())
            val firstRepo = repo(taskDao = gated)
            val secondWork = SignallingUnitOfWork(RoomUnitOfWork(db))
            val secondRepo = repo(taskDao = counting, unitOfWork = secondWork)
            firstRepo
                .createSeries(
                    listOf(
                        task("t1", seriesId = seriesId),
                        task("t2", seriesId = seriesId),
                        task("t3", seriesId = seriesId),
                    ),
                ).getOrThrow()

            // The gate holds the first writer's member read open — inside its write
            // transaction, so the transaction is open with it. The read the gate
            // holds is the one the detach makes: the members it decides on.
            gated.arm()
            val first =
                async(Dispatchers.Default) {
                    firstRepo.detachFromSeries(TaskId("t3")) { row, _ ->
                        listOf(row.copy(seriesId = null))
                    }
                }
            gated.readStarted.await()

            val second =
                async(Dispatchers.Default) {
                    secondRepo.updateTaskOrSeries(TaskId("t1"), then = {}) { _, members ->
                        members.map { it.copy(title = "written by the second writer") }
                    }
                }

            awaitStarted(secondWork.started)

            assertNull(
                readBeforeCommit { counting.reads.await() },
                "the second writer read the members while the first writer's transaction was open",
            )

            gated.releaseRead.complete(Unit)
            first.await().getOrThrow()
            second.await().getOrThrow()

            assertEquals(
                listOf("t1", "t2"),
                counting.readRows
                    .first()
                    .map { it.id }
                    .sorted(),
                "the second writer read the series as the detach left it: the member the " +
                    "detach took out was already out when the second writer read",
            )
        }

    @Test
    fun `a merge joins the two series`() =
        runTest {
            val repo = repo()
            repo.createSeries(listOf(task("t1", seriesId = seriesId))).getOrThrow()
            repo.createSeries(listOf(task("t2", seriesId = otherSeriesId))).getOrThrow()

            val merged =
                repo
                    .mergeSeries(seriesId, otherSeriesId) { members, others ->
                        members + others.map { it.copy(seriesId = seriesId) }
                    }.getOrThrow()

            assertEquals(2, merged.size, "the merged series holds both rows")
            assertEquals(
                listOf("t1", "t2"),
                repo.getSeries(seriesId).map { it.id.value }.sorted(),
                "the rows are in the series that keeps its identity",
            )
            assertEquals(
                emptyList(),
                repo.getSeries(otherSeriesId),
                "and the series that joined it is empty",
            )
        }

    @Test
    fun `a merge of a destination that disagrees with itself keeps the source row's work`() =
        runTest {
            val repo = repo()
            // The rows are seeded one by one, through the DAO: `createSeries` would
            // realign the batch before storing it, and the divergence has to be in the
            // database for the merge to meet it — which is how another device's push
            // leaves it.
            //
            // The dates are distinct, so the order of the read is not a tie the
            // database happens to break: t1 comes first, and the row that says what the
            // work is — the latest `updatedAt` — is t3, last.
            seedRow(task("t1", title = "Old title", seriesId = seriesId, updatedAt = old, dueDate = day(1)))
            seedRow(task("t2", title = "Middle title", seriesId = seriesId, updatedAt = middle, dueDate = day(2)))
            seedRow(task("t3", title = "New title", seriesId = seriesId, updatedAt = new, dueDate = day(3)))
            seedRow(task("j1", title = "Some other work", seriesId = otherSeriesId, updatedAt = old))

            assertEquals(
                "Old title",
                repo.getSeries(seriesId).first().title,
                "the read puts the stale row first — that is the divergence the write path " +
                    "resolves, and the decision must resolve it the same way",
            )

            // The rule the use case follows is the rule the write follows: the merged
            // series says what the destination's source row said.
            val merged = MergeTaskSeriesUseCase(repo)(seriesId, otherSeriesId).getOrThrow()

            assertEquals(4, merged.size, "the merged series holds every row of both series")
            assertEquals(
                listOf("New title", "New title", "New title", "New title"),
                repo.getSeries(seriesId).map { it.title },
                "the merged series says what the destination's source row said — the row the " +
                    "write path realigns to (`TaskSeriesShape.sourceOf`), not whichever row " +
                    "happened to come first in the list",
            )
        }

    @Test
    fun `an occurrence-only series update keeps the canonical source of the shared fields`() =
        runTest {
            val repo = repo()
            // A divergent series: t3 is the canonical source by updatedAt, t1 carries a
            // stale title. The rows are seeded directly so the divergence is in the
            // database (createSeries would realign it).
            seedRow(task("t1", title = "Old title", seriesId = seriesId, updatedAt = old, dueDate = day(1)))
            seedRow(task("t2", title = "New title", seriesId = seriesId, updatedAt = middle, dueDate = day(2)))
            seedRow(task("t3", title = "New title", seriesId = seriesId, updatedAt = new, dueDate = day(3)))

            // An occurrence-only edit on the stale row: only its due date changes, the
            // shared fields stay as the row had them. The write must not realign the rest
            // of the series to that stale row's shared fields.
            repo
                .updateTaskOrSeries(TaskId("t1"), then = {}) { addressed, _ ->
                    listOf(addressed.copy(dueDate = day(10), updatedAt = new + 1.hours))
                }.getOrThrow()

            val titles = repo.getSeries(seriesId).map { it.title }.distinct()
            assertEquals(
                listOf("New title"),
                titles,
                "an occurrence-only update must not overwrite the canonical shared fields with a stale row",
            )
            assertEquals(
                day(10),
                repo.get(TaskId("t1"))!!.dueDate,
                "the occurrence edit itself is applied",
            )
        }

    @Test
    fun `a merge keeps the destination's work even when the incoming series is newer`() =
        runTest {
            // The source row is chosen by the LATEST `updatedAt`, and an incoming row
            // can be the latest one. `updatedAt` is not a shared field, so aligning a
            // batch does not move it — which means the write path's own source choice
            // must still land on the destination's work.
            val repo = repo()
            seedRow(task("t1", title = "Destination title", seriesId = seriesId, updatedAt = old, dueDate = day(1)))
            seedRow(
                task("t2", title = "Older destination title", seriesId = seriesId, updatedAt = old, dueDate = day(2)),
            )
            seedRow(
                task(
                    "j1",
                    title = "Incoming title",
                    seriesId = otherSeriesId,
                    updatedAt = new,
                    dueDate = day(3),
                ),
            )

            val merged = MergeTaskSeriesUseCase(repo)(seriesId, otherSeriesId).getOrThrow()

            assertEquals(3, merged.size)
            assertEquals(
                listOf("Destination title", "Destination title", "Destination title"),
                repo.getSeries(seriesId).map { it.title },
                "the destination's work wins: the newer incoming row must not rename the " +
                    "series just because its `updatedAt` is later",
            )
        }

    @Test
    fun `a merge that refuses writes nothing`() =
        runTest {
            val repo = repo()
            repo.createSeries(listOf(task("t1", seriesId = seriesId))).getOrThrow()
            repo.createSeries(listOf(task("t2", seriesId = otherSeriesId))).getOrThrow()

            val result =
                repo.mergeSeries(seriesId, otherSeriesId) { _, _ ->
                    throw IllegalArgumentException("the two series may not be joined")
                }

            assertTrue(result.isFailure, "the refusal is a failure")
            assertEquals(
                listOf("t2"),
                repo.getSeries(otherSeriesId).map { it.id.value },
                "and the series that was to join keeps its members",
            )
        }

    @Test
    fun `a merge that drops a row writes nothing`() =
        runTest {
            val repo = repo()
            repo.createSeries(listOf(task("t1", seriesId = seriesId))).getOrThrow()
            repo.createSeries(listOf(task("t2", seriesId = otherSeriesId))).getOrThrow()

            val result =
                repo.mergeSeries(seriesId, otherSeriesId) { members, _ ->
                    members
                }

            assertTrue(
                result.isFailure,
                "the decision is not the union of the two series: a row of it is dropped",
            )
            assertEquals(
                listOf("t2"),
                repo.getSeries(otherSeriesId).map { it.id.value },
                "and the series that was to join keeps its members",
            )
        }

    @Test
    fun `a second merger waits for the first merge's transaction`() =
        runTest {
            val gated = GatedSeriesReadDao(db.taskDao())
            val counting = CountingSeriesReadDao(db.taskDao())
            val firstRepo = repo(taskDao = gated)
            val secondWork = SignallingUnitOfWork(RoomUnitOfWork(db))
            val secondRepo = repo(taskDao = counting, unitOfWork = secondWork)
            firstRepo.createSeries(listOf(task("t1", seriesId = seriesId))).getOrThrow()
            firstRepo.createSeries(listOf(task("t2", seriesId = otherSeriesId))).getOrThrow()

            // The gate holds the first writer's member read open — inside its write
            // transaction, so the transaction is open with it.
            gated.arm()
            val first =
                async(Dispatchers.Default) {
                    firstRepo.mergeSeries(seriesId, otherSeriesId) { members, others ->
                        members + others.map { it.copy(seriesId = seriesId) }
                    }
                }
            gated.readStarted.await()

            val second =
                async(Dispatchers.Default) {
                    secondRepo.mergeSeries(seriesId, otherSeriesId) { members, others ->
                        members + others.map { it.copy(seriesId = seriesId) }
                    }
                }

            awaitStarted(secondWork.started)

            assertNull(
                readBeforeCommit { counting.reads.await() },
                "the second writer read the members while the first writer's transaction was open",
            )

            gated.releaseRead.complete(Unit)
            first.await().getOrThrow()
            second.await().getOrThrow()

            assertEquals(
                2,
                repo().getSeries(seriesId).size,
                "the merged series holds both rows: the second writer read the members " +
                    "the first writer wrote",
            )
        }

    /**
     * Waits until the second writer is running.
     *
     * The wait is what makes the observation deterministic. A second writer that
     * has not been scheduled yet looks exactly like a second writer that is
     * blocked by the first one's transaction: without this handshake the test
     * would pass for the wrong reason.
     *
     * The wait is real time, not the test scheduler's virtual time: the second
     * writer runs on [Dispatchers.Default], and a virtual timeout would fire
     * before it had run at all.
     *
     * @param started the signal the second writer raises before it takes the
     *   write transaction.
     */
    private suspend fun awaitStarted(started: CompletableDeferred<Unit>) {
        withContext(Dispatchers.Default) {
            withTimeout(START_WINDOW) { started.await() }
        }
    }

    /**
     * Waits a bounded while for [read], on the real clock.
     *
     * @return what [read] returned, or null if it did not return in time. A
     *   non-null result means the read happened while the first writer's
     *   transaction was still open, which is the defect these tests are about.
     */
    private suspend fun readBeforeCommit(read: suspend () -> Unit): Unit? =
        withContext(Dispatchers.Default) {
            withTimeoutOrNull(READ_WINDOW) { read() }
        }

    /**
     * A unit of work that says when a writer is about to take the write
     * transaction.
     *
     * The signal is raised immediately before the transaction is acquired: a test
     * that waits for it knows the writer reached the database, not merely that it
     * was scheduled.
     */
    private class SignallingUnitOfWork(private val delegate: UnitOfWork) : UnitOfWork {
        /** Raised when a writer is about to acquire the write transaction. */
        val started = CompletableDeferred<Unit>()

        override suspend fun <R> write(block: suspend () -> R): R {
            started.complete(Unit)
            return delegate.write(block)
        }

        override suspend fun <R> writeWithAfterCommit(block: suspend ((suspend () -> Unit) -> Unit) -> R): R {
            started.complete(Unit)
            return delegate.writeWithAfterCommit(block)
        }
    }

    /**
     * A DAO whose row read can be held open.
     *
     * The row is read inside the write transaction — so the gate is on that read,
     * which is where the transaction is open while it waits.
     */
    private class GatedRowReadDao(private val delegate: TaskDao) : TaskDao by delegate {
        val readStarted = CompletableDeferred<Unit>()
        val releaseRead = CompletableDeferred<Unit>()

        private var armed = false

        /** Arms the gate: the next row read is the one that is held open. */
        fun arm() {
            armed = true
        }

        override suspend fun getByIdForUser(
            id: String,
            userId: String,
        ): TaskEntity? {
            if (armed) {
                armed = false
                readStarted.complete(Unit)
                releaseRead.await()
            }
            return delegate.getByIdForUser(id, userId)
        }
    }

    /**
     * A DAO that counts the row reads that go through it.
     */
    private class CountingRowReadDao(private val delegate: TaskDao) : TaskDao by delegate {
        val reads = CompletableDeferred<Unit>()

        override suspend fun getByIdForUser(
            id: String,
            userId: String,
        ): TaskEntity? {
            reads.complete(Unit)
            return delegate.getByIdForUser(id, userId)
        }
    }

    /**
     * A DAO whose series read can be held open.
     *
     * The members of a series are read inside the write transaction, so the gate
     * is on that read.
     */
    private class GatedSeriesReadDao(private val delegate: TaskDao) : TaskDao by delegate {
        val readStarted = CompletableDeferred<Unit>()
        val releaseRead = CompletableDeferred<Unit>()

        private var armed = false

        /** Arms the gate: the next series read is the one that is held open. */
        fun arm() {
            armed = true
        }

        override suspend fun getSeriesForUser(
            seriesId: String,
            userId: String,
        ): List<TaskEntity> {
            if (armed) {
                armed = false
                readStarted.complete(Unit)
                releaseRead.await()
            }
            return delegate.getSeriesForUser(seriesId, userId)
        }
    }

    /**
     * A DAO that counts the series reads that go through it.
     */
    private class CountingSeriesReadDao(private val delegate: TaskDao) : TaskDao by delegate {
        val reads = CompletableDeferred<Unit>()

        /** The rows of every series read that went through this DAO. */
        val readRows = CopyOnWriteArrayList<List<TaskEntity>>()

        override suspend fun getSeriesForUser(
            seriesId: String,
            userId: String,
        ): List<TaskEntity> {
            val rows = delegate.getSeriesForUser(seriesId, userId)
            readRows += rows
            reads.complete(Unit)
            return rows
        }
    }

    private companion object {
        /** How long the second writer is given to get past the first one's transaction. */
        val READ_WINDOW = 250.milliseconds

        /** How long the second writer is given to signal that it started. */
        val START_WINDOW = 10.seconds
    }
}
