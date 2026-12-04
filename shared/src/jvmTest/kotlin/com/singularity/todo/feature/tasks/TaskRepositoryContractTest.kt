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
import com.singularity.todo.feature.tasks.domain.model.DependencyVerb
import com.singularity.todo.feature.tasks.domain.model.RecurrenceSpec
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskFilter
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
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.AfterTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * Verifies that [TaskRepository] implementations satisfy the same contract,
 * regardless of whether they are backed by an in-memory fake or a real
 * SQLite database via Room.
 *
 * Both [FakeTaskRepositoryContractTest] and [RoomTaskRepositoryContractTest]
 * extend this class. JUnit discovers the `@Test` methods from the parent and
 * runs them against each subclass's `newRepository()`.
 *
 * ## Motivation
 *
 * `FakeTaskRepository` was the original test double for the data layer.
 * Several bugs were found and fixed in it (user scoping, soft-delete vs hard-delete,
 * read-before-write ownership checks — see [FakeRepositoryFidelityTest]). The fixes
 * were written against `FakeTaskRepository`, raising the question: does a real
 * `TaskRepositoryImpl` on Room behave the same way?
 *
 * ## Adding scenarios
 *
 * 1. Add a regular `@Test` method to this class.
 * 2. Both implementations will run it automatically (JUnit inheritance).
 * 3. Keep assertions on the `TaskRepository` interface only — no DAO-level access.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Tag("slow")
@Tag("slow:data")
abstract class TaskRepositoryContractTest {
    private val alice = UserId("alice")
    private val bob = UserId("bob")

    /** Creates a repository scoped to [userId]. Called once per test by the base class. */
    protected abstract suspend fun newRepository(userId: UserId): TaskRepository

    private fun task(
        id: String,
        uid: UserId = alice,
        title: String = "T",
    ): Task =
        Task(
            id = TaskId(id),
            title = title,
            userId = uid,
            createdAt =
                kotlin.time.Clock.System
                    .now(),
            updatedAt =
                kotlin.time.Clock.System
                    .now(),
        )

    /**
     * Asserts that the seeded rows landed the way the tests that use them name them.
     *
     * A test that seeds a finished row and a deferred row without checking them pins
     * nothing: if `create` normalised either — dropped the completion time, cleared the
     * `someday` flag — the selection assertions would still pass while describing a
     * different set than the one the test names. So the seeds are checked first, and
     * the check reads the rows back rather than trusting what `create` returned.
     */
    private suspend fun assertSeededRowsLanded(repo: TaskRepository) {
        val stored = repo.observeByFilter(TaskFilter.All).first().associateBy { it.id.value }
        assertNotNull(
            stored.getValue("finished").completedAt,
            "the finished row was seeded with a completion time and must have kept it",
        )
        assertTrue(
            stored.getValue("someday").someday,
            "the deferred row was seeded as deferred and must have kept the someday flag",
        )
        assertNull(
            stored.getValue("undated").completedAt,
            "the undated row was seeded open and must not have gained a completion time",
        )
    }

    // ─── Creation ───────────────────────────────────────────────────────────────

    @Test
    fun `create emits the task through observeAll`() =
        runTest {
            val repo = newRepository(alice)
            repo.create(task("t1"))
            advanceUntilIdle()
            assertTrue(repo.observeAll().first().any { it.id.value == "t1" })
        }

    /**
     * The count the Archive screen labels its bulk action with.
     *
     * It has to be the set the write would move: completed and live. An open task is
     * not eligible, and an archived one is already where the write would put it. The
     * real implementation answers with a `COUNT(*)`; the fake counts the stored rows.
     * Both are held to the same answer here.
     */
    @Test
    fun `the archivable count is the completed live tasks`() =
        runTest {
            val repo = newRepository(alice)
            val at = Instant.fromEpochMilliseconds(1_000)
            repo.create(task("completed").copy(completedAt = at)).getOrThrow()
            repo.create(task("active")).getOrThrow()
            repo.create(task("archived").copy(completedAt = at, archivedAt = at)).getOrThrow()
            advanceUntilIdle()

            assertEquals(
                1,
                repo.observeArchivableCount().first(),
                "only the completed live task is archivable",
            )
        }

