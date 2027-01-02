package com.singularity.todo.feature.recap.presentation

import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.core.observability.NoOpCrashReportingPort
import com.singularity.todo.core.observability.reportingScope
import com.singularity.todo.core.repository.CurrentUserContext
import com.singularity.todo.core.ui.AppMviDiagnostics
import com.singularity.todo.core.ui.MviEvent
import com.singularity.todo.core.ui.MviIntent
import com.singularity.todo.core.ui.MviViewModel
import com.singularity.todo.feature.recap.domain.model.Recap
import com.singularity.todo.feature.recap.domain.model.RecapPeriod
import com.singularity.todo.feature.recap.domain.port.RecapProfileScope
import com.singularity.todo.feature.recap.domain.port.RecapRepository
import com.singularity.todo.feature.recap.domain.port.RecapSettingsRepository
import com.singularity.todo.feature.recap.domain.usecase.CurrentRecapUseCase
import com.singularity.todo.feature.recap.domain.usecase.EnsureRecapsUseCase
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The state of the recaps screen.
 *
 * Loading and content are two states and not one state with a flag: a screen
 * that says "no recaps" while it is still asking the database says something
 * false, and the user reads it.
 */
sealed interface RecapsUiState {
    /** The recaps have not arrived yet. */
    data object Loading : RecapsUiState

    /**
     * The recaps of the selected period.
     *
     * @param current the period the user is living in, which is not written
     *   yet — the period has not closed.
     * @param recaps the closed periods, newest first.
     */
    data class Content(
        val period: RecapPeriod,
        val current: Recap?,
        val recaps: ImmutableList<Recap>,
        val generating: Boolean,
    ) : RecapsUiState

    /** The recaps could not be read at all. */
    data class Error(val message: String) : RecapsUiState
}

/** What the user does on the recaps screen. */
sealed interface RecapsIntent : MviIntent {
    /** Reads the recaps of another period. */
    data class SelectPeriod(val period: RecapPeriod) : RecapsIntent

    /** Writes the recaps of the periods that have closed, again. */
    data object Refresh : RecapsIntent
}

/** What the screen is told once. */
sealed interface RecapsUiEvent : MviEvent {
    /** The recaps could not be written. */
    data class ShowError(val message: String) : RecapsUiEvent
}

