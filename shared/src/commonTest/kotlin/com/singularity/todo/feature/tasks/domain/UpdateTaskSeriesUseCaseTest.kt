package com.singularity.todo.feature.tasks.domain

import com.singularity.todo.core.database.UnitOfWork
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.tasks.domain.model.RecurrenceSpec
import com.singularity.todo.feature.tasks.domain.model.RecurrenceSpec.RecurrenceBase
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskSeriesId
import com.singularity.todo.feature.tasks.domain.usecase.MaterializeRecurringSeriesUseCase
import com.singularity.todo.feature.tasks.domain.usecase.UpdateTaskSeriesUseCase
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeTaskRepository
import com.singularity.todo.test.fakes.FakeUnitOfWork
import io.qameta.allure.Epic
import io.qameta.allure.Feature
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Tests for [UpdateTaskSeriesUseCase] — the write that changes a whole series.
 *
 * The use case is what makes "the same for all of them" real: it reads the
 * members that are in the database *now*, changes each of them and writes them
 * back. These tests pin the three things that can go wrong: a member that is
 * missed, a member that belongs to somebody else, and a series that is not
 * there at all.
 */
@Tag("fast")
@Epic("Tasks")
@Feature("Domain")
class UpdateTaskSeriesUseCaseTest {
    private val alice = UserId("alice")
    private val bob = UserId("bob")
    private val seriesId = TaskSeriesId("series-1")

    /** A fixed timestamp, so the fixtures do not depend on the wall clock. */
    private val fixedInstant: kotlin.time.Instant = kotlin.time.Instant.fromEpochMilliseconds(1_700_000_000_000)

    /** A repository whose current user is [user]. */
    private fun repoFor(user: UserId) =
        FakeTaskRepository(
            explicitCurrentUser = FakeProfileAwareCurrentUser(initialUserId = user),
        )

    /** One member of the series, on its own date. */
    private fun member(
        id: String,
        title: String = "Pay the rent",
        user: UserId = alice,
        dueDate: LocalDate = LocalDate(2026, 10, 5),
    ) = Task(
        id = TaskId(id),
        title = title,
        dueDate = dueDate,
        userId = user,
        seriesId = seriesId,
        createdAt = fixedInstant,
        updatedAt = fixedInstant,
    )

    // ─── The change reaches every member ──────────────────────────────────

    @Test
    fun `a change reaches every member of the series`() =
        runTest {
            val repo = repoFor(alice)
            repo.seed(
                member("s1", dueDate = LocalDate(2026, 10, 5)),
                member("s2", dueDate = LocalDate(2026, 10, 12)),
                member("s3", dueDate = LocalDate(2026, 10, 19)),
            )
            val useCase = UpdateTaskSeriesUseCase(repo, clock = FakeClock(fixedInstant))

            val result =
                useCase.updateTaskOrSeries(TaskId("s1"), spreadToSeries = true) {
                    it.copy(title = "Pay the rent in full")
                }
            advanceUntilIdle()

            assertTrue(result.isSuccess, "the write of a live series succeeds")
            assertEquals(3, result.getOrNull()?.size, "every member is written back")

            val stored = repo.observeSeries(seriesId).first()
            assertEquals(3, stored.size)
            assertTrue(
                stored.all { it.title == "Pay the rent in full" },
                "a series whose rows carry three titles says three things about one job",
            )
        }

    @Test
    fun `a change to one member does not touch the others' dates`() =
        runTest {
            val repo = repoFor(alice)
            repo.seed(
                member("s1", dueDate = LocalDate(2026, 10, 5)),
                member("s2", dueDate = LocalDate(2026, 10, 12)),
            )
            val useCase = UpdateTaskSeriesUseCase(repo, clock = FakeClock(fixedInstant))

            useCase.updateTaskOrSeries(TaskId("s1"), spreadToSeries = true) { it.copy(title = "Changed") }
            advanceUntilIdle()

            val dates =
                repo.tasks.value.values
                    .associate { it.id.value to it.dueDate }
            assertEquals(LocalDate(2026, 10, 5), dates["s1"])
            assertEquals(LocalDate(2026, 10, 12), dates["s2"], "the dates of the occurrences are their own")
        }