    @Test
    fun `create returns the created task`() =
        runTest {
            val repo = newRepository(alice)
            val result = repo.create(task("t1", title = "Buy milk"))
            assertTrue(result.isSuccess)
            assertEquals("Buy milk", result.getOrNull()?.title)
        }

    /**
     * The follow-up edges a task was created with are written with the row.
     *
     * One transaction is the point: a create that reports success has the link
     * the caller asked for, and there is no window in which the task exists
     * without it. The read goes through `observeByFilter`, which loads the
     * edges the way the detail screen does — `get()` deliberately does not.
     *
     * The relation is `FOLLOWS_UP` and not `BLOCKS` for the caller that names a
     * parent: a blocking edge would refuse to close the child until the parent
     * is closed.
     */
    @Test
    fun `create persists the follow-up edges the task was created with`() =
        runTest {
            val repo = newRepository(alice)
            repo.create(task("parent")).getOrThrow()
            repo
                .create(task("child").copy(followsUp = setOf(TaskId("parent"))))
                .getOrThrow()
            advanceUntilIdle()

            val child =
                repo
                    .observeByFilter(TaskFilter.All)
                    .first()
                    .single { it.id.value == "child" }
            assertEquals(setOf(TaskId("parent")), child.followsUp)
            assertTrue(child.blockedBy.isEmpty(), "a follow-up link must not become a blocker")
        }

    /**
     * A write keeps the timestamps the caller gave it.
     *
     * The seed defines a fixture's timestamps: a task stamped in the past is what
     * the stagnant health bucket is defined by. Writing the outgoing links used to
     * re-stamp `updated_at` with the wall clock on every write, so a seeded
     * "stagnant" task was fresh the moment the seed returned, and the flow that
     * asserted on it met an empty bucket instead of a fixture.
     */
    @Test
    fun `create and update keep the timestamps the caller gave`() =
        runTest {
            val repo = newRepository(alice)
            val seeded = Instant.fromEpochMilliseconds(1_767_225_600_000)
            val edited = Instant.fromEpochMilliseconds(1_700_000_000_000)

            val created =
                repo
                    .create(task("t1").copy(createdAt = seeded, updatedAt = seeded))
                    .getOrThrow()
            val afterCreate =
                repo.observeByFilter(TaskFilter.All).first().single { it.id == created.id }
            assertEquals(seeded, afterCreate.createdAt)
            assertEquals(seeded, afterCreate.updatedAt)

            repo.update(afterCreate.copy(title = "changed", updatedAt = edited)).getOrThrow()
            val afterUpdate =
                repo.observeByFilter(TaskFilter.All).first().single { it.id == created.id }
            assertEquals("changed", afterUpdate.title)
            assertEquals(edited, afterUpdate.updatedAt)
        }

    // ─── What a filter selects ──────────────────────────────────────────────────

