package com.singularity.todo.feature.recap.presentation

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.core.observability.NoOpCrashReportingPort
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
import com.singularity.todo.feature.recap.domain.port.RecapSettingsRepository
import com.singularity.todo.feature.recap.domain.usecase.CurrentRecapUseCase
import com.singularity.todo.feature.recap.domain.usecase.EnsureRecapsUseCase
import com.singularity.todo.feature.recap.domain.usecase.GenerateRecapUseCase
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.RecordingCrashReportingPort
import com.singularity.todo.test.helpers.VmScope
import com.singularity.todo.test.helpers.testVm
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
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
    private val currentUser = FakeCurrentUserContext(PROFILE_A)
    private val repository = FakeRecapRepository(currentUser)
    private val activity = FakeRecapActivitySource(currentUser)
    private val settings = FakeRecapSettingsRepository(RecapPeriod.Day)

    private fun TestScope.createVm(
        reporter: CrashReportingPort = NoOpCrashReportingPort(),
        observe: ((RecapsUiState) -> Unit)? = null,
    ): RecapsViewModel =
        testVm(
            stateAccessor = { vm: RecapsViewModel -> vm.stateFlow },
            vmScope = VmScope.Background,
            afterInit = { vm, bgScope ->
                // The screen is watched from the outside: the flag of the generation is
                // a moment of the state, and a moment is only visible when every
                // state is watched and not only the last one.
                if (observe != null) {
                    bgScope.launch { vm.stateFlow.collect { state -> observe(state) } }
                }
            },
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
                                currentUser = currentUser,
                            ),
                        repository = repository,
                        clock = clock,
                        timeZone = FixedZone(zone),
                        currentUser = currentUser,
                    ),
                currentRecap =
                    CurrentRecapUseCase(
                        activity = activity,
                        clock = clock,
                        timeZone = FixedZone(zone),
                        currentUser = currentUser,
                    ),
                settings = settings,
                currentUser = currentUser,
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

    /**
     * A failure that happened is a failure that is reported.
     *
     * The write of a period fails, and the write is then cancelled while it
     * reads the running period. The failure happened before the cancellation,
     * so it has to be reported: a failure that is swallowed is a failure that
     * nobody hears about, and the screen says that nothing is wrong.
     */
    @Test
    fun `a failure is reported even when the write is cancelled afterwards`() =
        runTest {
            val reporter = RecordingCrashReportingPort()
            repository.failNextSave = true
            // The facts of the closed period are read and the write of it fails;
            // the facts of the running period are read afterwards, and that read
            // is the one the cancellation catches.
            activity.waits = true
            activity.waitsFromCall = 1
            val vm = createVm(reporter)
            runCurrent()

            vm.onIntent(RecapsIntent.SelectPeriod(RecapPeriod.Week))
            runCurrent()
            runCurrent()

            assertTrue(
                reporter.reports.isNotEmpty(),
                "the failure of the write was reported before the write was cancelled",
            )
        }

    /**
     * The write that is cancelled has to put the flag of the generation down.
     *
     * The write of a period is dropped when the user reads another period, and
     * the screen that is left behind must not say for ever that it is writing:
     * a flag that stays up after the work is gone is a screen that never settles.
     *
     * The facts of the first period are held back, so the write is under way
     * when the period is switched; the write of the new period takes its place
     * and the flag goes up again — but it went down in between, because the
     * write that was cancelled ended.
     */
    @Test
    fun `the cancelled write does not leave the generation flag up`() =
        runTest {
            activity.waits = true
            val flags = mutableListOf<Boolean>()
            val vm =
                createVm(observe = { state ->
                    if (state is RecapsUiState.Content) flags += state.generating
                })
            runCurrent()

            assertEquals(1, activity.callCount, "the write of the first period is under way")

            vm.onIntent(RecapsIntent.SelectPeriod(RecapPeriod.Week))
            runCurrent()
            runCurrent()

            assertTrue(
                flags.contains(false),
                "the write that was cancelled put the flag of the generation down: $flags",
            )
            val content = assertIs<RecapsUiState.Content>(vm.stateFlow.value)
            assertEquals(
                RecapPeriod.Week,
                content.period,
                "the period the user chose is the one the screen shows",
            )
        }

    /**
     * Two writes do not run at the same time.
     *
     * The screen writes the closed periods when it is read, and the user may
     * ask for a write of their own while that one is still going. Both write
     * the same periods, so one of them waits — and the flag of the generation
     * belongs to the write that is running, not to the one that is waiting.
     */
    @Test
    fun `two writes do not run at the same time`() =
        runTest {
            activity.waits = true
            val vm = createVm()
            runCurrent()
            assertEquals(1, activity.callCount, "the write of the first period is under way")

            vm.onIntent(RecapsIntent.Refresh)
            runCurrent()
            runCurrent()

            assertEquals(
                1,
                activity.callCount,
                "the second write waits for the first one to end",
            )
            assertEquals(1, activity.maxInFlight, "the writes are one at a time")
        }

    /**
     * The flag of the generation belongs to the write that is running.
     *
     * The write of the period the user read is still going, and the refresh
     * that comes after it waits for its turn. The waiting write asks for
     * nothing and puts nothing down: the flag says that something is being
     * written, and the thing that is being written is the write that holds the
     * turn.
     */
    @Test
    fun `the flag of the generation stays up while a write is running`() =
        runTest {
            activity.waits = true
            activity.onlyFirstCallWaits = true
            val vm = createVm()
            runCurrent()

            vm.onIntent(RecapsIntent.Refresh)
            runCurrent()
            runCurrent()

            assertEquals(
                1,
                activity.callCount,
                "the write of the refresh waits for its turn and asks for nothing",
            )
            assertTrue(
                generatingOf(vm),
                "the write of the first period is still running, so the flag stays up",
            )
        }

    /**
     * A write that is cancelled while it waits changes nothing.
     *
     * The write of the period the user read is dropped when they read another
     * one. The write that is waiting for its turn is dropped the same way, and
     * it must not touch the flag: the write that is running still holds it.
     */
    @Test
    fun `a write that is cancelled while it waits leaves the running write alone`() =
        runTest {
            activity.waits = true
            val vm = createVm()
            runCurrent()

            vm.onIntent(RecapsIntent.Refresh)
            runCurrent()

            vm.onIntent(RecapsIntent.SelectPeriod(RecapPeriod.Week))
            runCurrent()
            runCurrent()

            assertEquals(
                2,
                activity.callCount,
                "the write of the refresh took the turn the cancelled write gave back",
            )

            vm.onIntent(RecapsIntent.SelectPeriod(RecapPeriod.Day))
            runCurrent()
            runCurrent()

            assertEquals(
                2,
                activity.callCount,
                "the write that was cancelled while it waited never asked for the facts",
            )
            assertEquals(1, activity.maxInFlight, "the writes are one at a time")
            assertTrue(generatingOf(vm), "the write that is running still holds the flag")
        }

    /**
     * The write that follows a cancelled one runs.
     *
     * The cancelled write has to give its turn back, or the screen is stuck
     * behind a write that is not there any more.
     */
    @Test
    fun `the write of the next period runs after the cancelled one`() =
        runTest {
            activity.waits = true
            activity.onlyFirstCallWaits = true
            val vm = createVm()
            runCurrent()

            vm.onIntent(RecapsIntent.SelectPeriod(RecapPeriod.Week))
            runCurrent()
            runCurrent()

            assertTrue(
                repository.saved.any { recap -> recap.period == RecapPeriod.Week },
                "the turn the cancelled write gave back was used by the write of the week",
            )
        }

    /**
     * The screen of a profile shows the recaps of that profile.
     *
     * The screen survives a profile switch — the user reads the recaps of the
     * other profile without the screen being built again — and the recaps of
     * the profile the user just left are not the recaps of the screen any more:
     * the running period on the screen has to be read again for the profile the
     * screen is now about.
     */
    @Test
    fun `the screen does not show the running period of the profile the user left`() =
        runTest {
            val vm = createVm()
            runCurrent()
            runCurrent()

            val before = assertIs<RecapsUiState.Content>(vm.stateFlow.value)
            val running = assertNotNull(before.current, "the running period is on the screen")
            assertTrue(
                running.highlights.any { highlight -> highlight.contains(PROFILE_A.value) },
                "the running period on the screen is the one of the profile it was read for: " +
                    "${running.highlights}",
            )

            currentUser.switchTo(PROFILE_B)
            runCurrent()
            runCurrent()

            val after = assertIs<RecapsUiState.Content>(vm.stateFlow.value)
            assertTrue(
                after.current
                    ?.highlights
                    .orEmpty()
                    .none { highlight -> highlight.contains(PROFILE_A.value) },
                "the running period of the profile the user left is not on the screen any more",
            )
        }

    /**
     * The recaps of the profile the user switched to are written.
     *
     * The catch-up belongs to the profile the screen is about: the recaps of the
     * profile the user just left are not the recaps of the other profile, and a
     * screen that never writes them shows an empty history for a profile that
     * has one.
     */
    @Test
    fun `the recaps of the profile the user switched to are written`() =
        runTest {
            createVm()
            runCurrent()
            runCurrent()

            currentUser.switchTo(PROFILE_B)
            runCurrent()
            runCurrent()

            assertTrue(
                repository.savedFor(PROFILE_B).isNotEmpty(),
                "the recaps of the profile the user switched to were written",
            )
            assertTrue(
                repository.savedFor(PROFILE_A).isNotEmpty(),
                "the recaps of the profile the user left are still where they were",
            )
        }

    /** Whether the screen says that it is writing at the moment. */
    private fun generatingOf(vm: RecapsViewModel): Boolean =
        (vm.stateFlow.value as? RecapsUiState.Content)?.generating == true

    private companion object {
        val PROFILE_A = UserId.fromString("profile-a")
        val PROFILE_B = UserId.fromString("profile-b")
    }
}

