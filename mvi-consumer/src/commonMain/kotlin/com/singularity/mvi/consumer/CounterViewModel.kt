package com.singularity.mvi.consumer

import com.singularity.todo.core.ui.IntentActions
import com.singularity.todo.core.ui.MviDiagnostics
import com.singularity.todo.core.ui.MviViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * A consumer ViewModel: the whole shape of an MVI screen, and nothing else.
 *
 * What it shows about the library:
 *
 * - the state is written through the base class (`updateState`) and read through
 *   `stateFlow`, so the screen can only observe, never write;
 * - a one-shot event is emitted with `emit` and collected once;
 * - a failure is routed through `emitError`, which classifies it, reports it and
 *   turns it into an event — the consumer supplies the knowledge, the library
 *   supplies the funnel;
 * - the coroutine scope is the caller's, and the base cancels its `Job` at teardown.
 *   The scope is the last constructor parameter, and it carries a `Job` — a scope
 *   without one is a construction error, not a silent leak.
 *
 * @param diagnostics Where a handled failure is classified and reported. The library
 *   default is silent, so a consumer that handles real errors passes its own.
 * @param scope The ViewModel-owned scope. It must carry a `Job`; this class cancels
 *   that `Job` when the ViewModel is cleared, and nothing else.
 */
class CounterViewModel(diagnostics: MviDiagnostics, scope: CoroutineScope) :
    MviViewModel<CounterState, CounterIntent, CounterEvent>(
        initialState = CounterState.Idle,
        diagnostics = diagnostics,
        scope = scope,
    ) {
    /**
     * The typed dispatch wrapper the library publishes.
     *
     * A screen holds one of these instead of a hand-written
     * `@JvmInline value class CounterActions`, so every feature dispatches through
     * the same type.
     */
    val actions: IntentActions<CounterIntent> = IntentActions { intent -> onIntent(intent) }

    override fun onIntent(intent: CounterIntent) {
        when (intent) {
            CounterIntent.Increment -> {
                vmScope.launch {
                    val next = (currentState as? CounterState.Counting)?.value?.plus(1) ?: 1
                    updateState { CounterState.Counting(next) }
                    emit(CounterEvent.Announced(next))
                }
            }

            CounterIntent.Fail -> {
                // `emitError` is the library's funnel: the block's failure is classified
                // by `diagnostics`, reported, and turned into the event the screen shows.
                emitError("counter failed", CounterEvent::ShowError) {
                    Result.failure<Unit>(IllegalStateException("the counter refused to count"))
                }
            }
        }
    }
}