    /**
     * Pins the set `observeByFilter(NotDeferred)` returns, because the name is a claim
     * about that query and the AI tool's `active_not_deferred` selection rests on the
     * same rule. The pomodoro picker does *not* read this filter — it reads `All`, whose
     * set is pinned by the test below — so narrowing this read cannot silently empty the
     * picker.
     *
     * The claim: every live task that is not deferred. Undated in, dated in, finished
     * in — completing a task marks it and only archiving takes it away — deferred out,
     * trashed out. If the read ever falls back to `watchActive`, or the query loses its
     * `someday` condition, this fails rather than the filter quietly answering a
     * different question than its name.
     *
     * ## Where the answer comes from
     *
     * The two implementations answer this question in different ways, and both are held
     * to the same set. The in-memory fake filters the rows in memory through the
     * domain's predicate (`TaskDomain.matchesFilter`), and the Room implementation
     * answers from the SQL of `watchNotDeferred` (`archived_at IS NULL AND someday = 0`).
     * The SQL is therefore exercised by the Room half of this suite, and the two halves
     * answering the same set is what keeps the name, the query and the domain rule from
     * drifting apart.
     */
    @Test
    fun `observeByFilter NotDeferred returns the live tasks that are not deferred`() =
        runTest {
            val repo = newRepository(alice)
            val finishedAt =
                kotlin.time.Clock.System
                    .now()
            repo.create(task("undated"))
            repo.create(task("dated").copy(dueDate = LocalDate(2026, 10, 5)))
            repo.create(task("finished").copy(completedAt = finishedAt))
            repo.create(task("someday").copy(someday = true))
            repo.create(task("trashed"))
            advanceUntilIdle()
            repo.softDelete(TaskId("trashed"))
            advanceUntilIdle()

            assertSeededRowsLanded(repo)

            val selected =
                repo
                    .observeByFilter(TaskFilter.NotDeferred)
                    .first()
                    .map { it.id.value }
                    .toSet()

            assertEquals(
                setOf("undated", "dated", "finished"),
                selected,
                "NotDeferred is every live task that is not deferred — dated or undated, finished or not",
            )
        }

    /**
     * Pins the set `observeByFilter(All)` returns, so the two names cannot collapse
     * back into one question: `All` is everything not in the trash, which is what its
     * read (`watchActive`) does, and it is the deferred tasks that tell it apart from
     * `NotDeferred`.
     *
     * The SQL is exercised by the Room half of this suite and the domain's predicate by
     * the in-memory half; both are held to the same set, so the two answers cannot
     * drift apart.
     */
    @Test
    fun `observeByFilter All returns every live task, the deferred ones included`() =
        runTest {
            val repo = newRepository(alice)
            val finishedAt =
                kotlin.time.Clock.System
                    .now()
            repo.create(task("undated"))
            repo.create(task("dated").copy(dueDate = LocalDate(2026, 10, 5)))
            repo.create(task("finished").copy(completedAt = finishedAt))
            repo.create(task("someday").copy(someday = true))
            repo.create(task("trashed"))
            advanceUntilIdle()
            repo.softDelete(TaskId("trashed"))
            advanceUntilIdle()

            assertSeededRowsLanded(repo)

            val selected =
                repo
                    .observeByFilter(TaskFilter.All)
                    .first()
                    .map { it.id.value }
                    .toSet()

            assertEquals(
                setOf("undated", "dated", "finished", "someday"),
                selected,
                "All is everything not in the trash — the deferred tasks included",
            )
        }

    // ─── Targeted relation reads ──────────────────────────────────────────────

    /**
     * The task-detail guard asks about one task's prerequisites, and the answer
     * has to be the one the write would enforce.
     *
     * A write refuses while a **blocking** edge points at an open task. The read
     * says the same thing, so the confirmation names the same tasks the refusal
     * was about — and, because this is a targeted read rather than a scan of the
     * whole list, it also has to survive a profile with rows it never materialises.
     */
    @Test
    fun `openBlockersOf names the open blocking prerequisites of one task`() =
        runTest {
            val repo = newRepository(alice)
            repo.create(task("t1")).getOrThrow()
            repo.create(task("open")).getOrThrow()
            repo.create(task("followed")).getOrThrow()
            repo.create(task("done").copy(completedAt = Instant.fromEpochMilliseconds(1_000))).getOrThrow()
            advanceUntilIdle()

            repo.setDependency(TaskId("t1"), TaskId("open"), DependencyVerb.BLOCKS, enabled = true).getOrThrow()
            repo.setDependency(TaskId("t1"), TaskId("done"), DependencyVerb.BLOCKS, enabled = true).getOrThrow()
            repo.setDependency(TaskId("t1"), TaskId("followed"), DependencyVerb.FOLLOWS_UP, enabled = true).getOrThrow()
            advanceUntilIdle()

            assertEquals(
                listOf("open"),
                repo.openBlockersOf(TaskId("t1")).map { it.id.value },
                "only the edges that block and are still open are in the way",
            )
        }

