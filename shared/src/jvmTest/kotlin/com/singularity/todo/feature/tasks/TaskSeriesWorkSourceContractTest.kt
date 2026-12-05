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
import com.singularity.todo.feature.tasks.domain.model.Task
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
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.AfterTest
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * The work-source contract of a generic row update: which row of a series says
 * what the work is after an edit of one of its rows.
 *
 * ## Why this is a class of its own
 *
 * The scenarios live here rather than in [TaskRepositoryContractTest] because
 * that class is already at the size the detekt rule allows.
 *
 * ## What the contract is
 *
 * A row update may answer with one row of a series, and the repair around the
 * write asks which row of the series carries the work:
 *
 * - an edit that changed a shared field - the title, the project, the tags -
 *   makes the edited row the work, and the rest of the series follows it;
 * - an edit that changed no shared field - an occurrence-only edit, whose due
 *   date moved but whose title did not - leaves the work as it was, so the row
 *   that said it before the write still says it. The edited row must not
 *   become the work just because the edit made it the newest row of the
 *   series;
 * - a row that stands alone has no series and no work source: it keeps saying
 *   what it says.
 *
 * Both implementations run the scenarios: [FakeTaskSeriesWorkSourceContractTest]
 * and [RoomTaskSeriesWorkSourceContractTest]. The same assertions on both
 * sides are the parity the finding asked for: a fake that answered a different
 * question would pass its own tests and fail the production ones.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Tag("slow")
@Tag("slow:data")
abstract class TaskSeriesWorkSourceContractTest {
    private val alice = UserId("alice")

    /** Creates a repository scoped to [userId]. Called once per test by the base class. */
    protected abstract suspend fun newRepository(userId: UserId): TaskRepository

    /**
     * A row with a chosen title and a chosen stamp.
     *
     * The stamp is what says which row of a series is the canonical one, so a
     * test that seeds a series has to say which row is the newer one - a seed
     * that left both stamps equal would not name a work at all.
     */
    private fun task(
        id: String,
        title: String,
        updatedAtMillis: Long,
        seriesId: TaskSeriesId? = null,
    ): Task =
        Task(
            id = TaskId(id),
            title = title,
            userId = alice,
            createdAt = Instant.fromEpochMilliseconds(updatedAtMillis),
            updatedAt = Instant.fromEpochMilliseconds(updatedAtMillis),
            seriesId = seriesId,
        )

    /**
     * An occurrence-only edit of a row that is not the work.
     *
     * The series says two things at once: the newer row says what the work
     * is, the older row says something stale about it. The edit touches the
     * occurrence of the stale row - its due date - and says nothing about the
     * work.
     */
    @Test
    fun `an occurrence-only edit does not make the edited row the work`() =
        runTest {
            val repo = newRepository(alice)
            val series = TaskSeriesId("series-ws-1")
            repo.create(task("ws1", title = "Stale work", updatedAtMillis = 1_000, seriesId = series))
            repo.create(task("ws2", title = "The work", updatedAtMillis = 2_000, seriesId = series))
            advanceUntilIdle()

            val result =
                repo.updateWith(TaskId("ws1")) { current ->
                    current.copy(
                        dueDate = LocalDate(2026, 4, 1),
                        updatedAt = Instant.fromEpochMilliseconds(3_000),
                    )
                }

            assertTrue(result.isSuccess, "the occurrence-only edit is a legal edit")
            advanceUntilIdle()

            val rows = repo.observeSeries(series).first().associateBy { it.id.value }
            assertEquals(
                "The work",
                rows.getValue("ws2").title,
                "the row that says what the work is kept saying it",
            )
            assertEquals(
                "The work",
                rows.getValue("ws1").title,
                "the edited row was realigned to the work rather than to its own stale title",
            )
            assertEquals(
                LocalDate(2026, 4, 1),
                rows.getValue("ws1").dueDate,
                "the occurrence the edit moved was written",
            )
        }

