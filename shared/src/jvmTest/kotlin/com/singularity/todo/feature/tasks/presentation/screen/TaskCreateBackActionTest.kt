package com.singularity.todo.feature.tasks.presentation.screen

import com.singularity.todo.feature.tasks.domain.state.TaskCreateDiscardState
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What a Back press does on the create editor.
 *
 * The editor's own state is not enough to answer it: the discard cleanup runs
 * beside the draft, and the draft says nothing about it.
 */
@Tag("fast")
class TaskCreateBackActionTest {
    @Test
    fun `a back press while the discard cleanup runs does not leave the editor`() {
        assertEquals(
            TaskCreateBackAction.Ignore,
            taskCreateBackAction(
                isNavigatingBack = false,
                isSaving = false,
                discardState = TaskCreateDiscardState.Discarding,
                isDirty = true,
            ),
            "the discarded draft is still in the store: leaving now is what lets the next editor restore it",
        )
        assertEquals(
            TaskCreateBackAction.Ignore,
            taskCreateBackAction(
                isNavigatingBack = false,
                isSaving = false,
                discardState = TaskCreateDiscardState.Discarding,
                isDirty = false,
            ),
            "a clean editor is owned by the cleanup too",
        )
    }

    @Test
    fun `a back press after a failed discard does not leave the editor`() {
        assertEquals(
            TaskCreateBackAction.Ignore,
            taskCreateBackAction(
                isNavigatingBack = false,
                isSaving = false,
                discardState = TaskCreateDiscardState.Failed("Could not delete the draft"),
                isDirty = true,
            ),
            "the discarded draft is still in the store: the editor leaves through the retry, not through the Back",
        )
        assertEquals(
            TaskCreateBackAction.Ignore,
            taskCreateBackAction(
                isNavigatingBack = false,
                isSaving = false,
                discardState = TaskCreateDiscardState.Failed("Could not delete the draft"),
                isDirty = false,
            ),
            "a failed cleanup owns the editor whether it is dirty or not",
        )
    }

    @Test
    fun `a back press asks before dropping the edits of a dirty editor`() {
        assertEquals(
            TaskCreateBackAction.ConfirmDiscard,
            taskCreateBackAction(
                isNavigatingBack = false,
                isSaving = false,
                discardState = TaskCreateDiscardState.Idle,
                isDirty = true,
            ),
            "the typed text is the only copy of the change",
        )
    }

    @Test
    fun `a back press leaves a clean editor and a busy one does not`() {
        assertEquals(
            TaskCreateBackAction.NavigateBack,
            taskCreateBackAction(
                isNavigatingBack = false,
                isSaving = false,
                discardState = TaskCreateDiscardState.Idle,
                isDirty = false,
            ),
            "a clean editor leaves without a prompt",
        )
        assertEquals(
            TaskCreateBackAction.Ignore,
            taskCreateBackAction(
                isNavigatingBack = false,
                isSaving = true,
                discardState = TaskCreateDiscardState.Idle,
                isDirty = false,
            ),
            "a save owns the editor until it settles",
        )
        assertEquals(
            TaskCreateBackAction.Ignore,
            taskCreateBackAction(
                isNavigatingBack = true,
                isSaving = false,
                discardState = TaskCreateDiscardState.Idle,
                isDirty = false,
            ),
            "an editor on its way out does not leave twice",
        )
    }
}
