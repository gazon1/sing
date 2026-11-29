package com.singularity.mvi.consumer

import com.singularity.todo.core.ui.MviEvent
import com.singularity.todo.core.ui.MviIntent

/**
 * The consumer's own state, intent and event types.
 *
 * A consumer defines its own vocabulary — that is the point of the library. The
 * library owns the *shape* of the MVI loop (`MviIntent`, `MviEvent`, the base
 * ViewModel); the consumer owns what a counter is, what can be done to it and what
 * it announces.
 *
 * The three hierarchies are sealed on purpose: a sealed hierarchy is exhaustive in a
 * `when`, so a new intent cannot be forgotten in a branch.
 */
sealed interface CounterState {
    /** Nothing has happened yet. */
    data object Idle : CounterState

    /** The counter, with the value it holds. */
    data class Counting(val value: Int) : CounterState

    /** The last failure, with the message the screen shows. */
    data class Failed(val message: String) : CounterState
}

/** What the screen can ask the ViewModel to do. */
sealed interface CounterIntent : MviIntent {
    /** Add one to the counter. */
    data object Increment : CounterIntent

    /** Do something that fails, so the error path can be observed. */
    data object Fail : CounterIntent
}

/** What the ViewModel announces once, for the screen to act on. */
sealed interface CounterEvent : MviEvent {
    /** The counter reached a value worth announcing. */
    data class Announced(val value: Int) : CounterEvent

    /** Something failed, with the message to show. */
    data class ShowError(val message: String) : CounterEvent
}
