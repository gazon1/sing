package com.singularity.todo.feature.tasks.domain.logic

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskSeriesId
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeTaskRepository
import io.qameta.allure.Epic
import io.qameta.allure.Feature
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

/**
 * Tests for [TaskSeriesDecisions] — the rules a decision about a series may not break.
 *
 * The repository owns the transaction and the caller owns the rule, so the rule's
 * answer has to be bound: a decision that names rows nobody asked about writes
 * something else and reports success. These tests pin the bound.
 */
@Tag("fast")
@Epic("Tasks")
@Feature("Domain")
class TaskSeriesDecisionsTest {
    private val alice = UserId("alice")
    private val seriesId = TaskSeriesId("series-1")
    private val otherSeriesId = TaskSeriesId("series-2")
    private val fixedInstant = kotlin.time.Instant.fromEpochMilliseconds(1_700_000_000_000)

    private fun task(
        id: String,
        series: TaskSeriesId? = seriesId,
        dueDate: LocalDate = LocalDate(2026, 10, 5),
        title: String = "Pay the rent",
        updatedAt: kotlin.time.Instant = fixedInstant,
    ) = Task(
        id = TaskId(id),
        title = title,
        dueDate = dueDate,
        seriesId = series,
        userId = alice,
        createdAt = fixedInstant,
        updatedAt = updatedAt,
    )

    // ─── The detach ───────────────────────────────────────────────────────────

    @Test
    fun `a detach decision that reaches outside the series is refused`() {
        val addressed = task("s1")
        val members = listOf(addressed, task("s2"))

        assertFailsWith<IllegalArgumentException> {
            TaskSeriesDecisions.requireDetachDecision(
                task = addressed,
                members = members,
                rows = listOf(addressed.copy(seriesId = null), task("outsider", series = null)),
            )
        }
    }

    @Test
    fun `a detach decision that writes a row twice is refused`() {
        val addressed = task("s1")

        assertFailsWith<IllegalArgumentException> {
            TaskSeriesDecisions.requireDetachDecision(
                task = addressed,
                members = listOf(addressed),
                rows = listOf(addressed.copy(seriesId = null), addressed.copy(seriesId = null)),
            )
        }
    }

    @Test
    fun `a detach decision for a task that stands alone may not write rows`() {
        val lonely = task("lonely", series = null)

        assertFailsWith<IllegalArgumentException> {
            TaskSeriesDecisions.requireDetachDecision(
                task = lonely,
                members = emptyList(),
                rows = listOf(lonely.copy(seriesId = null)),
            )
        }
    }

    @Test
    fun `a detach decision that leaves the addressed row out is refused`() {
        val addressed = task("s1")

        assertFailsWith<IllegalArgumentException> {
            TaskSeriesDecisions.requireDetachDecision(
                task = addressed,
                members = listOf(addressed, task("s2")),
                rows = listOf(task("s2").copy(seriesId = null)),
            )
        }
    }

    @Test
    fun `a two-member detach that omits the remaining row is refused`() {
        val addressed = task("s1")
        val remaining = task("s2")

        assertFailsWith<IllegalArgumentException> {
            TaskSeriesDecisions.requireDetachDecision(
                task = addressed,
                members = listOf(addressed, remaining),
                rows = listOf(addressed.copy(seriesId = null)),
            )
        }
    }

    @Test
    fun `a two-member detach that omits the remaining recurring row is refused`() {
        val recurring =
            com.singularity.todo.feature.tasks.domain.model.RecurrenceSpec.Interval(
                com.singularity.todo.feature.tasks.domain.model.RecurrenceSpec.RecurrenceBase.FROM_DUE,
                1,
                kotlinx.datetime.DateTimeUnit.WEEK,
            )
        val addressed = task("s1").copy(recurrence = recurring)
        val remaining = task("s2").copy(recurrence = recurring)

        assertFailsWith<IllegalArgumentException> {
            TaskSeriesDecisions.requireDetachDecision(
                task = addressed,
                members = listOf(addressed, remaining),
                rows = listOf(addressed.copy(seriesId = null, recurrence = null)),
            )
        }
    }

    @Test
    fun `a three-member detach that detaches every row is refused`() {
        val addressed = task("s1")
        val m2 = task("s2", dueDate = LocalDate(2026, 10, 12))
        val m3 = task("s3", dueDate = LocalDate(2026, 10, 19))

        assertFailsWith<IllegalArgumentException> {
            TaskSeriesDecisions.requireDetachDecision(
                task = addressed,
                members = listOf(addressed, m2, m3),
                rows =
                    listOf(
                        addressed.copy(seriesId = null),
                        m2.copy(seriesId = null),
                        m3.copy(seriesId = null),
                    ),
            )
        }
    }

