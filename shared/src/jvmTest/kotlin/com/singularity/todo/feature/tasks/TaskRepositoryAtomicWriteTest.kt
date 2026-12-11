@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.tasks

import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.ObservingDriver
import com.singularity.todo.core.database.RoomUnitOfWork
import com.singularity.todo.core.database.TaskDao
import com.singularity.todo.core.database.TaskEntity
import com.singularity.todo.core.database.WriteTransactionProbe
import com.singularity.todo.core.database.textIndex
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.sync.FakeSyncRepository
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tags.domain.model.TagEditActor
import com.singularity.todo.feature.tasks.data.TaskRepositoryImpl
import com.singularity.todo.feature.tasks.domain.logic.DependencyValidatorImpl
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskSeriesId
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import com.singularity.todo.test.fakes.FakeAuthRepository
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import io.qameta.allure.Epic
import io.qameta.allure.Feature
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Tag
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The repository's read-modify-write, against a real database.
 *
 * ## What is under test
 *
 * The repository reads a row, computes what it should become, and writes it — and
 * that has to happen as *one* step. A read outside the write transaction is what
 * loses an edit: the read sees the row as it was, another writer changes it, and
 * the write puts back the row the read saw, so the other writer's field is gone
 * and both writes report success.
 *
 * The boundary that closes that window is the database's write transaction: a
 * database has one writer, so write transactions run one after another, and a read
 * *inside* a write transaction sees what the writer before it wrote.
 *
 * ## Why this is not in the repository contract test
 *
 * The contract test runs against the fake as well, and the fake has no write
 * transaction: it stores whole objects. The property that matters here — *the read
 * is inside the write* — lives in [TaskRepositoryImpl] and in the database's
 * behaviour, and only a real database has it.
 *
 * ## How the overlap is made
 *
 * Two repositories write the same row, and they are told apart by their DAO:
 *
 * - the **first** writer's DAO holds its read open — the read happens inside its
 *   write transaction, so the transaction is open while the read waits;
 * - the **second** writer's DAO only *counts* reads.
 *
 * The second writer starts while the first one is still inside its transaction. It
 * must not read anything: the database has one writer, so the second writer cannot
 * get past the first one's transaction — and a read that did get past it would be
 * a read outside the transaction, which is the defect these tests are about.
 *
 * The two writers are told apart by *which DAO they read through*, not by a shared
 * counter: the first writer reads the row more than once (the read-modify-write
 * read and the read-before-write guard), and a shared counter cannot tell that
 * apart from a read by the second writer.
 *
 * ## How the second writer is known to have reached the lock
 *
 * The two writers are two **instances of the same database file**, not two
 * repositories on one instance. With one instance the second writer waits inside
 * Room's connection pool, where a test cannot see it, and "the writer is blocked"
 * and "the writer never ran" look the same. With two instances each writer has a
 * connection of its own, and the second one meets the database's own write lock —
 * the lock the first writer's transaction holds.
 *
 * The second writer's driver reports the write transactions its connection
 * **executes**. SQLite takes the write lock when `BEGIN IMMEDIATE` is executed,
 * not when it is prepared, so the report is raised around the execution: it says
 * that the writer reached the lock and is executing the statement that takes it.
 * While that execution has neither returned nor been refused, the writer is
 * waiting for the lock.
 *
 * @see com.singularity.todo.feature.tasks.domain.port.TaskRepository
 */
@Tag("slow")
@Tag("slow:data")
@Epic("Tasks")
@Feature("Tasks")
class TaskRepositoryAtomicWriteTest {
    private val alice = UserId("alice")
    private val tagA = TagId.fromString("tag-a")
    private val tagB = TagId.fromString("tag-b")
    private val seriesId = TaskSeriesId("series-1")

    private val fixture = DatabaseTestFixture.onDisk()

    /** The database the first writer writes through. */
    private val firstDb: AppDatabase by lazy { fixture.database() }

    /** The write transactions the second writer's connection executes. */
    private val probe = WriteTransactionProbe()

    /**
     * The database the second writer writes through: a second instance over the
     * same file, on a driver that reports the write transactions it executes.
     */
    private val secondDb: AppDatabase by lazy {
        fixture.anotherInstance(driver = ObservingDriver(fixture.driver(), probe))
    }

    @AfterTest
    fun tearDown() {
        fixture.close()
    }

