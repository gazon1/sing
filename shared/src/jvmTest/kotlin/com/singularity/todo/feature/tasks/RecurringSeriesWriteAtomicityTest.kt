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
import com.singularity.todo.feature.tasks.data.TaskRepositoryImpl
import com.singularity.todo.feature.tasks.domain.logic.DependencyValidatorImpl
import com.singularity.todo.feature.tasks.domain.model.RecurrenceSpec
import com.singularity.todo.feature.tasks.domain.model.RecurrenceSpec.RecurrenceBase
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskSeriesId
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import com.singularity.todo.feature.tasks.domain.usecase.MaterializeRecurringSeriesUseCase
import com.singularity.todo.feature.tasks.domain.usecase.UpdateTaskSeriesUseCase
import com.singularity.todo.test.fakes.FakeAuthRepository
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import io.qameta.allure.Epic
import io.qameta.allure.Feature
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Tag
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * The write of a recurring series is one write, against a real database.
 *
 * ## What is under test
 *
 * A recurring series is two things at once: the rows and the rule that gives them
 * their dates. Changing the rule is therefore two writes — the rule on the rows,
 * and the occurrences the new rule gives — and if those two writes are not one
 * write, the series can end up saying two different things: the rows carry one
 * rule and the dates belong to another.
 *
 * Two tests here, one property:
 *
 * * a **second writer** that comes in while the first one is writing must not see
 *   a half-written series — the rule it reads is the rule the first writer's whole
 *   write left behind, dates included;
 * * a **failed re-plan** must leave the series as it was — a series that carries a
 *   rule whose occurrences do not exist is worse than a failed write.
 *
 * ## How the overlap is made
 *
 * The first writer's DAO holds its member read open. The read is inside the write
 * transaction, so the transaction is open while the read waits.
 *
 * The two writers are two **instances of the same database file**, not two
 * repositories on one instance. That is what makes the wait visible: with one
 * instance the second writer waits inside Room's connection pool, where a test
 * cannot see it, and "the writer is blocked" and "the writer never ran" look the
 * same. With two instances each writer has a connection of its own, and the
 * second one meets the database's own write lock — the lock the first writer's
 * transaction holds.
 *
 * The second writer's driver reports the write transactions its connection
 * executes. Room begins a write transaction with `BEGIN IMMEDIATE`, and SQLite
 * takes the write lock when that statement is *executed*: the report says that
 * the writer reached the database and is executing the statement that takes the
 * lock, which is what tells a blocked writer from a writer that never ran.
 *
 * The second writer's DAO records the rows its transaction read. That recording is
 * the observation the first test asserts on: what the second writer saw is what
 * the first writer's whole write left behind.
 *
 * ## What the dates are
 *
 * The rules are chosen so the two writers disagree about the dates:
 *
 * - the first writer moves the open occurrence to 2026-11-05 (monthly, on the 5th);
 * - the second writer moves it to 2026-11-20 (monthly, on the 20th).
 *
 * The anchor (2026-10-05) is the row that stays: the window looks strictly after
 * the anchor, so the anchor's own row is never moved.
 *
 * @see com.singularity.todo.feature.tasks.domain.port.TaskRepository
 */
@Tag("slow")
@Tag("slow:data")
@Epic("Tasks")
@Feature("Tasks")
class RecurringSeriesWriteAtomicityTest {
    private val alice = UserId("alice")
    private val seriesId = TaskSeriesId("series-1")

    private val anchorDate = LocalDate(2026, 10, 5)
    private val openDate = LocalDate(2026, 10, 12)

    /** The date the first writer's rule gives the open occurrence. */
    private val firstWritersDate = LocalDate(2026, 11, 5)

    /** The date the second writer's rule gives it. */
    private val secondWritersDate = LocalDate(2026, 11, 20)

    private val weekly = RecurrenceSpec.Interval(RecurrenceBase.FROM_DUE, 1, DateTimeUnit.WEEK)
    private val daily = RecurrenceSpec.Interval(RecurrenceBase.FROM_DUE, 1, DateTimeUnit.DAY)
    private val firstWritersRule = RecurrenceSpec.Monthly(RecurrenceBase.FROM_DUE, 5)
    private val secondWritersRule = RecurrenceSpec.Monthly(RecurrenceBase.FROM_DUE, 20)