    @Test
    fun `a three-member detach that detaches only the addressed row is accepted`() {
        val addressed = task("s1")
        val m2 = task("s2", dueDate = LocalDate(2026, 10, 12))
        val m3 = task("s3", dueDate = LocalDate(2026, 10, 19))

        TaskSeriesDecisions.requireDetachDecision(
            task = addressed,
            members = listOf(addressed, m2, m3),
            rows = listOf(addressed.copy(seriesId = null)),
        )
    }

    @Test
    fun `a detach decision that keeps a row in the series is refused`() {
        val addressed = task("s1")

        assertFailsWith<IllegalArgumentException> {
            TaskSeriesDecisions.requireDetachDecision(
                task = addressed,
                members = listOf(addressed, task("s2")),
                rows = listOf(addressed.copy(seriesId = null), task("s2")),
            )
        }
    }

    @Test
    fun `a detach decision that renames the row it writes is refused`() {
        val addressed = task("s1")
        val last = task("s2")

        assertFailsWith<IllegalArgumentException> {
            TaskSeriesDecisions.requireDetachDecision(
                task = addressed,
                members = listOf(addressed, last),
                rows = listOf(addressed.copy(seriesId = null, title = "Pay the water")),
            )
        }
    }

    @Test
    fun `a detach decision that leaves the series is accepted`() {
        val addressed = task("s1")
        val last = task("s2")

        TaskSeriesDecisions.requireDetachDecision(
            task = addressed,
            members = listOf(addressed, last),
            rows = listOf(addressed.copy(seriesId = null), last.copy(seriesId = null)),
        )
    }

    // ─── The merge ────────────────────────────────────────────────────────────

    @Test
    fun `a merge decision that drops a row is refused`() {
        val members = listOf(task("s1"))
        val others = listOf(task("s2", series = otherSeriesId))

        assertFailsWith<IllegalArgumentException> {
            TaskSeriesDecisions.requireMergeDecision(
                seriesId = seriesId,
                members = members,
                others = others,
                rows = members,
            )
        }
    }

    @Test
    fun `a merge decision that writes a row twice is refused`() {
        val members = listOf(task("s1"))
        val others = listOf(task("s2", series = otherSeriesId))

        assertFailsWith<IllegalArgumentException> {
            TaskSeriesDecisions.requireMergeDecision(
                seriesId = seriesId,
                members = members,
                others = others,
                rows = members + others.map { it.copy(seriesId = seriesId) } + members,
            )
        }
    }

    @Test
    fun `a merge decision that leaves a row in the other series is refused`() {
        val members = listOf(task("s1"))
        val others = listOf(task("s2", series = otherSeriesId))

        assertFailsWith<IllegalArgumentException> {
            TaskSeriesDecisions.requireMergeDecision(
                seriesId = seriesId,
                members = members,
                others = others,
                rows = members + others,
            )
        }
    }

    @Test
    fun `a merge decision that moves an occurrence to another date is refused`() {
        val members = listOf(task("s1"))
        val others = listOf(task("s2", series = otherSeriesId))

        assertFailsWith<IllegalArgumentException> {
            TaskSeriesDecisions.requireMergeDecision(
                seriesId = seriesId,
                members = members,
                others = others,
                rows = members + others.map { it.copy(seriesId = seriesId, dueDate = LocalDate(2026, 12, 24)) },
            )
        }
    }

    @Test
    fun `a merge decision that renames the work of the destination is refused`() {
        val members = listOf(task("s1"))
        val others = listOf(task("s2", series = otherSeriesId, dueDate = LocalDate(2026, 10, 12)))

        assertFailsWith<IllegalArgumentException> {
            TaskSeriesDecisions.requireMergeDecision(
                seriesId = seriesId,
                members = members,
                others = others,
                rows =
                    listOf(members.single().copy(title = "Pay the water")) +
                        others.map { it.copy(seriesId = seriesId) },
            )
        }
    }

    @Test
    fun `a merge decision that gives the joined rows another work is refused`() {
        val members = listOf(task("s1"))
        val others = listOf(task("s2", series = otherSeriesId).copy(title = "Pay the water"))

        assertFailsWith<IllegalArgumentException> {
            TaskSeriesDecisions.requireMergeDecision(
                seriesId = seriesId,
                members = members,
                others = others,
                rows = members + others.map { it.copy(seriesId = seriesId) },
            )
        }
    }

