package com.singularity.todo.feature.recap.presentation

import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.core.observability.NoOpCrashReportingPort
import com.singularity.todo.core.platform.TimeZoneProvider
import com.singularity.todo.feature.recap.domain.model.CompletedTaskFact
import com.singularity.todo.feature.recap.domain.model.Recap
import com.singularity.todo.feature.recap.domain.model.RecapActivity
import com.singularity.todo.feature.recap.domain.model.RecapPeriod
import com.singularity.todo.feature.recap.domain.model.RecapWindow
import com.singularity.todo.feature.recap.domain.port.RecapActivitySource
import com.singularity.todo.feature.recap.domain.port.RecapRepository
import com.singularity.todo.feature.recap.domain.port.RecapSettingsRepository
import com.singularity.todo.feature.recap.domain.usecase.CurrentRecapUseCase
import com.singularity.todo.feature.recap.domain.usecase.EnsureRecapsUseCase
import com.singularity.todo.feature.recap.domain.usecase.GenerateRecapUseCase
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.RecordingCrashReportingPort
import com.singularity.todo.test.helpers.VmScope
import com.singularity.todo.test.helpers.testVm
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.TimeZone
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * The recaps screen: what the state says, and what happens when a write fails.
 *
 * Three things have to hold at once. The screen shows the recaps of the period
 * the user chose and not the ones of the period they left. The running period
 * is on the screen without being stored. And a failure to write is reported
 * without taking the screen down: the recaps that were written are still there.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Tag("fast")
class RecapsViewModelTest {
    private val clock = FakeClock(Instant.parse("2026-03-10T12:00:00Z"))
    private val zone = TimeZone.UTC
    private val repository = FakeRecapRepository()
    private val activity = FakeRecapActivitySource()
    private val settings = FakeRecapSettingsRepository(RecapPeriod.Day)

    private fun TestScope.createVm(reporter: CrashReportingPort = NoOpCrashReportingPort()): RecapsViewModel =
        testVm(
            stateAccessor = { vm: RecapsViewModel -> vm.stateFlow },
            vmScope = VmScope.Background,
        ) { scope ->
            RecapsViewModel(
                repository = repository,
                ensureRecaps =
                    EnsureRecapsUseCase(
                        generate =
                            GenerateRecapUseCase(
                                activity = activity,
                                repository = repository,
                                clock = clock,
                            ),
                        repository = repository,
                        clock = clock,
                        timeZone = FixedZone(zone),
                    ),
                currentRecap =
                    CurrentRecapUseCase(
                        activity = activity,
                        clock = clock,
                        timeZone = FixedZone(zone),
                    ),
                settings = settings,
                crashReporter = reporter,
                scope = scope,
            )
        }.vm

    @Test
    fun `the state carries the recaps of the chosen period`() =
        runTest {
            val vm = createVm()
            runCurrent()
            runCurrent()

            val content = assertIs<RecapsUiState.Content>(vm.stateFlow.value)
            assertEquals(RecapPeriod.Day, content.period)
            assertTrue(content.recaps.isNotEmpty(), "the closed periods were recapped when the screen was read")
            assertTrue(
                content.recaps.all { recap -> recap.period == RecapPeriod.Day },
                "the recaps of another period do not answer for this one",
            )
        }

    @Test
    fun `the running period is shown and not stored`() =
        runTest {
            val vm = createVm()
            runCurrent()
            runCurrent()

            val content = assertIs<RecapsUiState.Content>(vm.stateFlow.value)
            assertNotNull(content.current, "the period the user is living in is on the screen")
            assertTrue(
                repository.saved.none { recap ->
                    recap.window.start
                        .toString()
                        .startsWith("2026-03-10")
                },
                "the period the user is living in has not closed, so it is not a record",
            )
        }

    @Test
    fun `switching the period changes what the screen shows`() =
        runTest {
            val vm = createVm()
            runCurrent()
            runCurrent()

            vm.onIntent(RecapsIntent.SelectPeriod(RecapPeriod.Week))
            runCurrent()
            runCurrent()

            val content = assertIs<RecapsUiState.Content>(vm.stateFlow.value)
            assertEquals(RecapPeriod.Week, content.period)
            assertTrue(
                content.recaps.all { recap -> recap.period == RecapPeriod.Week },
                "the screen shows the recaps of the period the user chose",
            )
        }

    @Test
    fun `a failure to write is reported and the screen stays up`() =
        runTest {
            val reporter = RecordingCrashReportingPort()
            repository.failNextSave = true
            val vm = createVm(reporter)
            runCurrent()
            runCurrent()

            val content = assertIs<RecapsUiState.Content>(vm.stateFlow.value)
            assertNotNull(
                content.current,
                "the running period is read on its own, and a failure to write the closed ones does not take it away",
            )
            assertTrue(reporter.reports.isNotEmpty(), "the failure was reported")
        }
}

/** The recaps, in memory. */
private class FakeRecapRepository : RecapRepository {
    private val rows = MutableStateFlow<List<Recap>>(emptyList())

    /** The recaps that were written, in the order they were written. */
    val saved: MutableList<Recap> = mutableListOf()

    /** Whether the next write fails. */
    var failNextSave: Boolean = false

    override fun watchRecaps(): Flow<List<Recap>> = rows

    override suspend fun find(
        period: RecapPeriod,
        window: RecapWindow,
    ): Recap? = rows.value.firstOrNull { it.period == period && it.window.start == window.start }

    override suspend fun save(recap: Recap): Result<Unit> {
        if (failNextSave) {
            failNextSave = false
            return Result.failure(IllegalStateException("the write failed"))
        }
        saved += recap
        rows.value = rows.value.filterNot { it.period == recap.period && it.window.start == recap.window.start } + recap
        return Result.success(Unit)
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

/** The period the user chose, and the choice to change it. */
private class FakeRecapSettingsRepository(initial: RecapPeriod) : RecapSettingsRepository {
    private val chosen = MutableStateFlow(initial)

    override val period: Flow<RecapPeriod> = chosen

    override suspend fun setPeriod(period: RecapPeriod) {
        chosen.value = period
    }
}

/** A zone the test chose, rather than the machine's. */
private class FixedZone(private val zone: TimeZone) : TimeZoneProvider {
    override fun current(): TimeZone = zone
}
