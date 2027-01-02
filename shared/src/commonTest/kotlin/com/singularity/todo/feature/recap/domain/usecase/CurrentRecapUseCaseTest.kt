package com.singularity.todo.feature.recap.domain.usecase

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.platform.TimeZoneProvider
import com.singularity.todo.core.repository.CurrentUserContext
import com.singularity.todo.feature.recap.domain.logic.RecapWindows
import com.singularity.todo.feature.recap.domain.model.CompletedTaskFact
import com.singularity.todo.feature.recap.domain.model.RecapActivity
import com.singularity.todo.feature.recap.domain.model.RecapPeriod
import com.singularity.todo.feature.recap.domain.model.RecapWindow
import com.singularity.todo.feature.recap.domain.port.RecapActivitySource
import com.singularity.todo.test.fakes.FakeClock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

/**
 * The recap of the period the user is living in.
 *
 * The period is read, never written: a record of a day that is still happening
 * would be wrong the moment the next task is completed. The use case therefore
 * has no repository among its collaborators — there is nowhere for it to write
 * to — and the property that the running period is not stored is proved where
 * something can store it: the catch-up test says the running period is not
 * among the written ones, and the screen test says it is not among the saved
 * ones.
 *
 * What is left to prove here is the reading itself: the window is the period
 * the user is living in, in the user's own zone, and the recap carries the
 * facts of the moment.
 */
@Tag("fast")
class CurrentRecapUseCaseTest {
    private val zone = TimeZone.of("Europe/Berlin")
    private val clock = FakeClock(Instant.parse("2026-03-29T12:00:00Z"))
    private val activity = RecordingActivitySource()

    private fun useCase() =
        CurrentRecapUseCase(
            activity = activity,
            clock = clock,
            timeZone = FixedZone(zone),
            currentUser = FakeCurrentRecapUserContext(),
        )

    @Test
    fun `the running period is read in the user's own zone`() =
        runTest {
            useCase()(RecapPeriod.Day).getOrThrow()

            assertEquals(
                RecapWindows.windowOf(RecapPeriod.Day, LocalDate(2026, 3, 29), zone),
                activity.window,
                "the day the user is living in, in the user's own zone",
            )
        }

    @Test
    fun `the day of the clock change is the day the user lived in`() =
        runTest {
            val recap = useCase()(RecapPeriod.Day).getOrThrow()

            assertEquals(
                23,
                (recap.window.end - recap.window.start).inWholeHours.toInt(),
                "the day the clocks change is twenty-three hours long, and the recap covers all of it",
            )
        }

    @Test
    fun `the recap carries the facts of the moment`() =
        runTest {
            val recap = useCase()(RecapPeriod.Day).getOrThrow()

            assertEquals(3, recap.tasksCompleted)
            assertEquals(2, recap.notesCreated)
            assertEquals(45, recap.minutesTracked)
            assertEquals(listOf("A task"), recap.highlights)
        }

    @Test
    fun `the week the user is living in starts on Monday`() =
        runTest {
            useCase()(RecapPeriod.Week).getOrThrow()

            assertEquals(
                RecapWindows.windowOf(RecapPeriod.Week, LocalDate(2026, 3, 29), zone),
                activity.window,
                "the week that contains the day the user is living in",
            )
        }

    @Test
    fun `reading the running period asks for the running window and nothing else`() =
        runTest {
            useCase()(RecapPeriod.Day).getOrThrow()

            assertEquals(1, activity.windows.size, "one read, of the running period")
        }
}

/** The facts of a window, and the windows it was asked about. */
private class RecordingActivitySource : RecapActivitySource {
    /** The window the source was last asked about. */
    var window: RecapWindow? = null

    /** Every window the source was asked about. */
    val windows: MutableList<RecapWindow> = mutableListOf()

    override suspend fun activityFor(window: RecapWindow): RecapActivity {
        this.window = window
        windows += window
        return RecapActivity(
            completedTasks = listOf(CompletedTaskFact(title = "A task", projectName = null)),
            tasksCompleted = 3,
            notesCreated = 2,
            trackedMinutes = 45,
        )
    }
}

/** A zone the test chose, rather than the machine's. */
private class FixedZone(private val zone: TimeZone) : TimeZoneProvider {
    override fun current(): TimeZone = zone
}

/** The profile the operation belongs to — one profile, and it does not move. */
private class FakeCurrentRecapUserContext : CurrentUserContext {
    private val identity = MutableStateFlow(UserId.fromString("test-user"))

    override val scopedUserId = identity

    override val liveScopedUserId: Flow<UserId> = identity

    override val current: UserId get() = identity.value
}
