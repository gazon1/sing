package com.singularity.todo.feature.tasks.domain.state

/**
 * The state of the create editor's discard cleanup.
 *
 * The discard is not a state the editor can leave in: the person threw the draft
 * away, and the editor may only go back once the stored copy of that draft is
 * really gone. A screen that closed on the *request* would leave the discarded
 * draft restorable, and the next editor would open it (#3380).
 *
 * So the cleanup is a state of its own: the editor stays on screen while it
 * runs, and a failure is a state too — with a message and a way to try again.
 */
sealed interface TaskCreateDiscardState {
    /** No discard is running: the editor is in its ordinary state. */
    data object Idle : TaskCreateDiscardState

    /**
     * The cleanup is running.
     *
     * The editor stays on screen and does not take another Back: the draft the
     * person threw away is still in the store, and leaving now is what made the
     * discarded draft come back.
     */
    data object Discarding : TaskCreateDiscardState

    /**
     * The cleanup failed: the discarded draft is still in the store.
     *
     * The message is what the screen shows; the screen offers to run the cleanup
     * again, which clears every key once more — the clears are idempotent, so a
     * retry after a partial failure is safe.
     */
    data class Failed(val message: String) : TaskCreateDiscardState
}