    /**
     * The read is scoped, like every other read: another profile's edges are not
     * this task's business, and their titles never reach the confirmation.
     */
    @Test
    fun `openBlockersOf stays inside the profile that owns the task`() =
        runTest {
            // The edge belongs to alice; the task it points at belongs to bob. A
            // sync can carry exactly that shape in, and bob's row is not a reason
            // to refuse alice's close — nor a title alice's confirmation may show.
            val repo = newRepository(alice)
            repo.create(task("t1")).getOrThrow()
            advanceUntilIdle()
            val otherProfileRepoTarget = newRepository(bob)
            otherProfileRepoTarget.create(task("bob-dep", uid = bob)).getOrThrow()
            advanceUntilIdle()

            repo.setDependency(TaskId("t1"), TaskId("bob-dep"), DependencyVerb.BLOCKS, enabled = true).getOrThrow()
            advanceUntilIdle()

            assertTrue(
                repo.openBlockersOf(TaskId("t1")).isEmpty(),
                "an edge into another profile's row is not a reason to refuse this close",
            )
        }

    // ─── Subtasks ─────────────────────────────────────────────────────────────

    @Test
    fun `observeSubtasks returns direct children ordered by sortOrder then createdAt`() =
        runTest {
            val repo = newRepository(alice)
            repo.create(task("parent")).getOrThrow()
            val t1 = Instant.fromEpochMilliseconds(1_000)
            val t2 = Instant.fromEpochMilliseconds(2_000)
            val t3 = Instant.fromEpochMilliseconds(3_000)
            repo
                .create(
                    task("c1").copy(
                        parentTaskId = TaskId("parent"),
                        sortOrder = 2,
                        createdAt = t1,
                        updatedAt = t1,
                    ),
                ).getOrThrow()
            repo
                .create(
                    task("c2").copy(
                        parentTaskId = TaskId("parent"),
                        sortOrder = 1,
                        createdAt = t2,
                        updatedAt = t2,
                    ),
                ).getOrThrow()
            repo
                .create(
                    task("c3").copy(
                        parentTaskId = TaskId("parent"),
                        sortOrder = 1,
                        createdAt = t3,
                        updatedAt = t3,
                    ),
                ).getOrThrow()
            repo
                .create(
                    task("other-parent").copy(
                        parentTaskId = TaskId("p2"),
                        sortOrder = 0,
                        createdAt = t1,
                        updatedAt = t1,
                    ),
                ).getOrThrow()
            advanceUntilIdle()

            val subtasks = repo.observeSubtasks(TaskId("parent")).first()
            assertEquals(listOf("c2", "c3", "c1"), subtasks.map { it.id.value })
        }

    @Test
    fun `reorderSubtasks renumbers the full visible subtask order`() =
        runTest {
            val repo = newRepository(alice)
            repo.create(task("parent")).getOrThrow()
            repo.create(task("c1").copy(parentTaskId = TaskId("parent"), sortOrder = 0)).getOrThrow()
            repo.create(task("c2").copy(parentTaskId = TaskId("parent"), sortOrder = 1)).getOrThrow()
            repo.create(task("c3").copy(parentTaskId = TaskId("parent"), sortOrder = 2)).getOrThrow()
            advanceUntilIdle()

            repo.reorderSubtasks(TaskId("parent"), listOf(TaskId("c3"), TaskId("c1"), TaskId("c2"))).getOrThrow()
            advanceUntilIdle()

            assertEquals(
                listOf("c3", "c1", "c2"),
                repo.observeSubtasks(TaskId("parent")).first().map { it.id.value },
            )
            assertEquals(
                listOf(0, 1, 2),
                repo.observeSubtasks(TaskId("parent")).first().map { it.sortOrder },
            )
        }