/** The recaps, in memory — one list per profile, the way the rows are kept. */
private class FakeRecapRepository(private val currentUser: FakeCurrentUserContext) : RecapRepository {
    private val rows = MutableStateFlow<Map<UserId, List<Recap>>>(emptyMap())

    /** The recaps that were written, in the order they were written. */
    val saved: MutableList<Recap> = mutableListOf()

    /** The recaps that were written, per profile. */
    private val savedByProfile = mutableMapOf<UserId, MutableList<Recap>>()

    /** Whether the next write fails. */
    var failNextSave: Boolean = false

    override fun watchRecaps(): Flow<List<Recap>> =
        currentUser.liveScopedUserId.flatMapLatest { profile ->
            rows.map { byProfile -> byProfile[profile].orEmpty() }
        }

    override suspend fun find(
        period: RecapPeriod,
        window: RecapWindow,
    ): Recap? =
        rows.value[currentUser.liveScopedUserId.first()]
            ?.firstOrNull { it.period == period && it.window.start == window.start }

    override suspend fun save(recap: Recap): Result<RecapWrite> {
        if (failNextSave) {
            failNextSave = false
            return Result.failure(IllegalStateException("the write failed"))
        }
        val profile = currentUser.liveScopedUserId.first()
        val existing =
            rows.value[profile]
                ?.firstOrNull { it.period == recap.period && it.window.start == recap.window.start }
        if (existing != null) {
            return Result.success(RecapWrite.Existing(existing))
        }
        saved += recap
        savedByProfile.getOrPut(profile) { mutableListOf() } += recap
        rows.value =
            rows.value.toMutableMap().apply {
                put(profile, (this[profile].orEmpty()) + recap)
            }
        return Result.success(RecapWrite.Written(recap))
    }

