@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.tasks

import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.textIndex
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.sync.FakeSyncRepository
import com.singularity.todo.core.sync.SyncRepository
import com.singularity.todo.feature.tasks.data.TaskRepositoryImpl
import com.singularity.todo.feature.tasks.domain.logic.DependencyValidatorImpl
import com.singularity.todo.feature.tasks.domain.model.RecurrenceSpec
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskDocument
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskSeriesId
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import com.singularity.todo.test.fakes.FakeAuthRepository
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeTaskRepository
import com.singularity.todo.test.fakes.FakeUnitOfWork
import io.qameta.allure.Epic
import io.qameta.allure.Feature
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.DateTimeUnit
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.AfterTest
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock

/**
 * The membership contract of a series row: the generic write may not change
 * it, and the planned detach may change nothing but it.
 *
 * ## Why this is a class of its own
 *
 * The scenarios live here rather than in [TaskRepositoryContractTest] because
 * that class is already at the size the detekt rule allows; a contract test
 * that is too large to be added to is a contract test that stops growing.
 *
 * ## What the contract is
 *
 * The membership of a row — the series it belongs to — is not an edit of that
 * row: it is a change of the series, and the series operations are the ones
 * that read the series and decide on it. So:
 *
 * - the generic [TaskRepository.update] refuses a row that leaves its series
 *   and a row that joins one;
 * - [TaskRepository.detachRowsFromSeries] takes the rows out of the series and
 *   changes nothing else about them;
 * - a row that is not in the series is not detached, and the refusal leaves
 *   the series as it was.
 *
 * The repeat rule is a shared field of a series, and the generic writes
 * refuse it the same way they refuse the membership:
 *
 * - the generic [TaskRepository.update] refuses a row that changes the rule
 *   of the series it belongs to;
 * - the generic [TaskRepository.updateWith] refuses a transform that changes
 *   it;
 * - the generic [TaskRepository.updateAll] refuses a batch that changes it and
 *   a batch that takes a member out of its series;
 * - the remote write ([TaskRepository.upsert]) is the one path that may carry
 *   a membership change, and it repairs the series the row left behind: a
 *   series that keeps one member is a series the database cannot explain.
 *
 * Both implementations run the scenarios: [FakeTaskSeriesMembershipContractTest]
 * and [RoomTaskSeriesMembershipContractTest].
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Tag("slow")
@Tag("slow:data")
abstract class TaskSeriesMembershipContractTest {
    private val alice = UserId("alice")

    /** Creates a repository scoped to [userId]. Called once per test by the base class. */
    protected abstract suspend fun newRepository(userId: UserId): TaskRepository

    private fun task(
        id: String,
        title: String = "T",
    ): Task =
        Task(
            id = TaskId(id),
            title = title,
            userId = alice,
            createdAt = Clock.System.now(),
            updatedAt = Clock.System.now(),
        )

    /** The rule the series repeats by: every week, counted from the due date. */
    private val rule = RecurrenceSpec.Interval(RecurrenceSpec.RecurrenceBase.FROM_DUE, 1, DateTimeUnit.WEEK)

    /** Another rule of the same series — a rule a generic write may not swap in. */
    private val otherRule = RecurrenceSpec.Interval(RecurrenceSpec.RecurrenceBase.FROM_DUE, 2, DateTimeUnit.MONTH)

    @Test
    fun `update refuses a row that leaves its series`() =
        runTest {
            val repo = newRepository(alice)
            val seriesId = TaskSeriesId("series-10")
            repo.createSeries(
                listOf(
                    task("p1", title = "Pay the rent").copy(seriesId = seriesId, recurrence = rule),
                    task("p2", title = "Pay the rent").copy(seriesId = seriesId, recurrence = rule),
                ),
            )
            advanceUntilIdle()

            val member = repo.observeSeries(seriesId).first().first { it.id.value == "p1" }
            val result = repo.update(member.copy(seriesId = null, recurrence = null))

            assertTrue(result.isFailure, "a generic update may not take a row out of its series")
            advanceUntilIdle()
            val stored = repo.observeSeries(seriesId).first()
            assertEquals(2, stored.size, "the refused write left the series as it was")
            assertTrue(stored.all { it.seriesId == seriesId })
        }

    @Test
    fun `update refuses a row that joins a series`() =
        runTest {
            val repo = newRepository(alice)
            val seriesId = TaskSeriesId("series-11")
            repo.create(task("p3"))
            advanceUntilIdle()

            val stored = repo.observeAll().first().first { it.id.value == "p3" }
            val result =
                repo.update(
                    stored.copy(seriesId = seriesId, recurrence = rule),
                )

            assertTrue(result.isFailure, "a generic update may not move a row into a series")
            advanceUntilIdle()
            val after = repo.observeAll().first().first { it.id.value == "p3" }
            assertNull(after.seriesId, "the refused write left the row as it was")
        }

    @Test
    fun `update refuses a row that changes the rule of its series`() =
        runTest {
            val repo = newRepository(alice)
            val seriesId = TaskSeriesId("series-20")
            repo.createSeries(
                listOf(
                    task("q1", title = "Pay the rent").copy(seriesId = seriesId, recurrence = rule),
                    task("q2", title = "Pay the rent").copy(seriesId = seriesId, recurrence = rule),
                ),
            )
            advanceUntilIdle()

            val member = repo.observeSeries(seriesId).first().first { it.id.value == "q1" }
            val result = repo.update(member.copy(recurrence = otherRule))

            assertTrue(result.isFailure, "a generic update may not change the rule of a series")
            advanceUntilIdle()
            val stored = repo.observeSeries(seriesId).first()
            assertTrue(
                stored.all { it.recurrence != otherRule },
                "the rule of the series stayed what it was",
            )
        }

    @Test
    fun `updateWith refuses a transform that changes the rule of the series`() =
        runTest {
            val repo = newRepository(alice)
            val seriesId = TaskSeriesId("series-21")
            repo.createSeries(
                listOf(
                    task("q2", title = "Pay the rent").copy(seriesId = seriesId, recurrence = rule),
                    task("q3", title = "Pay the rent").copy(seriesId = seriesId, recurrence = rule),
                ),
            )
            advanceUntilIdle()

            val result = repo.updateWith(TaskId("q2")) { it.copy(recurrence = otherRule) }

            assertTrue(result.isFailure, "a generic read-modify-write may not change the rule of a series")
            advanceUntilIdle()
            val stored = repo.observeSeries(seriesId).first()
            assertTrue(
                stored.all { it.recurrence != otherRule },
                "the rule of the series stayed what it was",
            )
        }

    @Test
    fun `updateAll refuses a member that leaves its series`() =
        runTest {
            val repo = newRepository(alice)
            val seriesId = TaskSeriesId("series-22")
            repo.createSeries(
                listOf(
                    task("q4", title = "Pay the rent").copy(seriesId = seriesId, recurrence = rule),
                    task("q5", title = "Pay the rent").copy(seriesId = seriesId, recurrence = rule),
                ),
            )
            advanceUntilIdle()

            val member = repo.observeSeries(seriesId).first().first { it.id.value == "q4" }
            val result = repo.updateAll(listOf(member.copy(seriesId = null, recurrence = null)))

            assertTrue(result.isFailure, "a batch write may not take a member out of its series")
            advanceUntilIdle()
            val stored = repo.observeSeries(seriesId).first()
            assertEquals(2, stored.size, "the refused write left the series as it was")
            assertTrue(stored.all { it.seriesId == seriesId })
        }

    @Test
    fun `updateAll refuses a member that changes the rule of its series`() =
        runTest {
            val repo = newRepository(alice)
            val seriesId = TaskSeriesId("series-23")
            repo.createSeries(
                listOf(
                    task("q6", title = "Pay the rent").copy(seriesId = seriesId, recurrence = rule),
                    task("q7", title = "Pay the rent").copy(seriesId = seriesId, recurrence = rule),
                ),
            )
            advanceUntilIdle()

            val member = repo.observeSeries(seriesId).first().first { it.id.value == "q6" }
            val result = repo.updateAll(listOf(member.copy(recurrence = otherRule)))

            assertTrue(result.isFailure, "a batch write may not change the rule of a series")
            advanceUntilIdle()
            val stored = repo.observeSeries(seriesId).first()
            assertTrue(
                stored.all { it.recurrence != otherRule },
                "the rule of the series stayed what it was",
            )
        }

    @Test
    fun `upsert takes the member left behind out of the series the row left`() =
        runTest {
            val repo = newRepository(alice)
            val seriesId = TaskSeriesId("series-24")
            repo.createSeries(
                listOf(
                    task("q8", title = "Pay the rent").copy(seriesId = seriesId, recurrence = rule),
                    task("q9", title = "Pay the rent").copy(seriesId = seriesId, recurrence = rule),
                ),
            )
            advanceUntilIdle()

            val member = repo.observeSeries(seriesId).first().first { it.id.value == "q8" }
            // The other device took the row out of the series: the document says
            // so, and the local write path is not what decides it.
            repo.upsert(
                TaskDocument(
                    task = member.copy(seriesId = null, recurrence = null),
                    tags = null,
                    blockedBy = null,
                ),
            )
            advanceUntilIdle()

            val series = repo.observeSeries(seriesId).first()
            assertTrue(series.isEmpty(), "the series kept no member: a series of one is not a series")
            // The two rows of this series, and not the whole account: the
            // database is shared by the tests of the class.
            val rows = repo.observeAll().first().filter { it.id.value in setOf("q8", "q9") }
            assertEquals(2, rows.size, "both rows of the series are there")
            assertTrue(rows.all { it.seriesId == null }, "both rows stand alone now")
            assertTrue(rows.all { it.recurrence == null }, "the rule went with the series")
        }

    @Test
    fun `detachRowsFromSeries takes the rows out of the series`() =
        runTest {
            val repo = newRepository(alice)
            val seriesId = TaskSeriesId("series-12")
            repo.createSeries(
                listOf(
                    task("p4", title = "Pay the rent").copy(seriesId = seriesId, recurrence = rule),
                    task("p5", title = "Pay the rent").copy(seriesId = seriesId, recurrence = rule),
                ),
            )
            advanceUntilIdle()

            val result = repo.detachRowsFromSeries(seriesId, listOf(TaskId("p4")))

            assertTrue(result.isSuccess, "the planned detach takes the row out of the series")
            advanceUntilIdle()
            val series = repo.observeSeries(seriesId).first()
            assertEquals(1, series.size, "the row left the series")
            val row = repo.observeAll().first().first { it.id.value == "p4" }
            assertNull(row.seriesId, "the row stands alone now")
            assertNull(row.recurrence, "the rule went with the series")
            assertEquals("Pay the rent", row.title, "the work of the row stayed")
        }

    @Test
    fun `detachRowsFromSeries refuses a row that is not in the series`() =
        runTest {
            val repo = newRepository(alice)
            val seriesId = TaskSeriesId("series-13")
            repo.createSeries(
                listOf(
                    task("p6", title = "Pay the rent").copy(seriesId = seriesId, recurrence = rule),
                    task("p7", title = "Pay the rent").copy(seriesId = seriesId, recurrence = rule),
                ),
            )
            advanceUntilIdle()

            val result = repo.detachRowsFromSeries(TaskSeriesId("series-14"), listOf(TaskId("p6")))

            assertTrue(result.isFailure, "a row of another series is not detached")
            advanceUntilIdle()
            assertEquals(2, repo.observeSeries(seriesId).first().size, "the series kept its members")
        }
}