    @Test
    fun `reorderSubtasks rejects a stale incomplete id list`() =
        runTest {
            val repo = newRepository(alice)
            repo.create(task("parent")).getOrThrow()
            repo.create(task("c1").copy(parentTaskId = TaskId("parent"), sortOrder = 0)).getOrThrow()
            repo.create(task("c2").copy(parentTaskId = TaskId("parent"), sortOrder = 1)).getOrThrow()
            repo.create(task("c3").copy(parentTaskId = TaskId("parent"), sortOrder = 2)).getOrThrow()
            advanceUntilIdle()

            val result = repo.reorderSubtasks(TaskId("parent"), listOf(TaskId("c2"), TaskId("c1")))
            advanceUntilIdle()

            assertTrue(result.isFailure)
            assertEquals(
                listOf("c1", "c2", "c3"),
                repo.observeSubtasks(TaskId("parent")).first().map { it.id.value },
            )
        }

    // ─── Series ───────────────────────────────────────────────────────────────

    @Test
    fun `createSeries writes every member and they share one series id`() =
        runTest {
            val repo = newRepository(alice)
            val seriesId = TaskSeriesId("series-1")
            val members =
                listOf(
                    task("s1", title = "Pay the rent").copy(seriesId = seriesId, dueDate = LocalDate(2026, 10, 5)),
                    task("s2", title = "Pay the rent").copy(seriesId = seriesId, dueDate = LocalDate(2026, 10, 12)),
                    task("s3", title = "Pay the rent").copy(seriesId = seriesId, dueDate = LocalDate(2026, 10, 19)),
                )

            val result = repo.createSeries(members)
            assertTrue(result.isSuccess)
            advanceUntilIdle()

            val stored = repo.observeSeries(seriesId).first()
            assertEquals(3, stored.size, "every member of the series is written")
            assertTrue(stored.all { it.seriesId == seriesId })
        }

    @Test
    fun `createSeries writes a task that stands alone`() =
        runTest {
            val repo = newRepository(alice)
            // The draft of a single date is written through the same call: it is a
            // batch of one row with no series id. A write path that insists on a
            // series id refuses the ordinary task, and the task never reaches the
            // screen.
            val solo = task("t1", title = "Buy milk")

            val result = repo.createSeries(listOf(solo))

            assertTrue(result.isSuccess, "a task that stands alone is written: ${result.exceptionOrNull()}")
            advanceUntilIdle()
            assertTrue(repo.observeAll().first().any { it.id.value == "t1" })
        }

    @Test
    fun `updateAll writes every member`() =
        runTest {
            val repo = newRepository(alice)
            val seriesId = TaskSeriesId("series-2")
            val members =
                listOf(
                    task("u1").copy(seriesId = seriesId),
                    task("u2").copy(seriesId = seriesId),
                )
            repo.createSeries(members)
            advanceUntilIdle()

            val result = repo.updateAll(members.map { it.copy(title = "Changed") })
            assertTrue(result.isSuccess)
            advanceUntilIdle()

            val stored = repo.observeSeries(seriesId).first()
            assertEquals(2, stored.size)
            assertTrue(stored.all { it.title == "Changed" }, "the change reached every member")
        }

    @Test
    fun `updateAll refuses a member that does not exist`() =
        runTest {
            val repo = newRepository(alice)
            val seriesId = TaskSeriesId("series-3")
            val members =
                listOf(
                    task("v1").copy(seriesId = seriesId),
                    task("v2").copy(seriesId = seriesId),
                )
            repo.createSeries(members)
            advanceUntilIdle()

            val result = repo.updateAll(members.map { it.copy(title = "Changed") } + task("ghost"))
            assertTrue(result.isFailure, "an upsert onto a missing row would invent a member")
        }