    // ─── Another user's member is not touched ─────────────────────────────

    @Test
    fun `a member that belongs to another user is left alone`() =
        runTest {
            val repo = repoFor(alice)
            repo.seed(
                member("s1"),
                member("s2"),
                member("b1", title = "Bob's rent", user = bob),
            )
            val useCase = UpdateTaskSeriesUseCase(repo, clock = FakeClock(fixedInstant))

            useCase.updateTaskOrSeries(TaskId("s1"), spreadToSeries = true) { it.copy(title = "Changed") }
            advanceUntilIdle()

            assertEquals(
                "Bob's rent",
                repo.tasks.value[TaskId("b1").value]?.title,
                "another profile's row is not this profile's to change",
            )
        }

    // ─── A series that is not there ───────────────────────────────────────

    @Test
    fun `a series with no members is a failure`() =
        runTest {
            val repo = repoFor(alice)
            val useCase = UpdateTaskSeriesUseCase(repo, clock = FakeClock(fixedInstant))

            val result = useCase.updateTaskOrSeries(TaskId("missing"), spreadToSeries = true) { it }

            assertTrue(result.isFailure, "a series that is gone cannot be changed")
        }

    // ─── Only a changed rule re-plans a recurring series ──────────────────────

    private val weekly = RecurrenceSpec.Interval(RecurrenceBase.FROM_DUE, 1, DateTimeUnit.WEEK)

    private fun recurring(member: Task) = member.copy(recurrence = weekly)

    private fun materialize(repo: FakeTaskRepository) =
        MaterializeRecurringSeriesUseCase(repo, FakeUnitOfWork(), FakeClock(fixedInstant))

    @Test
    fun `renaming a recurring series leaves its occurrence dates alone`() =
        runTest {
            // The dates deliberately do not line up with the rule's window. A re-plan
            // would move the open rows onto 10-12 and 10-19; a rename must not.
            val repo = repoFor(alice)
            repo.seed(
                recurring(member("s1", dueDate = LocalDate(2026, 10, 5))),
                recurring(member("s2", dueDate = LocalDate(2026, 10, 6))),
                recurring(member("s3", dueDate = LocalDate(2026, 10, 20))),
            )
            val useCase = UpdateTaskSeriesUseCase(repo, materialize(repo), FakeClock(fixedInstant))

            useCase.updateTaskOrSeries(TaskId("s1"), spreadToSeries = true) { it.copy(title = "Pay the rent in full") }
            advanceUntilIdle()

            val dates =
                repo.tasks.value.values
                    .associate { it.id.value to it.dueDate }
            assertEquals(LocalDate(2026, 10, 6), dates["s2"], "a rename is not a re-plan")
            assertEquals(LocalDate(2026, 10, 20), dates["s3"], "and it does not detach a row for no reason")
            assertTrue(
                repo.tasks.value.values
                    .all { it.title == "Pay the rent in full" },
                "the rename still reaches every member",
            )
        }

    @Test
    fun `a drifted series is re-planned even when the first member already carries the rule`() =
        runTest {
            // A pull or a backup can leave the members disagreeing about the rule. The
            // old comparison read only the first member and would skip the re-plan;
            // the series would stay drifted and the dates would never be reconciled.
            val repo = repoFor(alice)
            val monthly = RecurrenceSpec.Monthly(RecurrenceBase.FROM_DUE, 5)
            repo.seed(
                recurring(member("s1", dueDate = LocalDate(2026, 10, 5))),
                member("s2", dueDate = LocalDate(2026, 10, 6)).copy(recurrence = monthly),
            )
            val useCase = UpdateTaskSeriesUseCase(repo, materialize(repo), FakeClock(fixedInstant))

            useCase.updateTaskOrSeries(TaskId("s1"), spreadToSeries = true) { it.copy(title = "Renamed") }
            advanceUntilIdle()

            val s2 =
                repo.tasks.value.values
                    .first { it.id.value == "s2" }
            assertEquals(
                LocalDate(2026, 10, 12),
                s2.dueDate,
                "the drifted member is moved onto the series' window, not left where it was",
            )
        }