    /** The recaps that were written for the given profile. */
    fun savedFor(profile: UserId): List<Recap> = savedByProfile[profile].orEmpty()
}

/**
 * The facts of a window, whatever the window is — and the gates the test holds.
 *
 * The write of a period asks for the facts of every closed period, one after
 * the other, and the test has to be able to stop that walk in the middle: a
 * write that is under way and never ends is what a cancellation is tested
 * against. Which call waits is the test's choice: the first one, every one, or
 * every one from a given call on — the last of them is how a test holds the
 * read of the running period while the write of the closed ones is done.
 */
private class FakeRecapActivitySource(private val currentUser: FakeCurrentUserContext) : RecapActivitySource {
    /** Whether the calls wait for the test to let them go. */
    var waits: Boolean = false

    /** Whether every call waits, or only the first one does. */
    var onlyFirstCallWaits: Boolean = false

    /** The call the waiting starts at — the calls before it go through. */
    var waitsFromCall: Int? = null

    /** How many times the facts were asked for. */
    var callCount: Int = 0
        private set

    /** The most calls that were under way at the same time. */
    var maxInFlight: Int = 0
        private set

    private var inFlight: Int = 0
    private val gates = mutableMapOf<Int, CompletableDeferred<Unit>>()

    override suspend fun activityFor(window: RecapWindow): RecapActivity {
        val index = callCount++
        inFlight++
        maxInFlight = maxOf(maxInFlight, inFlight)
        try {
            val waitsHere =
                waits &&
                    !(onlyFirstCallWaits && index > 0) &&
                    (waitsFromCall == null || index >= waitsFromCall!!)
            if (waitsHere) {
                gates.getOrPut(index) { CompletableDeferred() }.await()
            }
            return RecapActivity(
                completedTasks =
                    listOf(
                        CompletedTaskFact(title = "A task of ${currentUser.current.value}", projectName = null),
                    ),
                tasksCompleted = 1,
                notesCreated = 0,
                trackedMinutes = 0,
            )
        } finally {
            inFlight--
        }
    }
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

/** The profile the screen is about, and the choice to change it. */
private class FakeCurrentUserContext(initial: UserId) : CurrentUserContext {
    private val identity = MutableStateFlow(initial)

    override val scopedUserId = identity

    override val liveScopedUserId: Flow<UserId> = identity

    override val current: UserId get() = identity.value

    /** The user switches to the other profile. */
    fun switchTo(profile: UserId) {
        identity.value = profile
    }
}