    /** A fixed timestamp, so the fixtures do not depend on the wall clock. */
    private val fixedInstant: Instant = Instant.fromEpochMilliseconds(1_790_812_800_000)

    private val fixture = DatabaseTestFixture.onDisk()

    /** The database the first writer writes through. */
    private val firstDb: AppDatabase by lazy { fixture.database() }

    /** The write transactions the second writer's connections began. */
    private val probe = WriteTransactionProbe()

    /**
     * The database the second writer writes through: a second instance over the
     * same file, on a driver that reports the write transactions it begins.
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
        taskDao: TaskDao = db.taskDao(),
    ): TaskRepository {
        val auth = FakeAuthRepository(Session.Anonymous(alice))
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

    /**
     * The write of a series, with the materialiser that fills its window.
     *
     * The materialiser is bound to the same repository as the write: the re-plan
     * reads the series through the repository that writes it.
     */
    private fun writeOf(
        repo: TaskRepository,
        db: AppDatabase,
    ): UpdateTaskSeriesUseCase {
        val clock = FakeClock(fixedInstant)
        return UpdateTaskSeriesUseCase(
            repo = repo,
            materialize = MaterializeRecurringSeriesUseCase(repo, RoomUnitOfWork(db), clock),
            clock = clock,
        )
    }

    private fun member(
        id: String,
        dueDate: LocalDate,
    ) = Task(
        id = TaskId(id),
        title = "Pay the rent",
        dueDate = dueDate,
        userId = alice,
        seriesId = seriesId,
        recurrence = weekly,
        createdAt = fixedInstant,
        updatedAt = fixedInstant,
    )

    @Test
    fun `the second writer does not see a half-written series`() =
        runTest {
            val gated = GatedSeriesReadDao(firstDb.taskDao())
            val recording = RecordingSeriesReadDao(secondDb.taskDao())
            val firstRepo = repo(firstDb, gated)
            val secondRepo = repo(secondDb, recording)
            firstRepo
                .createSeries(listOf(member("s1", anchorDate), member("s2", openDate)))
                .getOrThrow()

            // The gate holds the first writer's member read open — inside its write
            // transaction, so the transaction is open with it.
            gated.arm()
            val first =
                async(Dispatchers.Default) {
                    writeOf(firstRepo, firstDb)
                        .updateTaskOrSeries(TaskId("s1"), spreadToSeries = true) {
                            it.copy(recurrence = firstWritersRule)
                        }
                }
            gated.readStarted.await()

            // Only the attempts from here on are the second writer's: the report
            // starts with the writer that is about to be started.
            probe.arm()
            val second =
                async(Dispatchers.Default) {
                    writeOf(secondRepo, secondDb)
                        .updateTaskOrSeries(TaskId("s1"), spreadToSeries = true) {
                            it.copy(recurrence = secondWritersRule)
                        }
                }

            // The second writer is running before the observation is made: a writer
            // that had not been scheduled yet looks exactly like a writer that is
            // blocked by the first one's transaction. The report comes from the
            // database's own statement, so it says the writer reached the database
            // and asked for the write transaction — not merely that its coroutine
            // started.
            awaitAttempt()

            // The second writer is executing the statement that takes the lock, and
            // the lock is the first writer's: it waits there.
            assertWaitingForTheLock()

            // The second writer must wait for the first writer's whole operation: the
            // rule write and the re-plan are one transaction, so there is no point in
            // the first operation where the second writer could come in.
            assertNull(
                readBeforeCommit { recording.firstRead.await() },
                "the second writer read the members while the first writer's transaction was open",
            )

            gated.releaseRead.complete(Unit)
            first.await().getOrThrow()
            second.await().getOrThrow()

            // What the second writer read is the observation: the first writer's whole
            // write — the rule *and* the re-plan — is what the second writer found.
            assertEquals(
                listOf(anchorDate, firstWritersDate),
                recording.firstRead.await().mapNotNull { it.dueDate?.let(LocalDate::parse) },
                "the second writer read the series as the first writer's whole write left it — " +
                    "the occurrence the first writer's re-plan moved was already moved",
            )

            val members = secondRepo.getSeries(seriesId)
            assertEquals(2, members.size, "the series holds the two rows it held")
            assertTrue(
                members.all { it.recurrence == secondWritersRule },
                "the series carries the rule of the writer that committed last: " +
                    members.map { it.recurrence },
            )
            assertEquals(
                secondWritersDate,
                members.first { it.id.value == "s2" }.dueDate,
                "the open occurrence is on the date the second writer's rule gives, " +
                    "not the date the first writer's rule gave",
            )
            assertEquals(
                anchorDate,
                members.first { it.id.value == "s1" }.dueDate,
                "the anchor row keeps its date — it is the occurrence that is already there",
            )
        }