/**
 * Runs the membership contract against [FakeTaskRepository].
 *
 * Fast (~100 ms): no SQLite, no I/O.
 */
@Epic("Tasks")
@Feature("Tasks")
class FakeTaskSeriesMembershipContractTest : TaskSeriesMembershipContractTest() {
    override suspend fun newRepository(userId: UserId): TaskRepository {
        val auth = FakeAuthRepository(Session.Anonymous(userId))
        val currentUser = FakeProfileAwareCurrentUser(auth)
        return FakeTaskRepository(explicitCurrentUser = currentUser)
    }
}

/**
 * Runs the membership contract against a real [TaskRepositoryImpl] backed by a
 * `BundledSQLiteDriver` on a throwaway in-memory database.
 */
@Tag("slow")
class RoomTaskSeriesMembershipContractTest : TaskSeriesMembershipContractTest() {
    // One database per test class, shared across all test methods — the same shape
    // as the sibling Room contract test.
    private val fixtureLazy = lazy { DatabaseTestFixture.inMemory() }
    private val fixture: DatabaseTestFixture by fixtureLazy

    private val dbLazy =
        lazy {
            fixture.database()
        }
    private val db: AppDatabase by dbLazy

    @AfterTest
    fun tearDown() {
        if (fixtureLazy.isInitialized()) fixture.close()
    }

    override suspend fun newRepository(userId: UserId): TaskRepository {
        val auth = FakeAuthRepository(Session.Anonymous(userId))
        val currentUser = FakeProfileAwareCurrentUser(auth)
        val syncRepo: SyncRepository = FakeSyncRepository()
        return TaskRepositoryImpl(
            taskDao = db.taskDao(),
            textIndex = db.textIndex(currentUser),
            clock = kotlin.time.Clock.System,
            currentUser = currentUser,
            syncRepository = syncRepo,
            dependencyValidator = DependencyValidatorImpl(db.taskDao(), currentUser),
            unitOfWork = FakeUnitOfWork(),
        )
    }
}