    @Test
    fun `observeSeries is scoped to the current user`() =
        runTest {
            val aliceRepo = newRepository(alice)
            val bobRepo = newRepository(bob)
            val seriesId = TaskSeriesId("series-4")
            aliceRepo.createSeries(listOf(task("w1").copy(seriesId = seriesId)))
            advanceUntilIdle()

            assertEquals(0, bobRepo.observeSeries(seriesId).first().size, "another profile sees nothing")
        }

    @Test
    fun `updateWith refuses a transform that moves the row into another series`() =
        runTest {
            val repo = newRepository(alice)
            val seriesId = TaskSeriesId("series-5")
            val otherSeriesId = TaskSeriesId("series-6")
            repo.createSeries(
                listOf(
                    task("m1", title = "Pay the rent").copy(seriesId = seriesId),
                    task("m2", title = "Pay the rent").copy(seriesId = seriesId),
                ),
            )
            advanceUntilIdle()

            val result = repo.updateWith(TaskId("m1")) { row -> row.copy(seriesId = otherSeriesId) }

            assertTrue(result.isFailure, "a generic update may not move a row between series")
            advanceUntilIdle()
            val stored = repo.observeSeries(seriesId).first()
            assertEquals(2, stored.size, "the refused write left the series as it was")
            assertTrue(stored.all { it.seriesId == seriesId })
        }

    @Test
    fun `updateWith refuses a transform that leaves the series of the row`() =
        runTest {
            val repo = newRepository(alice)
            val seriesId = TaskSeriesId("series-6")
            repo.createSeries(
                listOf(
                    task("n1", title = "Pay the rent").copy(seriesId = seriesId),
                    task("n2", title = "Pay the rent").copy(seriesId = seriesId),
                ),
            )
            advanceUntilIdle()

            val result = repo.updateWith(TaskId("n1")) { row -> row.copy(seriesId = null) }

            assertTrue(result.isFailure, "a generic update may not take a row out of its series")
            advanceUntilIdle()
            val stored = repo.observeSeries(seriesId).first()
            assertEquals(2, stored.size, "the refused write left the series as it was")
            assertTrue(stored.all { it.seriesId == seriesId })
        }

    @Test
    fun `startRecurringSeries makes a standalone row the first member of a series`() =
        runTest {
            val repo = newRepository(alice)
            val seriesId = TaskSeriesId("series-7")
            repo.create(task("r1", title = "Water the plants"))
            advanceUntilIdle()

            val result =
                repo.startRecurringSeries(
                    taskId = TaskId("r1"),
                    seriesId = seriesId,
                    rule = RecurrenceSpec.Interval(RecurrenceSpec.RecurrenceBase.FROM_DUE, 1, DateTimeUnit.WEEK),
                )

            assertTrue(result.isSuccess, "a standalone row may become a series")
            advanceUntilIdle()
            val stored = repo.observeSeries(seriesId).first()
            assertEquals(1, stored.size, "the row is the first member of the new series")
            assertEquals(seriesId, stored.first().seriesId)
            assertNotNull(stored.first().recurrence, "the series carries the rule it repeats by")
        }

    @Test
    fun `startRecurringSeries refuses a row that already belongs to a series`() =
        runTest {
            val repo = newRepository(alice)
            val seriesId = TaskSeriesId("series-8")
            repo.createSeries(listOf(task("q1").copy(seriesId = seriesId)))
            advanceUntilIdle()

            val result =
                repo.startRecurringSeries(
                    taskId = TaskId("q1"),
                    seriesId = TaskSeriesId("series-9"),
                    rule = RecurrenceSpec.Interval(RecurrenceSpec.RecurrenceBase.FROM_DUE, 1, DateTimeUnit.WEEK),
                )

            assertTrue(result.isFailure, "a row in a series is not turned into a second one")
            advanceUntilIdle()
            assertEquals(1, repo.observeSeries(seriesId).first().size, "the first series kept its member")
        }