    /**
     * The rule of a series and the window it gives are one write.
     *
     * The first writer is held at the read that already sees the rule it wrote —
     * after the rule write, before the re-plan of the window. The second writer
     * wants the same series and the same lock, so it cannot finish while the first
     * writer holds the transaction: there is no point in the first operation where
     * the second one could come in.
     *
     * That is the whole property. A rule write that commits and a re-plan that
     * runs afterwards leave a window between them, and a writer that comes in
     * through that window is overtaken by a plan built from a rule the series no
     * longer carries: the series ends up saying one thing and its dates say
     * another.
     */
    @Test
    fun `the rule and the window of a series are one write`() =
        runTest {
            val gated = GatedRuleWriteDao(firstDb.taskDao())
            val firstRepo = repo(firstDb, gated)
            val secondRepo = repo(secondDb)
            firstRepo
                .createSeries(listOf(member("s1", anchorDate), member("s2", openDate)))
                .getOrThrow()

            // The gate holds the first writer's read of the series open — the read
            // that already carries the rule the writer has just written.
            gated.arm()
            val first =
                async(Dispatchers.Default) {
                    writeOf(firstRepo, firstDb)
                        .updateTaskOrSeries(TaskId("s1"), spreadToSeries = true) {
                            it.copy(recurrence = firstWritersRule)
                        }
                }
            gated.readStarted.await()

            probe.arm()
            val second =
                async(Dispatchers.Default) {
                    writeOf(secondRepo, secondDb)
                        .updateTaskOrSeries(TaskId("s1"), spreadToSeries = true) {
                            it.copy(recurrence = secondWritersRule)
                        }
                }

            // The second writer asked the database for the write transaction and is
            // waiting for the first writer's transaction to end.
            awaitAttempt()
            assertWaitingForTheLock()

            // The second writer cannot finish while the first writer holds the
            // transaction: the rule write and the re-plan of the window are one
            // write, so the window of the first writer cannot outlive its rule.
            assertNull(
                readBeforeCommit { second.await() },
                "the second writer finished while the first writer's re-plan was still open",
            )

            gated.releaseRead.complete(Unit)
            first.await().getOrThrow()
            second.await().getOrThrow()

            // What the second writer left behind is the series as it stands: the
            // rule of the writer that committed last, and the dates that rule
            // gives. The first writer's window is not there any more — it was
            // never committed apart from its rule.
            val members = secondRepo.getSeries(seriesId)
            assertEquals(2, members.size, "the series holds the two rows it held")
            assertTrue(
                members.all { it.recurrence == secondWritersRule },
                "the series carries the rule of the writer that committed last: " +
                    members.map { it.recurrence },
            )
            assertEquals(
                secondWritersDate,
                members.first { it.id.value == "s2" }.dueDate,
                "the open occurrence is on the date the last writer's rule gives, " +
                    "not the date the first writer's rule gave",
            )
            assertEquals(
                anchorDate,
                members.first { it.id.value == "s1" }.dueDate,
                "the anchor row keeps its date — it is the occurrence that is already there",
            )
        }

    @Test
    fun `a failed re-plan leaves the rule unchanged`() =
        runTest {
            // The re-plan of a daily rule creates occurrences that do not exist yet;
            // the write of one of them fails.
            val failing = FailingNewRowDao(firstDb.taskDao(), setOf("s1", "s2"))
            val firstRepo = repo(firstDb, failing)
            firstRepo
                .createSeries(listOf(member("s1", anchorDate), member("s2", openDate)))
                .getOrThrow()

            val result =
                writeOf(firstRepo, firstDb)
                    .updateTaskOrSeries(TaskId("s1"), spreadToSeries = true) { it.copy(recurrence = daily) }

            assertTrue(result.isFailure, "the failed re-plan is reported as a failure")
            val members = firstRepo.getSeries(seriesId)
            assertEquals(
                listOf(anchorDate, openDate),
                members.map { it.dueDate },
                "the dates the failed re-plan would have written are not there",
            )
            assertTrue(
                members.all { it.recurrence == weekly },
                "the rule change was rolled back with the re-plan that failed: " +
                    members.map { it.recurrence },
            )
        }