    private fun repo(
        db: AppDatabase,
        userId: UserId = alice,
        taskDao: TaskDao = db.taskDao(),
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
            unitOfWork = RoomUnitOfWork(db),
        )
    }

    private fun task(
        id: String,
        title: String = "Pay the rent",
        seriesId: TaskSeriesId? = null,
    ) = Task(
        id = TaskId(id),
        title = title,
        userId = alice,
        seriesId = seriesId,
        createdAt = Clock.System.now(),
        updatedAt = Clock.System.now(),
    )

    @Test
    fun `a second writer of the same row reads what the first one wrote`() =
        runTest {
            val gated = GatedRowReadDao(firstDb.taskDao())
            val counting = CountingRowReadDao(secondDb.taskDao())
            val firstRepo = repo(firstDb, taskDao = gated)
            val secondRepo = repo(secondDb, taskDao = counting)
            firstRepo.create(task("t1")).getOrThrow()

            // The gate holds the first writer's row read open — inside its write
            // transaction, so the transaction is open with it.
            gated.arm()
            val first =
                async(Dispatchers.Default) {
                    firstRepo.updateWith(TaskId("t1")) { current ->
                        current.copy(title = "written by the first writer")
                    }
                }
            gated.readStarted.await()

            // Only the attempts from here on are the second writer's.
            probe.arm()
            val second =
                async(Dispatchers.Default) {
                    secondRepo.updateWith(TaskId("t1")) { current ->
                        current.copy(description = "written by the second writer")
                    }
                }

            // The second writer is executing the statement that takes the write
            // lock before the observation is made: a writer that had not been
            // scheduled yet looks exactly like a writer that is blocked by the
            // first one's transaction.
            awaitAttempt()
            assertWaitingForTheLock()

            // The second writer must be waiting for the first one's transaction:
            // its read is inside the transaction, and the database has one writer.
            assertNull(
                readBeforeCommit { counting.reads.await() },
                "the second writer read the row while the first writer's transaction was open",
            )

            gated.releaseRead.complete(Unit)
            first.await().getOrThrow()
            second.await().getOrThrow()

            val row = secondRepo.get(TaskId("t1"))!!
            assertEquals(
                "written by the first writer",
                row.title,
                "the second writer read the row the first writer wrote",
            )
            assertEquals(
                "written by the second writer",
                row.description,
                "the second writer's own change landed",
            )
        }

    @Test
    fun `a second tag writer reads the tags the first one wrote`() =
        runTest {
            val gated = GatedTagReadDao(firstDb.taskDao())
            val counting = CountingTagReadDao(secondDb.taskDao())
            val firstRepo = repo(firstDb, taskDao = gated)
            val secondRepo = repo(secondDb, taskDao = counting)
            firstRepo.create(task("t1")).getOrThrow()

            // The gate holds the first writer's tag read open — inside its write
            // transaction, so the transaction is open with it.
            gated.arm()
            val first =
                async(Dispatchers.Default) {
                    firstRepo.addTags(TaskId("t1"), listOf(tagA), TagEditActor.User).getOrThrow()
                }
            gated.readStarted.await()

            // Only the attempts from here on are the second writer's.
            probe.arm()
            val second =
                async(Dispatchers.Default) {
                    secondRepo.addTags(TaskId("t1"), listOf(tagB), TagEditActor.User).getOrThrow()
                }

            // The second writer is executing the statement that takes the write
            // lock before the observation is made.
            awaitAttempt()
            assertWaitingForTheLock()

            // The second writer gets as far as it can while the first writer holds
            // the transaction: it must not get past the transaction's own read.
            assertNull(
                readBeforeCommit { counting.reads.await() },
                "the second writer read the tag set while the first writer's transaction was open",
            )

            gated.releaseRead.complete(Unit)
            first.await()
            second.await()

            val tags = secondRepo.getTagIds(TaskId("t1")).first()
            assertEquals(
                setOf(tagA, tagB),
                tags.toSet(),
                "the second writer read the tags the first writer wrote",
            )
        }

    @Test
    fun `a second series writer reads the members the first one wrote`() =
        runTest {
            val gated = GatedSeriesReadDao(firstDb.taskDao())
            val counting = CountingSeriesReadDao(secondDb.taskDao())
            val firstRepo = repo(firstDb, taskDao = gated)
            val secondRepo = repo(secondDb, taskDao = counting)
            firstRepo
                .createSeries(listOf(task("t1", seriesId = seriesId), task("t2", seriesId = seriesId)))
                .getOrThrow()

            // The gate holds the first writer's member read open — inside its write
            // transaction, so the transaction is open with it.
            gated.arm()
            val first =
                async(Dispatchers.Default) {
                    firstRepo.updateTaskOrSeries(TaskId("t1"), then = {}) { _, members ->
                        members.map { it.copy(title = "written by the first writer") }
                    }
                }
            gated.readStarted.await()

            // Only the attempts from here on are the second writer's.
            probe.arm()
            val second =
                async(Dispatchers.Default) {
                    secondRepo.updateTaskOrSeries(TaskId("t1"), then = {}) { _, members ->
                        members.map { it.copy(description = "written by the second writer") }
                    }
                }

            // The second writer is executing the statement that takes the write
            // lock before the observation is made.
            awaitAttempt()
            assertWaitingForTheLock()

            assertNull(
                readBeforeCommit { counting.reads.await() },
                "the second writer read the members while the first writer's transaction was open",
            )

            gated.releaseRead.complete(Unit)
            first.await().getOrThrow()
            second.await().getOrThrow()

            val members = secondRepo.getSeries(seriesId)
            assertEquals(2, members.size)
            members.forEach { member ->
                assertEquals(
                    "written by the first writer",
                    member.title,
                    "the second writer read the members the first writer wrote",
                )
                assertEquals(
                    "written by the second writer",
                    member.description,
                    "the second writer's own change landed",
                )
            }
        }

    /**
     * The membership of a series is the repository's to decide.
     *
     * The decision the caller hands over may change the row it is about — but
     * not the series that row belongs to. The row was read inside the
     * transaction, and the series it belongs to is the one it belongs to now; a
     * decision that changes it would detach the row behind the repository's back.
     * A row leaves its series through the detach, and joins one through the
     * adoption.
     */
    @Test
    fun `a decision that changes the series of the addressed task is refused`() =
        runTest {
            val firstRepo = repo(firstDb)
            firstRepo
                .createSeries(listOf(task("t1", seriesId = seriesId), task("t2", seriesId = seriesId)))
                .getOrThrow()

            val result =
                firstRepo.updateTaskOrSeries(TaskId("t1"), then = {}) { addressed, _ ->
                    listOf(addressed.copy(seriesId = TaskSeriesId("other")))
                }

            assertTrue(result.isFailure, "the decision that changes the membership is refused")
            val members = firstRepo.getSeries(seriesId)
            assertEquals(2, members.size, "the series still holds the two rows it held")
            assertTrue(
                members.all { it.seriesId == seriesId },
                "the membership did not change: ${members.map { it.seriesId }}",
            )
        }

    /**
     * Waits until the second writer is executing the statement that takes the write lock.
     *
     * The wait is what makes the observation deterministic. A second writer that
     * has not been scheduled yet looks exactly like a second writer that is
     * blocked by the first one's transaction: without this handshake the test
     * would pass for the wrong reason — because the writer never ran, not because
     * the transaction held it back.
     *
     * The signal comes from the database itself: the second writer's connection
     * reports the execution of the write transaction's statement. The writer has
     * reached the lock, and everything after this point is the database's doing.
     *
     * The wait is real time, not the test scheduler's virtual time: the second
     * writer runs on [Dispatchers.Default], and a virtual timeout would fire
     * before it had run at all — the wait would prove nothing, and the test
     * would cancel itself while the first writer still held the transaction.
     */
    private suspend fun awaitAttempt() {
        withContext(Dispatchers.Default) {
            withTimeout(START_WINDOW) { probe.await() }
        }
    }

    /**
     * Asserts that the second writer is waiting for the lock the first writer holds.
     *
     * The probe watched the *execution* of the write transaction's statement, so
     * this says two things at once: the writer reached the lock, and the lock did
     * not give. An execution that had returned would mean the writer got the
     * transaction while the first writer still held it — the defect the test is
     * about. An execution that had been refused would mean the writer never
     * waited at all.
     *
     * And the writer is not merely *at* the lock: it is inside SQLite's own step,
     * the call that blocks until the lock is free or the busy timeout runs out.
     * The signal alone would not say that — a writer that is merely late looks
     * exactly like a writer that waits — so the thread that began the execution
     * is asked for its stack, and the frame is the proof.
     *
     * ## Why this polls, against the issue's "no `delay()`" criterion
     *
     * Issue #3331 asks the tests to use deterministic gates and no `delay()`. Every
     * handshake in this file is such a gate — `probe.await()` is a suspension on a
     * signal the database raises. This one observation cannot be: the frame exists
     * only *while* the writer is blocked inside `nativeStep`, and the driver raises
     * nothing from there.
     *
     * An event was tried and removed rather than shipped. Raising it from
     * `executionEntered` does not work — that report is made *before* `step()`, so
     * the frame is not in the stack yet, and five tests timed out on the signal that
     * never came. The only event that could fire is from inside the bundled driver,
     * which this repository does not own. So the exception is resolved explicitly
     * rather than silently taken: what the poll establishes is an *observation* of
     * a thread that is already blocked, bounded by `NATIVE_WINDOW`, and the
     * assertion it feeds is a fact about the stack, not about the timing. A loaded
     * machine makes the window longer, not the result different — and
     * `NATIVE_WINDOW` is the window, not a sleep.
     *
     * It can still expire: the writer reports its execution and may be descheduled
     * before `step()` reaches the driver, so a loaded runner can keep it away longer
     * than the window and fail a writer whose transaction is sound. That is a false
     * negative, and it is not removable from here — the only place that could signal
     * the frame is inside the bundled driver. The window is sized for the CI runner.
     */
    private suspend fun assertWaitingForTheLock() {
        assertEquals(
            0,
            probe.finishedExecutions(),
            "the second writer's write transaction was taken while the first writer still held it",
        )
        assertEquals(
            0,
            probe.failedExecutions(),
            "the second writer's write transaction was refused instead of waiting for the lock",
        )
        try {
            withContext(Dispatchers.Default) {
                withTimeout(NATIVE_WINDOW) {
                    while (!probe.waitingInNativeStep()) delay(NATIVE_POLL)
                }
            }
        } catch (timeout: TimeoutCancellationException) {
            throw AssertionError(
                "the second writer was not observed inside the bundled driver's native step " +
                    "within $NATIVE_WINDOW; this usually means the bundled SQLite driver " +
                    "changed its internal frame name. Diagnostic:\n${probe.contentionDiagnostic()}",
                timeout,
            )
        }
    }

    /**
     * Waits a bounded while for [read], on the real clock.
     *
     * The wait is real time, not the test scheduler's virtual time: the second
     * writer runs on [Dispatchers.Default], and a virtual timeout would fire
     * before it had run at all — the wait would prove nothing.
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
     *
     * The reads of the *second* writer are counted, so a read that got past the
     * first writer's transaction is visible.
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

        override suspend fun getSeriesForUser(
            seriesId: String,
            userId: String,
        ): List<TaskEntity> {
            reads.complete(Unit)
            return delegate.getSeriesForUser(seriesId, userId)
        }
    }

    /**
     * A DAO whose tag read can be held open.
     *
     * The tag set is read by the writer *inside* the write transaction, through the
     * one-shot query: a flow is observed outside the transaction and cannot see what
     * it has written. The gate is therefore on the one-shot read, which is the read
     * that has to happen inside the transaction.
     */
    private class GatedTagReadDao(private val delegate: TaskDao) : TaskDao by delegate {
        val readStarted = CompletableDeferred<Unit>()
        val releaseRead = CompletableDeferred<Unit>()

        private var armed = false

        /** Arms the gate: the next tag read is the one that is held open. */
        fun arm() {
            armed = true
        }

        override suspend fun getTagIdsForUserOnce(
            taskId: String,
            userId: String,
        ): List<String> {
            if (armed) {
                armed = false
                readStarted.complete(Unit)
                releaseRead.await()
            }
            return delegate.getTagIdsForUserOnce(taskId, userId)
        }
    }

    /**
     * A DAO that counts the tag reads that go through it.
     */
    private class CountingTagReadDao(private val delegate: TaskDao) : TaskDao by delegate {
        val reads = CompletableDeferred<Unit>()

        override suspend fun getTagIdsForUserOnce(
            taskId: String,
            userId: String,
        ): List<String> {
            reads.complete(Unit)
            return delegate.getTagIdsForUserOnce(taskId, userId)
        }
    }

    private companion object {
        /** How long the second writer is given to get past the first one's transaction. */
        val READ_WINDOW = 250.milliseconds

        /** How long the second writer is given to signal that it started. */
        val START_WINDOW = 10.seconds

        /** How long the second writer is given to be seen inside SQLite's own step. */
        val NATIVE_WINDOW = 2.seconds

        /** How often the second writer's stack is looked at while it waits. */
        val NATIVE_POLL = 10.milliseconds
    }
}