    @Test
    fun `changing the rule re-derives the future and leaves history closed`() =
        runTest {
            val repo = repoFor(alice)
            repo.seed(
                recurring(member("s1", dueDate = LocalDate(2026, 10, 5))),
                recurring(member("s2", dueDate = LocalDate(2026, 10, 12))),
                recurring(member("s3", dueDate = LocalDate(2026, 10, 19)))
                    .copy(completedAt = fixedInstant),
            )
            val monthly =
                com.singularity.todo.feature.tasks.domain.model.RecurrenceSpec.Monthly(
                    com.singularity.todo.feature.tasks.domain.model.RecurrenceSpec.RecurrenceBase.FROM_DUE,
                    5,
                )
            val useCase = UpdateTaskSeriesUseCase(repo, materialize(repo), FakeClock(fixedInstant))

            useCase.updateTaskOrSeries(TaskId("s1"), spreadToSeries = true) { it.copy(recurrence = monthly) }
            advanceUntilIdle()

            val stored =
                repo.tasks.value.values
                    .associateBy { it.id.value }
            assertEquals(LocalDate(2026, 11, 5), stored.getValue("s2").dueDate, "the open future follows the new rule")
            assertEquals(
                LocalDate(2026, 10, 19),
                stored.getValue("s3").dueDate,
                "a closed occurrence keeps its date",
            )
            assertEquals(
                fixedInstant,
                stored.getValue("s3").completedAt,
                "and it stays closed — history is not re-derived",
            )
        }

    // ─── A failed re-plan takes the rule write with it ──────────────────────

    @Test
    fun `a failed re-plan leaves the rule unchanged`() =
        runTest {
            // The re-plan runs inside the write that carries the rule. When it
            // fails, the rule must not be left behind on its own: a series that
            // carries the new rule and the window of the old one says two things
            // about one job, and both writes would report success.
            val repo = repoFor(alice)
            repo.seed(
                recurring(member("s1", dueDate = LocalDate(2026, 10, 5))),
                recurring(member("s2", dueDate = LocalDate(2026, 10, 12))),
            )
            val monthly = RecurrenceSpec.Monthly(RecurrenceBase.FROM_DUE, 5)
            val useCase =
                UpdateTaskSeriesUseCase(
                    repo,
                    MaterializeRecurringSeriesUseCase(repo, FailingUnitOfWork(), FakeClock(fixedInstant)),
                    FakeClock(fixedInstant),
                )

            val result =
                useCase.updateTaskOrSeries(TaskId("s1"), spreadToSeries = true) { it.copy(recurrence = monthly) }
            advanceUntilIdle()

            assertTrue(result.isFailure, "the re-plan failed, so the write failed")
            assertTrue(
                result.exceptionOrNull()?.message?.contains("commit of the plan") == true,
                "the failure is the materialisation's own, not the write's",
            )
            val stored = repo.observeSeries(seriesId).first()
            assertEquals(2, stored.size, "the failed re-plan left no occurrence behind")
            assertTrue(
                stored.all { it.recurrence == weekly },
                "the rule write is rolled back with the re-plan that failed",
            )
        }
}

/**
 * A unit of work whose write fails at the end — the plan's rows are written and
 * the commit fails, the way a disk that fills up fails after the write.
 *
 * The failure comes after the block rather than before it, so the plan really
 * is written and really is rolled back: a write that refuses before it starts
 * would prove nothing about the rollback.
 */
private class FailingUnitOfWork : UnitOfWork {
    override suspend fun <R> write(block: suspend () -> R): R {
        block()
        throw IllegalStateException("The commit of the plan fails")
    }

    override suspend fun <R> writeWithAfterCommit(block: suspend ((suspend () -> Unit) -> Unit) -> R): R {
        // The commit never happens here, so the work that waits for it never runs:
        // the registrar is a no-op.
        block { _ -> }
        throw IllegalStateException("The commit of the plan fails")
    }
}