    // ─── User scoping ───────────────────────────────────────────────────────────

    @Test
    fun `observeAll returns only the current user's tasks`() =
        runTest {
            val aliceRepo = newRepository(alice)
            aliceRepo.create(task("t1", alice))
            aliceRepo.create(task("t2", bob)) // bob's task — must not appear
            advanceUntilIdle()
            val aliceTasks = aliceRepo.observeAll().first()
            assertTrue(aliceTasks.all { it.userId == alice }, "observeAll must be user-scoped")
            assertEquals(1, aliceTasks.size)
        }

    @Test
    fun `get returns null for another user's task`() =
        runTest {
            val aliceRepo = newRepository(alice)
            aliceRepo.create(task("t1", bob))
            advanceUntilIdle()
            // The task exists in the DB but belongs to bob — alice's user-scoped get returns null
            assertNull(aliceRepo.get(TaskId("t1")))
        }

    // ─── Update ─────────────────────────────────────────────────────────────────

    @Test
    fun `update on a non-existent task fails`() =
        runTest {
            val repo = newRepository(alice)
            val result = repo.update(task("nonexistent", alice))
            assertTrue(result.isFailure)
            assertIs<IllegalArgumentException>(result.exceptionOrNull())
        }

    @Test
    fun `update on another user's task fails`() =
        runTest {
            val aliceRepo = newRepository(alice)
            aliceRepo.create(task("t1", bob))
            advanceUntilIdle()
            val result = aliceRepo.update(task("t1", bob).copy(title = "hijacked"))
            assertTrue(result.isFailure, "update must fail for foreign task")
        }

    @Test
    fun `update changes the title`() =
        runTest {
            val repo = newRepository(alice)
            repo.create(task("t1"))
            advanceUntilIdle()
            repo.update(task("t1").copy(title = "Updated title"))
            advanceUntilIdle()
            val t1 = repo.observeAll().first().first { it.id.value == "t1" }
            assertEquals("Updated title", t1.title)
        }

    // ─── Soft delete ────────────────────────────────────────────────────────────

    @Test
    fun `delete is soft — the row survives in observeByFilter Trash`() =
        runTest {
            val repo = newRepository(alice)
            repo.create(task("t1"))
            advanceUntilIdle()
            repo.delete(TaskId("t1"))
            advanceUntilIdle()
            // Soft-delete sets archivedAt; the row survives in the database and appears in Trash
            assertTrue(repo.observeByFilter(TaskFilter.Trash).first().any { it.id.value == "t1" })
        }

    // ─── Complete ───────────────────────────────────────────────────────────────

    @Test
    fun `complete stamps completed_at`() =
        runTest {
            val repo = newRepository(alice)
            repo.create(task("t1"))
            advanceUntilIdle()
            repo.complete(TaskId("t1")).getOrThrow()
            advanceUntilIdle()
            val t1 = repo.observeAll().first().first { it.id.value == "t1" }
            assertNotNull(t1.completedAt)
        }

    @Test
    fun `complete then reopen clears completed_at`() =
        runTest {
            val repo = newRepository(alice)
            repo.create(task("t1"))
            advanceUntilIdle()
            repo.complete(TaskId("t1")).getOrThrow()
            advanceUntilIdle()
            repo.reopen(TaskId("t1")).getOrThrow()
            advanceUntilIdle()
            val t1 = repo.observeAll().first().first { it.id.value == "t1" }
            assertNull(t1.completedAt)
        }

    // ─── Filter ────────────────────────────────────────────────────────────────

    @Test
    fun `observeByFilter All returns all non-archived tasks`() =
        runTest {
            val repo = newRepository(alice)
            repo.create(task("t1"))
            repo.create(task("t2"))
            advanceUntilIdle()
            val tasks = repo.observeByFilter(TaskFilter.All).first()
            assertEquals(2, tasks.size)
        }