    /**
     * Waits until the second writer has asked the database for the write
     * transaction.
     *
     * The wait is what makes the observation deterministic. A second writer that
     * has not been scheduled yet looks exactly like a second writer that is
     * blocked by the first one's transaction: without this handshake the test
     * would pass for the wrong reason — because the writer never ran, not because
     * the transaction held it back.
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
        val observed = probe.awaitNativeStep(NATIVE_WINDOW, NATIVE_POLL)
        check(observed) {
            "the second writer was not observed inside the bundled driver's native step " +
                "within $NATIVE_WINDOW; this usually means the bundled SQLite driver " +
                "changed its internal frame name. Diagnostic:\n${probe.contentionDiagnostic()}"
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
     *   transaction was still open, which is the defect this test is about.
     */
    private suspend fun readBeforeCommit(read: suspend () -> Unit): Unit? =
        withContext(Dispatchers.Default) {
            withTimeoutOrNull(READ_WINDOW) { read() }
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
     * A DAO that records the series reads that go through it.
     *
     * The recording is the observation the test asserts on: what the second
     * writer's transaction read is what the first writer's whole write left behind.
     */
    private class RecordingSeriesReadDao(private val delegate: TaskDao) : TaskDao by delegate {
        val reads = CopyOnWriteArrayList<List<TaskEntity>>()
        val firstRead = CompletableDeferred<List<TaskEntity>>()

        override suspend fun getSeriesForUser(
            seriesId: String,
            userId: String,
        ): List<TaskEntity> {
            val rows = delegate.getSeriesForUser(seriesId, userId)
            reads += rows
            firstRead.complete(rows)
            return rows
        }
    }

    /**
     * A DAO whose series read is held open once the rows it returns carry a new
     * rule.
     *
     * The read that sees the new rule is the one a writer makes **after** it
     * wrote the rule and **before** it re-plans the window — the moment this test
     * needs: the first writer is held with its rule written and its window not
     * yet planned, inside the transaction that wrote the rule.
     */
    private class GatedRuleWriteDao(private val delegate: TaskDao) : TaskDao by delegate {
        val readStarted = CompletableDeferred<Unit>()
        val releaseRead = CompletableDeferred<Unit>()

        private var armed = false
        private var ruleBefore: String? = null

        /** Arms the gate: the next series read that sees a new rule is held open. */
        fun arm() {
            armed = true
            ruleBefore = null
        }

        override suspend fun getSeriesForUser(
            seriesId: String,
            userId: String,
        ): List<TaskEntity> {
            val rows = delegate.getSeriesForUser(seriesId, userId)
            if (!armed) return rows
            val rule = rows.firstOrNull()?.recurrenceRule
            if (ruleBefore == null) {
                // The read that comes before the rule is written: it remembers what
                // the series carried, so that the next read can tell that the rule
                // has changed.
                ruleBefore = rule
                return rows
            }
            if (rule != ruleBefore) {
                armed = false
                readStarted.complete(Unit)
                releaseRead.await()
            }
            return rows
        }
    }

    /**
     * A DAO whose write of a row that does not exist yet fails.
     *
     * The re-plan of a recurring series creates the occurrences the new rule gives;
     * those rows are new, and the write of one of them is the failure this test
     * injects. The rows that are already there are written as they are.
     */
    private class FailingNewRowDao(private val delegate: TaskDao, private val knownIds: Set<String>) :
        TaskDao by delegate {
        override suspend fun upsert(task: TaskEntity) {
            if (task.id !in knownIds) {
                throw IllegalStateException("The re-plan could not write ${task.id}")
            }
            delegate.upsert(task)
        }
    }

    private companion object {
        /** How long the second writer is given to get past the first one's transaction. */
        val READ_WINDOW = 250.milliseconds

        /** How long the second writer is given to reach the database. */
        val START_WINDOW = 10.seconds

        /** How long the second writer is given to be seen inside SQLite's own step. */
        val NATIVE_WINDOW = 2.seconds

        /** How often the second writer's stack is looked at while it waits. */
        val NATIVE_POLL = 10.milliseconds
    }
}
