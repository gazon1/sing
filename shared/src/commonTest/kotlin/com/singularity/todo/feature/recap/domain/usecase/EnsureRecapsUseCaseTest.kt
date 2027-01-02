package com.singularity.todo.feature.recap.domain.usecase

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.platform.TimeZoneProvider
import com.singularity.todo.core.repository.CurrentUserContext
import com.singularity.todo.feature.recap.domain.model.CompletedTaskFact
import com.singularity.todo.feature.recap.domain.model.Recap
import com.singularity.todo.feature.recap.domain.model.RecapActivity
import com.singularity.todo.feature.recap.domain.model.RecapPeriod
import com.singularity.todo.feature.recap.domain.model.RecapWindow
import com.singularity.todo.feature.recap.domain.model.RecapWrite
import com.singularity.todo.feature.recap.domain.port.RecapActivitySource
import com.singularity.todo.feature.recap.domain.port.RecapRepository
import com.singularity.todo.test.fakes.FakeClock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.TimeZone
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * The catch-up: the recaps of the periods that have closed are written when the
 * user reads them.
 *
 * Three things have to hold at once, and each of them is a way the feature
 * could quietly be wrong: the running period is not written (a recap of a day
 * that has not happened yet is a record of the future), a period that already
 * has its recap is left alone (the recap of a closed period is a fact about
 * that period, and today's tasks do not belong to yesterday's record), and the
 * work is bounded (a device that was off for a month does not write a month of
 * recaps at once).
 */
@Tag("fast")
class EnsureRecapsUseCaseTest {
    private val clock = FakeClock(Instant.parse("2026-03-10T12:00:00Z"))
    private val zone = TimeZone.UTC
    private val repository = FakeRecapRepository()
    private val activity = FakeRecapActivitySource()
    private val currentUser = FakeEnsureRecapsUserContext()

    private fun useCase() =
        EnsureRecapsUseCase(
            generate =
                GenerateRecapUseCase(
                    activity = activity,
                    repository = repository,
                    clock = clock,
                    currentUser = currentUser,
                ),
            repository = repository,
            clock = clock,
            timeZone = FixedTimeZone(zone),
            currentUser = currentUser,
        )

    @Test
    fun `every closed period gets its recap`() =
        runTest {
            val written = useCase()(RecapPeriod.Day, limit = 3).getOrThrow()

            assertEquals(3, written, "three closed periods, three recaps")
            assertEquals(
                listOf("2026-03-09", "2026-03-08", "2026-03-07"),
                repository.saved.map { recap ->
                    recap.window.start
                        .toString()
                        .take(10)
                },
                "the newest closed period is written first",
            )
        }

    @Test
    fun `the running period is not written`() =
        runTest {
            useCase()(RecapPeriod.Day, limit = 3).getOrThrow()

            assertTrue(
                repository.saved.none { recap ->
                    recap.window.start
                        .toString()
                        .startsWith("2026-03-10")
                },
                "the period the user is living in has not closed",
            )
        }

    @Test
    fun `a period that already has a recap is left alone`() =
        runTest {
            useCase()(RecapPeriod.Day, limit = 1).getOrThrow()
            val first = repository.saved.single()

            val written = useCase()(RecapPeriod.Day, limit = 1).getOrThrow()

            assertEquals(0, written, "the period already had its recap")
            assertEquals(1, repository.saved.size, "a closed period is written once and not rewritten")
            assertEquals(first.id, repository.saved.single().id)
        }

    @Test
    fun `the work is bounded by the limit`() =
        runTest {
            val written = useCase()(RecapPeriod.Day, limit = 5).getOrThrow()

            assertEquals(5, written)
            assertEquals(5, repository.saved.size)
        }

    @Test
    fun `the catch-up of the days is bounded at a fortnight`() =
        runTest {
            val written = useCase()(RecapPeriod.Day).getOrThrow()

            assertEquals(
                14,
                written,
                "a device that was off for a month writes the last fortnight of days, not a month of them",
            )
        }

    @Test
    fun `the catch-up of the weeks is bounded at eight weeks`() =
        runTest {
            val written = useCase()(RecapPeriod.Week).getOrThrow()

            assertEquals(
                8,
                written,
                "a device that was off for a month writes the last eight weeks, not a month of them",
            )
        }

    @Test
    fun `the recaps of one period do not answer for another`() =
        runTest {
            useCase()(RecapPeriod.Day, limit = 2).getOrThrow()

            val written = useCase()(RecapPeriod.Week, limit = 2).getOrThrow()

            assertEquals(2, written, "the week's recaps are written even though the days were")
            assertTrue(
                repository.saved.any { it.period == RecapPeriod.Week },
                "the week is a period of its own, not a day of the week",
            )
        }
}

/** The recaps, in memory. */
private class FakeRecapRepository : RecapRepository {
    private val rows = MutableStateFlow<List<Recap>>(emptyList())

    /** The recaps that were written, in the order they were written. */
    val saved: MutableList<Recap> = mutableListOf()

    override fun watchRecaps(): Flow<List<Recap>> = rows

    override suspend fun find(
        period: RecapPeriod,
        window: RecapWindow,
    ): Recap? = rows.value.firstOrNull { it.period == period && it.window.start == window.start }

    override suspend fun save(recap: Recap): Result<RecapWrite> {
        val existing = rows.value.firstOrNull { it.period == recap.period && it.window.start == recap.window.start }
        if (existing != null) {
            return Result.success(RecapWrite.Existing(existing))
        }
        saved += recap
        rows.value = rows.value + recap
        return Result.success(RecapWrite.Written(recap))
    }
}

/** The facts of a window, whatever the window is. */
private class FakeRecapActivitySource : RecapActivitySource {
    override suspend fun activityFor(window: RecapWindow): RecapActivity =
        RecapActivity(
            completedTasks = listOf(CompletedTaskFact(title = "A task", projectName = null)),
            tasksCompleted = 1,
            notesCreated = 0,
            trackedMinutes = 0,
        )
}

/** A zone the test chose, rather than the machine's. */
private class FixedTimeZone(private val zone: TimeZone) : TimeZoneProvider {
    override fun current(): TimeZone = zone
}

/** The profile the operation belongs to — one profile, and it does not move. */
private class FakeEnsureRecapsUserContext : CurrentUserContext {
    private val identity = MutableStateFlow(UserId.fromString("test-user"))

    override val scopedUserId = identity

    override val liveScopedUserId: Flow<UserId> = identity

    override val current: UserId get() = identity.value
}