    /**
     * The edited row is the newest row of the series after the edit, and it is
     * still not the work.
     *
     * The stamp is what the canonical order of a series reads, so this is the
     * case where picking the newest row would have been wrong: the edit made
     * the stale row the newest one, and the work did not change with it.
     */
    @Test
    fun `the edited row becomes the newest row of the series and is still not the work`() =
        runTest {
            val repo = newRepository(alice)
            val series = TaskSeriesId("series-ws-2")
            repo.create(task("ws3", title = "Stale work", updatedAtMillis = 1_000, seriesId = series))
            repo.create(task("ws4", title = "The work", updatedAtMillis = 2_000, seriesId = series))
            advanceUntilIdle()

            repo
                .updateWith(TaskId("ws3")) { current ->
                    current.copy(updatedAt = Instant.fromEpochMilliseconds(9_000))
                }.getOrThrow()
            advanceUntilIdle()

            val rows = repo.observeSeries(series).first().associateBy { it.id.value }
            assertTrue(
                rows.getValue("ws3").updatedAt > rows.getValue("ws4").updatedAt,
                "the edited row is the newest row of the series",
            )
            assertEquals(
                "The work",
                rows.getValue("ws4").title,
                "the series still says what it said before the edit",
            )
            assertEquals(
                "The work",
                rows.getValue("ws3").title,
                "the edited row was realigned to the work",
            )
        }

    /**
     * An edit that changed a shared field is the new work.
     *
     * The row that was edited says something new about the work, so the rest
     * of the series follows it - even when the row that said it before was the
     * newer one.
     */
    @Test
    fun `an edit of a shared field makes the edited row the work`() =
        runTest {
            val repo = newRepository(alice)
            val series = TaskSeriesId("series-ws-3")
            repo.create(task("ws5", title = "Stale work", updatedAtMillis = 1_000, seriesId = series))
            repo.create(task("ws6", title = "The work", updatedAtMillis = 2_000, seriesId = series))
            advanceUntilIdle()

            repo
                .updateWith(TaskId("ws5")) { current ->
                    current.copy(
                        title = "Brand new work",
                        updatedAt = Instant.fromEpochMilliseconds(3_000),
                    )
                }.getOrThrow()
            advanceUntilIdle()

            val rows = repo.observeSeries(series).first().associateBy { it.id.value }
            assertEquals(
                "Brand new work",
                rows.getValue("ws5").title,
                "the edited row says what the work is now",
            )
            assertEquals(
                "Brand new work",
                rows.getValue("ws6").title,
                "the other member of the series followed the work",
            )
        }

    /**
     * A row that stands alone is given no work source.
     *
     * There is no series to carry the work, so there is nothing to align the
     * row to - and, more importantly, no other row that the write may touch.
     */
    @Test
    fun `a row that stands alone is given no work source`() =
        runTest {
            val repo = newRepository(alice)
            val series = TaskSeriesId("series-ws-4")
            repo.create(task("ws7", title = "The work", updatedAtMillis = 1_000, seriesId = series))
            repo.create(task("ws8", title = "The work", updatedAtMillis = 2_000, seriesId = series))
            repo.create(task("ws9", title = "A task of its own", updatedAtMillis = 1_000))
            advanceUntilIdle()

            repo
                .updateWith(TaskId("ws9")) { current ->
                    current.copy(title = "Edited on its own", updatedAt = Instant.fromEpochMilliseconds(3_000))
                }.getOrThrow()
            advanceUntilIdle()

            val rows = repo.observeSeries(series).first().associateBy { it.id.value }
            assertEquals(
                "The work",
                rows.getValue("ws7").title,
                "the series was not touched by the edit of a row that stands alone",
            )
            assertEquals(
                "The work",
                rows.getValue("ws8").title,
                "the series was not touched by the edit of a row that stands alone",
            )
            val standalone = repo.observeAll().first().first { it.id.value == "ws9" }
            assertEquals(
                "Edited on its own",
                standalone.title,
                "the row that stands alone says what the caller wrote",
            )
        }
}

/**
 * Runs the work-source contract against [FakeTaskRepository].
 *
 * Fast (~100 ms): no SQLite, no I/O.
 */
@Epic("Tasks")
@Feature("Tasks")
class FakeTaskSeriesWorkSourceContractTest : TaskSeriesWorkSourceContractTest() {
    override suspend fun newRepository(userId: UserId): TaskRepository {
        val auth = FakeAuthRepository(Session.Anonymous(userId))
        val currentUser = FakeProfileAwareCurrentUser(auth)
        return FakeTaskRepository(explicitCurrentUser = currentUser)
    }
}

/**
 * Runs the work-source contract against a real [TaskRepositoryImpl] backed by
 * a BundledSQLiteDriver on a throwaway in-memory database.
 */
@Tag("slow")
class RoomTaskSeriesWorkSourceContractTest : TaskSeriesWorkSourceContractTest() {
    // One database per test class, shared across all test methods - the same shape
    // as the sibling Room contract tests.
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