/**
 * The recaps screen ViewModel.
 *
 * The recaps of the closed periods are written when the screen is read, and the
 * period that is still running is shown as it is — the facts of a period that
 * has not closed are not a record of it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RecapsViewModel(
    private val repository: RecapRepository,
    private val ensureRecaps: EnsureRecapsUseCase,
    private val currentRecap: CurrentRecapUseCase,
    private val settings: RecapSettingsRepository,
    private val currentUser: CurrentUserContext,
    private val crashReporter: CrashReportingPort = NoOpCrashReportingPort(),
    private val scope: AutoCloseableCoroutineScope = reportingScope(crashReporter),
) : MviViewModel<RecapsUiState, RecapsIntent, RecapsUiEvent>(
        initialState = RecapsUiState.Loading,
        diagnostics = AppMviDiagnostics(crashReporter),
        scope = scope,
    ) {
    /**
     * The period the user is living in, as it is now — and the profile it is
     * about.
     *
     * The profile is part of the value because the profile can change under the
     * screen: a recap that was read for the profile the user just left must not
     * stay on the screen, and the profile it was read for is what says so.
     */
    private val currentFlow = MutableStateFlow<CurrentRecap?>(null)

    /** Whether the recaps of the closed periods are being written. */
    private val generatingFlow = MutableStateFlow(false)

    /**
     * The writes are one at a time.
     *
     * The screen writes the recaps of the closed periods when the period is
     * read, and the person may ask for a write of their own while that one is
     * still going. Two writes at once would write the same periods twice and
     * would each put the flag of the generation down while the other was
     * still writing: the flag has to say that something is being written for
     * as long as something is being written.
     *
     * The lock is taken before the flag goes up and it is given back after the
     * flag goes down, so an operation that waits for the lock and is cancelled
     * while it waits changes nothing: the operation that holds the lock is
     * still writing, and the flag says so.
     */
    private val writeMutex = Mutex()

    /** The running period of one profile. */
    private data class CurrentRecap(val profileId: UserId, val recap: Recap)

    init {
        // The list on screen: the stored recaps of the selected period, the
        // running period, and whether the screen is writing at the moment.
        combine(
            settings.period,
            repository.watchRecaps(),
            currentFlow,
            generatingFlow,
            currentUser.liveScopedUserId,
        ) { period, recaps, current, generating, profileId ->
            RecapsUiState.Content(
                period = period,
                // The recap of another profile is not this screen's recap: the
                // profile the screen is about is the one the live identity names.
                current = current?.takeIf { it.profileId == profileId }?.recap,
                recaps =
                    recaps
                        .filter { recap -> recap.period == period }
                        .toImmutableList(),
                generating = generating,
            )
        }.onEach { content -> setState(content) }
            .launchIn(scope)

        // The recaps of the periods that have closed are written when the
        // period is read: flatMapLatest drops the work of the period the user
        // has just left, so a switch in the middle of a catch-up does not write
        // the recaps of a period nobody is looking at.
        //
        // The profile is part of the trigger: the recaps of the profile the
        // user just switched to are written as well, and the write of the old
        // profile is dropped rather than finished under a profile nobody is on.
        combine(settings.period, currentUser.liveScopedUserId) { period, profileId ->
            period to profileId
        }.flatMapLatest { (period, profileId) -> flow<Unit> { write(period, profileId) } }
            .launchIn(scope)
    }

    override fun onIntent(intent: RecapsIntent) {
        when (intent) {
            is RecapsIntent.SelectPeriod -> {
                val selected = (currentState as? RecapsUiState.Content)?.period
                if (selected == intent.period) return
                scope.launch { settings.setPeriod(intent.period) }
            }

            is RecapsIntent.Refresh -> {
                val period = (currentState as? RecapsUiState.Content)?.period ?: return
                scope.launch { write(period, currentUser.liveScopedUserId.first()) }
            }
        }
    }

    /**
     * Writes the recaps of the closed periods and reads the running one.
     *
     * A failure to write is reported and does not take the screen down: the
     * recaps that were written are still there, and the user is told that the
     * rest did not make it.
     *
     * The flag of the generation goes up when the work starts and comes down
     * when it ends — including when the work ends because it was cancelled.
     * A cancelled write that left the flag up would leave the screen saying
     * that it is writing for as long as the screen is open.
     */
    private suspend fun write(
        period: RecapPeriod,
        profileId: UserId,
    ) {
        val failure =
            writeMutex.withLock {
                generatingFlow.value = true
                try {
                    // The write is about one profile: the scope is installed
                    // here, so the generation and the read of the running period
                    // both happen under the profile the screen is about.
                    val failure =
                        withContext(RecapProfileScope(profileId)) {
                            ensureRecaps(period).exceptionOrNull()
                        }
                    if (failure != null) {
                        // The failure is reported while the turn is still ours. The
                        // report does not wait for anything — the port says so —
                        // so it cannot be lost to a cancellation: a failure that is
                        // not reported is a failure nobody hears about.
                        crashReporter.report(failure, RECAPS_FAILED)
                    }
                    val current =
                        withContext(RecapProfileScope(profileId)) {
                            currentRecap(period).getOrNull()
                        }
                    currentFlow.value = current?.let { recap -> CurrentRecap(profileId, recap) }
                    failure
                } finally {
                    // The write ends here — and it ends here when it was cancelled
                    // too, which is the whole point: a write that is dropped must
                    // not leave the screen saying that it is writing for as long as
                    // the screen is open.
                    generatingFlow.value = false
                }
            }
        if (failure != null) {
            // The event is handed on after the lock is given back: handing it on
            // waits for the screen, and a screen that waits must not hold the
            // write of the next period back.
            val cause = failure.message ?: failure::class.simpleName.orEmpty()
            emit(RecapsUiEvent.ShowError("The recaps could not be written: " + cause))
        }
    }

    private companion object {
        const val RECAPS_FAILED = "recaps.write_failed"
    }
}
