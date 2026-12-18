package com.singularity.todo.feature.agenda.presentation.state
import com.singularity.todo.core.ui.Greeting
import com.singularity.todo.core.ui.components.DateLabels
import com.singularity.todo.feature.agenda.domain.model.AgendaRowItem
import com.singularity.todo.feature.agenda.domain.model.DateGrouping
import com.singularity.todo.feature.agenda.domain.model.RenderedSection
import com.singularity.todo.feature.tasks.domain.model.BlockedBulkCloseRequest
import com.singularity.todo.feature.tasks.domain.model.BlockedCloseRequest
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.presentation.model.TaskUi
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.datetime.LocalDate

/**
 * UI state for the Agenda screen.
 *
 * @param sections The evaluated and rendered sections with their tasks.
 * @param today The current date at the time of evaluation, used to label relative buckets.
 * @param isSelectionMode true when the user is in multi-selection mode.
 * @param selectedTaskIds The set of task IDs currently selected.
 * @param pendingBlockedClose A task whose prerequisites are still open, waiting for the
 *        user to confirm closing it anyway. Null when no confirmation is pending.
 * @param pendingBlockedBulkClose A selection in which some tasks have open prerequisites,
 *        waiting for the user to confirm closing the selection anyway. Null when no
 *        confirmation is pending.
 * @param collapsedSectionIds Section ids currently collapsed in the list. Large overdue
 *        sections on Today default to collapsed so today's work stays reachable.
 * @param isTodayAgenda True when the screen is the Today tab; only there are the
 *        overdue section's collapse controls offered.
 * @param dateGrouping The profile's chosen grouping when this agenda has a
 *        date-grouped section, or null when it has none. Non-null is what makes the
 *        day/week/month control visible.
 *
 * ## Why there is no `@Immutable` here
 *
 * The state of a whole screen is compared by identity, and that is the cheap
 * and honest thing to do: an `equals` over every section of the agenda would
 * walk every task in it, on every recomposition of the screen.
 *
 * The class used to carry `@Immutable`, which made the compiler compare it by
 * `equals` — the deep comparison the annotation's name suggests and the one
 * nobody wants at screen level. The screen is cheap to re-run and expensive to
 * compare; the *leaves* are the other way round, and they are what carry the
 * stability. See docs/architecture/compose-stability.md.
 */
sealed interface AgendaUiState {
    data object Loading : AgendaUiState

    data class Loaded(
        val sections: ImmutableList<RenderedSection>,
        val today: LocalDate,
        /**
         * Which time of day the agenda greets the user by, or null when there is
         * no greeting to show.
         *
         * The words are not here: the ViewModel picks the hour, and the words
         * are read from the bundle where the language is known — the
         * composition. See `core/ui/Greeting.kt`.
         */
        val greeting: Greeting? = null,
        val isSelectionMode: Boolean = false,
        val selectedTaskIds: ImmutableSet<TaskId> = persistentSetOf(),
        val pendingBlockedClose: BlockedCloseRequest? = null,
        val pendingBlockedBulkClose: BlockedBulkCloseRequest? = null,
        val collapsedSectionIds: ImmutableSet<String> = persistentSetOf(),
        val isTodayAgenda: Boolean = false,
        val dateGrouping: DateGrouping? = null,
    ) : AgendaUiState

    data class Error(val message: String) : AgendaUiState
}

fun AgendaRowItem.toTaskUi(
    isSelected: Boolean,
    labels: DateLabels,
): TaskUi =
    TaskUi(
        id = task.id,
        title = task.title,
        project = project,
        projectColor = projectColor,
        dueLabel = task.dueDate?.let { labels.dueDate(it) },
        parentId = task.parentTaskId?.value,
        // The depth comes from the row, not from the task: a row is nested
        // under its parent when the parent is in the same section, and the row
        // knows that because the evaluator closed the group over the section.
        indentLevel = depth,
        isPinned = task.isPinned,
        priority = task.priority,
        isCompleted = task.completedAt != null,
        isSelected = isSelected,
        blockedBy = task.blockedBy.toImmutableSet(),
        markings = markings,
        seriesDates = seriesDates,
    )