    /**
     * Regression: tasks with `dueDate = null` must be returned by `observeByFilter(All)`,
     * alongside dated tasks. Before the fix in [ProfileAwareCurrentUser] the seeded
     * `_scopedUserId` was `MutableStateFlow(UserId.anonymous)` (not yet set from the
     * auth context), causing repository queries to return no results for the real user.
     */
    @Test
    fun `observeByFilter All returns an undated task alongside dated ones`() =
        runTest {
            val repo = newRepository(alice)
            repo.create(task("dated-1").copy(dueDate = LocalDate(2026, 1, 1)))
            repo.create(task("undated-1")) // dueDate = null
            advanceUntilIdle()
            val tasks = repo.observeByFilter(TaskFilter.All).first()
            assertEquals(2, tasks.size)
            assertEquals(
                "undated-1",
                tasks.first { it.id.value == "undated-1" }.id.value,
            )
            assertEquals(
                null,
                tasks.first { it.id.value == "undated-1" }.dueDate,
            )
        }

    // ─── Exists ────────────────────────────────────────────────────────────────

    @Test
    fun `exists returns false for unknown id`() =
        runTest {
            val repo = newRepository(alice)
            assertFalse(repo.exists(TaskId("unknown")))
        }

    @Test
    fun `exists returns true for a created task`() =
        runTest {
            val repo = newRepository(alice)
            repo.create(task("t1"))
            advanceUntilIdle()
            assertTrue(repo.exists(TaskId("t1")))
        }
}

// ─── Fake implementation ────────────────────────────────────────────────────────

/**
 * Runs the full [TaskRepositoryContractTest] suite against [FakeTaskRepository].
 *
 * Fast (~100 ms): no SQLite, no I/O.
 */
@Epic("Tasks")
@Feature("Tasks")
class FakeTaskRepositoryContractTest : TaskRepositoryContractTest() {
    override suspend fun newRepository(userId: UserId): TaskRepository {
        val auth = FakeAuthRepository(Session.Anonymous(userId))
        val currentUser = FakeProfileAwareCurrentUser(auth)
        return FakeTaskRepository(explicitCurrentUser = currentUser)
    }
}

// ─── Room implementation ────────────────────────────────────────────────────────

/**
 * Runs the full [TaskRepositoryContractTest] suite against a real [TaskRepositoryImpl]
 * backed by a `BundledSQLiteDriver` on a throwaway file.
 *
 * Slow (~2-3 s): spins up Room, creates schema, runs SQL.
 * Run explicitly with `./gradlew :shared:jvmTest -Ptest.tags=slow`, or in CI where
 * `-Ptest.tags=fast,slow` includes it.
 */
@Tag("slow")
class RoomTaskRepositoryContractTest : TaskRepositoryContractTest() {
    // One database per test class, shared across all test methods — same shape as the
    // sibling Room tests (JvmDatabaseSeamTest, DesktopRestartSmokeTest).
    //
    // The database comes from the fixture, and it lives in memory: this class is
    // about the repository's behaviour, not about the file. The tests that are
    // about the file — the migration ones, the restart one — ask the fixture for
    // a file-backed database instead.
    private val fixtureLazy = lazy { DatabaseTestFixture.inMemory() }
    private val fixture: DatabaseTestFixture by fixtureLazy

    private val dbLazy =
        lazy {
            fixture.database()
        }
    private val db: AppDatabase by dbLazy

    // A @AfterTest rather than deleteOnExit: the database holds a SQLite file
    // handle, so closing it is part of cleaning up, and deleteOnExit only runs
    // on a clean JVM shutdown — which is exactly what a forked test worker with
    // a crash is not. Checking the lazy delegates means a class whose body never
    // ran is not charged for creating a database just to close it.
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
