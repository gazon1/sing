package com.singularity.todo.feature.tasks.domain.state

import com.singularity.todo.core.files.ShareOutcome
import com.singularity.todo.core.ui.MviEvent
import com.singularity.todo.feature.checklist.ChecklistItem
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tasks.domain.model.TaskId

/**
 * One-shot UI events from [TaskDetailCoordinator].
 */
sealed interface TaskDetailUiEvent : MviEvent {
    data class Error(val message: String) : TaskDetailUiEvent

    data class Saved(val message: String) : TaskDetailUiEvent

    /**
     * A debounced inline edit reached the repository.
     *
     * Deliberately not [Saved]: that one carries a message and the screen turns it into
     * a snackbar, and an autosave on every pause would be a snackbar per pause. The
     * screen shows the "Saved" pill instead, for the moment after the write.
     */
    data object SavedPulse : TaskDetailUiEvent

    data class UndoDelete(val taskId: TaskId) : TaskDetailUiEvent

    data class UndoArchive(val taskId: TaskId) : TaskDetailUiEvent

    /** A tag was taken off the task, and the user may want it back. */
    data class UndoRemoveTag(val tagId: TagId, val tagName: String) : TaskDetailUiEvent

    /** A checklist item was deleted, and the user may want it back. */
    data class UndoDeleteChecklistItem(val item: ChecklistItem) : TaskDetailUiEvent

    /** A subtask was deleted, and the user may want it back. */
    data class UndoDeleteSubtask(val taskId: TaskId, val title: String) : TaskDetailUiEvent

    /**
     * The whole series was deleted, and the user may want it back.
     *
     * @param taskIds The occurrences that went to the trash.
     * @param dates How many dates the series had — what the message says.
     */
    data class UndoDeleteSeries(val taskIds: List<TaskId>, val dates: Int) : TaskDetailUiEvent

    /**
     * The platform has taken the task's text — or has not.
     *
     * The outcome is reported as it is: the app knows what the platform did with
     * the text, and nothing about what any receiving app did with it afterwards.
     */
    data class ShareFinished(val outcome: ShareOutcome) : TaskDetailUiEvent

    data object NavigateBack : TaskDetailUiEvent
}