    @Test
    fun `a merge decision that joins the two series is accepted`() {
        val members = listOf(task("s1"))
        val others = listOf(task("s2", series = otherSeriesId, dueDate = LocalDate(2026, 10, 12)))

        TaskSeriesDecisions.requireMergeDecision(
            seriesId = seriesId,
            members = members,
            others = others,
            rows = members + others.map { it.copy(seriesId = seriesId) },
        )
    }

    @Test
    fun `a merge decision keeps the work of the destination's source row, not of its first row`() {
        // The destination disagrees with itself, and the row that says what the
        // work is — the latest `updatedAt` — is not the first one in the list. The
        // write path realigns the batch to that row (`TaskSeriesShape.sourceOf`),
        // so a validator that named `members.first()` would approve a decision the
        // write then contradicts: the merge reports success and renames the work.
        val stale = task("s1", title = "Old title")
        val source =
            task(
                id = "s2",
                title = "New title",
                updatedAt = fixedInstant.plus(1.hours),
            )
        val members = listOf(stale, source)
        val others = listOf(task("s3", series = otherSeriesId, title = "Some other work"))
        val expectedTitle = source.title

        TaskSeriesDecisions.requireMergeDecision(
            seriesId = seriesId,
            members = members,
            others = others,
            rows =
                (members + others.map { it.copy(seriesId = seriesId) })
                    .map { it.copy(title = expectedTitle) },
        )

        // The decision the old validator accepted — the destination kept as it stood —
        // is now refused, because the write would have overridden it.
        assertFailsWith<IllegalArgumentException> {
            TaskSeriesDecisions.requireMergeDecision(
                seriesId = seriesId,
                members = members,
                others = others,
                rows = members + others.map { it.copy(seriesId = seriesId, title = stale.title) },
            )
        }
    }

    // ─── The task-and-series decision ──────────────────────────────────────

    @Test
    fun `a decision that leaves the addressed row out is refused`() {
        val addressed = task("s1")

        assertFailsWith<IllegalArgumentException> {
            TaskSeriesDecisions.requireTaskOrSeriesDecision(
                task = addressed,
                members = listOf(addressed, task("s2")),
                rows = listOf(task("s2")),
            )
        }
    }

    @Test
    fun `a decision that writes a row twice is refused`() {
        val addressed = task("s1")

        assertFailsWith<IllegalArgumentException> {
            TaskSeriesDecisions.requireTaskOrSeriesDecision(
                task = addressed,
                members = listOf(addressed),
                rows = listOf(addressed, addressed.copy(title = "Again")),
            )
        }
    }

    @Test
    fun `a decision that reaches outside the series is refused`() {
        val addressed = task("s1")

        assertFailsWith<IllegalArgumentException> {
            TaskSeriesDecisions.requireTaskOrSeriesDecision(
                task = addressed,
                members = listOf(addressed, task("s2")),
                rows = listOf(addressed, task("outsider", series = null)),
            )
        }
    }

    @Test
    fun `a decision that changes the series of the addressed row is refused`() {
        val addressed = task("s1")

        assertFailsWith<IllegalArgumentException> {
            TaskSeriesDecisions.requireTaskOrSeriesDecision(
                task = addressed,
                members = listOf(addressed),
                rows = listOf(addressed.copy(seriesId = otherSeriesId)),
            )
        }
    }

    @Test
    fun `a decision that names the addressed row and stays inside the series is accepted`() {
        val addressed = task("s1")
        val other = task("s2")

        TaskSeriesDecisions.requireTaskOrSeriesDecision(
            task = addressed,
            members = listOf(addressed, other),
            rows = listOf(addressed.copy(title = "Pay the rent in full")),
        )
    }

    @Test
    fun `a series with no members is refused`() {
        assertFailsWith<IllegalArgumentException> {
            TaskSeriesDecisions.requireSeriesNotEmpty(seriesId, emptyList())
        }
    }

    @Test
    fun `a series with members is accepted`() {
        TaskSeriesDecisions.requireSeriesNotEmpty(seriesId, listOf(task("s1")))
    }

    // ─── The fake holds the same rules ────────────────────────────────────────

    @Test
    fun `the fake refuses a decision that reaches outside the series`() =
        runTest {
            val repo =
                FakeTaskRepository(
                    explicitCurrentUser = FakeProfileAwareCurrentUser(initialUserId = alice),
                )
            repo.seed(task("s1"), task("s2"), task("outsider", series = null))
            val outsider = repo.tasks.value[TaskId("outsider").value]!!

            val result =
                repo.detachFromSeries(TaskId("s1")) { row, _ ->
                    listOf(row.copy(seriesId = null), outsider)
                }
            advanceUntilIdle()

            assertTrue(
                result.isFailure,
                "the fake holds the decision to the same rules the production repository does",
            )
        }
}
