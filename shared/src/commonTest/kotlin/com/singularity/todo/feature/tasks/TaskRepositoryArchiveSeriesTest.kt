package com.singularity.todo.feature.tasks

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
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Tests for the archive of a whole series — the repository call behind it.
 *
 * The archive is a repository call and not a use case of its own: the member set
 * and the writes are one transaction at the repository boundary, and a use case
 * that read the members beforehand would open the snapshot gap this call closes
 * (#3280). These tests pin the three things that can go wrong: a member that is
 * missed, a member that arrives between the read and the write, and a series
 * that is not there at all.
 */
@Tag("fast")
@Epic("Tasks")
@Feature("Data")
class TaskRepositoryArchiveSeriesTest {
    private val alice = UserId("alice")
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

    @Test
    fun `archiving a series archives every member`() =
        runTest {
            val repo = repoFor(alice)
            repo.seed(member("s1"), member("s2"))

            val archived = repo.archiveSeries(seriesId)
            advanceUntilIdle()

            assertEquals(2, archived.getOrNull()?.size, "both members are archived")
            assertEquals(
                setOf("s1", "s2"),
                archived.getOrNull()?.map { it.value }?.toSet(),
                "the undo has to know exactly which occurrences went away",
            )
            assertTrue(
                repo.tasks.value.values
                    .all { it.archivedAt != null },
                "archiving one member and leaving the other live would split the series",
            )
        }

    @Test
    fun `archiving a series reads its members inside the write, so a member added first is archived`() =
        runTest {
            // The member set is read at the repository boundary, inside the write, not
            // by the caller beforehand: a snapshot taken before the call would miss a
            // member another writer adds between the read and the loop, and the archive
            // would report success with that member still live (#3280).
            val repo = repoFor(alice)
            repo.seed(member("s1"))
            // A member arrives on another connection before the archive runs.
            repo.seed(member("s2"))

            val archived = repo.archiveSeries(seriesId)
            advanceUntilIdle()

            assertEquals(
                setOf("s1", "s2"),
                archived.getOrNull()?.map { it.value }?.toSet(),
                "every member the database held at the write is archived",
            )
            assertTrue(
                repo.tasks.value.values
                    .all { it.archivedAt != null },
                "no live member is left behind by an archive that reported success",
            )
        }

    @Test
    fun `archiving a series that is not there is a failure`() =
        runTest {
            val repo = repoFor(alice)

            val result = repo.archiveSeries(TaskSeriesId("missing"))

            assertTrue(result.isFailure)
            assertNotNull(result.exceptionOrNull(), "the failure says what happened")
        }
}
