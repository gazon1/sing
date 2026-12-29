package com.singularity.todo.feature.recap.presentation

import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.core.observability.NoOpCrashReportingPort
import com.singularity.todo.core.observability.reportingScope
import com.singularity.todo.core.ui.AppMviDiagnostics
import com.singularity.todo.core.ui.MviEvent
import com.singularity.todo.core.ui.MviIntent
import com.singularity.todo.core.ui.MviViewModel
import com.singularity.todo.feature.recap.domain.model.Recap
import com.singularity.todo.feature.recap.domain.model.RecapPeriod
import com.singularity.todo.feature.recap.domain.port.RecapRepository
import com.singularity.todo.feature.recap.domain.port.RecapSettingsRepository
import com.singularity.todo.feature.recap.domain.usecase.CurrentRecapUseCase
import com.singularity.todo.feature.recap.domain.usecase.EnsureRecapsUseCase
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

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
    private val crashReporter: CrashReportingPort = NoOpCrashReportingPort(),
    private val scope: AutoCloseableCoroutineScope = reportingScope(crashReporter),
) : MviViewModel<RecapsUiState, RecapsIntent, RecapsUiEvent>(
        initialState = RecapsUiState.Loading,
        diagnostics = AppMviDiagnostics(crashReporter),
        scope = scope,
    ) {
    /** The period the user is living in, as it is now. */
    private val currentFlow = MutableStateFlow<Recap?>(null)

    /** Whether the recaps of the closed periods are being written. */
    private val generatingFlow = MutableStateFlow(false)

    init {
        // The list on screen: the stored recaps of the selected period, the
        // running period, and whether the screen is writing at the moment.
        combine(
            settings.period,
            repository.watchRecaps(),
            currentFlow,
            generatingFlow,
        ) { period, recaps, current, generating ->
            RecapsUiState.Content(
                period = period,
                current = current,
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
        settings.period
            .flatMapLatest { period -> flow<Unit> { write(period) } }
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
                scope.launch { write(period) }
            }
        }
    }

    /**
     * Writes the recaps of the closed periods and reads the running one.
     *
     * A failure to write is reported and does not take the screen down: the
     * recaps that were written are still there, and the user is told that the
     * rest did not make it.
     */
    private suspend fun write(period: RecapPeriod) {
        generatingFlow.value = true
        val failure = ensureRecaps(period).exceptionOrNull()
        currentFlow.value = currentRecap(period).getOrNull()
        generatingFlow.value = false
        if (failure != null) {
            crashReporter.report(failure, RECAPS_FAILED)
            val cause = failure.message ?: failure::class.simpleName.orEmpty()
            emit(RecapsUiEvent.ShowError("The recaps could not be written: " + cause))
        }
    }

    private companion object {
        const val RECAPS_FAILED = "recaps.write_failed"
    }
}
