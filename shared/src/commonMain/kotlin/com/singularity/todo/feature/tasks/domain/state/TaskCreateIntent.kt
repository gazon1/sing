package com.singularity.todo.feature.tasks.domain.state

import com.singularity.todo.core.reminders.ReminderOffset
import com.singularity.todo.core.ui.MviIntent
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tasks.domain.model.RecurrenceSpec
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime

/**
 * User intents for the task creation screen.
 */
sealed interface TaskCreateIntent : MviIntent {
    data class TitleChanged(val title: String) : TaskCreateIntent

    data class DescriptionChanged(val description: String) : TaskCreateIntent

    data class SetPriority(val priority: com.singularity.todo.feature.tasks.domain.model.TaskPriority) :
        TaskCreateIntent

    data class SetDueDate(val date: LocalDate?) : TaskCreateIntent

    /**
     * Sets the dates of the task at once — the primary date and the extra ones.
     *
     * An empty set means "no date". A set of one is an ordinary dated task: the
     * single-date path is not a special case of the series, it is the same task
     * it was before.
     */
    data class SetDueDates(val dates: Set<LocalDate>) : TaskCreateIntent

    data class SetDueTime(val time: LocalTime?) : TaskCreateIntent

    data object DueDateCleared : TaskCreateIntent

    data class SetStartDate(val date: LocalDate?) : TaskCreateIntent

    data class SetStartTime(val time: LocalTime?) : TaskCreateIntent

    data class SetEndDate(val date: LocalDate?) : TaskCreateIntent

    data class SetEndTime(val time: LocalTime?) : TaskCreateIntent

    data class SetProject(val projectId: ProjectId?) : TaskCreateIntent

    data class SetTags(val tagIds: List<TagId>) : TaskCreateIntent

    data class SetRecurrence(val spec: RecurrenceSpec?) : TaskCreateIntent

    /**
     * Sets the draft's reminder — the offset before the due moment.
     *
     * The draft carries it, not the database: the alarm is armed when the task
     * is saved, because a reminder belongs to a task and the draft is not one yet.
     */
    data class SetReminder(val offset: ReminderOffset) : TaskCreateIntent

    /** Takes the reminder away: the draft carries none. */
    data object ClearReminder : TaskCreateIntent

    data object PinToggled : TaskCreateIntent

    data class SetEstimate(val minutes: Int?) : TaskCreateIntent

    data class AddChecklistItem(val text: String) : TaskCreateIntent

    data class ToggleChecklistItem(val id: String) : TaskCreateIntent

    data class RemoveChecklistItem(val id: String) : TaskCreateIntent

    data class AddAttachmentUrl(val url: String, val title: String?) : TaskCreateIntent

    data class RemoveAttachmentUrl(val url: String) : TaskCreateIntent

    data object SaveClicked : TaskCreateIntent

    /** Clear the current inline / snackbar error — the one the editor's own rule produced. */
    data object DismissError : TaskCreateIntent

    /** Discard the draft: clear the autosaved draft store entries. */
    data object Discard : TaskCreateIntent

    /**
     * Run the discard cleanup again, after it failed.
     *
     * Every key is cleared once more: the clears are idempotent, so a retry
     * after a partial failure is safe.
     */
    data object RetryDiscard : TaskCreateIntent
}
