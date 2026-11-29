package com.singularity.todo.feature.tasks.presentation.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.singularity.todo.feature.attachments.AttachmentsIntent
import com.singularity.todo.feature.projects.domain.port.ProjectsRepository
import com.singularity.todo.feature.tasks.domain.model.DependencyVerb
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import com.singularity.todo.feature.tasks.domain.state.TaskEditorSheet
import com.singularity.todo.feature.tasks.presentation.components.detail.LinkedBacklinksCard
import com.singularity.todo.feature.tasks.presentation.components.detail.LogbookSection
import com.singularity.todo.feature.tasks.presentation.components.detail.RelatedTaskItemUi
import com.singularity.todo.feature.tasks.presentation.components.detail.RelatedTasksSection
import com.singularity.todo.feature.tasks.presentation.components.detail.SubtasksSection
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskDetailAttachmentsSection
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskDetailChecklistSection
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskDetailRecurrenceSection
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskDetailTagsSection
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskOptionalProperty
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskSeriesCard
import com.singularity.todo.feature.tasks.presentation.nav.LocalTasksNavigator
import com.singularity.todo.feature.tasks.presentation.state.TaskDetailUi
import com.singularity.todo.feature.timetracking.presentation.components.TimeTrackingSection
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import org.koin.compose.koinInject

/**
 * The relations of the task, with the projects they point at.
 */
internal data class TaskDetailRelations(
    val items: ImmutableList<RelatedTaskItemUi>,
    val current: Map<TaskId, DependencyVerb>,
)

/**
 * The task's own content, drawn after the attribute rows.
 *
 * A separate owner because the content is a different question from the editor
 * that draws it: the editor is one card with the rows of a task, and these are
 * the task's own sections — the related tasks, the checklist, the subtasks, the
 * attachments, the backlinks, the series card, the timer and the logbook.
 * Where they sit is the editor's decision; what they contain is theirs.
 */
@Composable
internal fun TaskDetailSections(state: TaskDetailEditorState) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TaskDetailRelationSections(state)
        TaskDetailTaskSections(state)
        TaskDetailAttachmentSection(state)
        TaskDetailFooterSections(state)
    }
}

/**
 * The sections that name what the task is related to: the related tasks, the
 * tags and the recurrence.
 */
@Composable
private fun TaskDetailRelationSections(state: TaskDetailEditorState) {
    val ui = state.ui
    val navigator = LocalTasksNavigator.current
    if (TaskOptionalProperty.RelatedTasks in state.visibleProperties) {
        RelatedTasksSection(
            items = state.relations.items,
            onAdd = { state.sheets.show(TaskEditorSheet.Dependencies) },
            onRemove = { id ->
                state.coordinator.onIntent(
                    TaskDetailIntent.Domain.SetDependencyRelations(
                        state.relations.current - id,
                    ),
                )
            },
            onOpen = { navigator.openDetail(it) },
            expanded =
                TaskOptionalProperty.RelatedTasks in
                    state.expandedProperties,
            onToggleExpanded = {
                state.onToggleSection(TaskOptionalProperty.RelatedTasks)
            },
        )
    }
    TaskDetailTagsSection(
        tags = ui.tags,
        onDeleteTag = {
            state.coordinator.onIntent(
                TaskDetailIntent.Domain.RemoveTag(it),
            )
        },
    )
    val recurrence = ui.task.recurrence
    if (recurrence != null) {
        TaskDetailRecurrenceSection(
            recurrence = recurrence,
            // The rule hangs on the task's
            // due date when its base says
            // so, and then the sentence
            // says when the series starts.
            dueDate = ui.task.dueDate,
        )
    }
}

/**
 * The sections that hold the task's own work: the checklist and the subtasks.
 */
@Composable
private fun TaskDetailTaskSections(state: TaskDetailEditorState) {
    val ui = state.ui
    val coordinator = state.coordinator
    val navigator = LocalTasksNavigator.current
    TaskDetailChecklistSection(
        checklist = ui.checklist,
        onToggle = {
            coordinator.onIntent(
                TaskDetailIntent.Domain.ToggleChecklistItem(it),
            )
        },
        onDelete = {
            coordinator.onIntent(
                TaskDetailIntent.Domain.DeleteChecklistItem(it),
            )
        },
        // The add-row lives in the section itself, so
        // a checklist item is created from the task
        // screen without a sheet opening.
        onAddItem = {
            coordinator.onIntent(
                TaskDetailIntent.Domain.AddChecklistItem(it),
            )
        },
        expanded =
            TaskOptionalProperty.Checklist in
                state.expandedProperties,
        onToggleExpanded = {
            state.onToggleSection(TaskOptionalProperty.Checklist)
        },
        onMove = { id, direction ->
            coordinator.onIntent(
                TaskDetailIntent.Domain.MoveChecklistItem(id, direction),
            )
        },
    )
    SubtasksSection(
        subtasks = ui.subtasks,
        onToggle = {
            coordinator.onIntent(
                TaskDetailIntent.Domain.ToggleSubtask(it),
            )
        },
        onDelete = {
            coordinator.onIntent(
                TaskDetailIntent.Domain.DeleteSubtask(it),
            )
        },
        onOpen = { navigator.openDetail(it.id) },
        onAddSubtask = {
            coordinator.onIntent(
                TaskDetailIntent.Domain.AddSubtask(it),
            )
        },
        onMove = { task, direction ->
            coordinator.onIntent(
                TaskDetailIntent.Domain.MoveSubtask(task.id, direction),
            )
        },
        expanded =
            TaskOptionalProperty.Subtasks in state.expandedProperties,
        onToggleExpanded = {
            state.onToggleSection(TaskOptionalProperty.Subtasks)
        },
    )
}

/**
 * The section that holds the files of the task.
 */
@Composable
private fun TaskDetailAttachmentSection(state: TaskDetailEditorState) {
    val navigator = LocalTasksNavigator.current
    // Drawn only when the task has attachments or
    // the user has asked for the section. The add-row
    // is inside it, so the section is where the
    // first file is attached from.
    if (TaskOptionalProperty.Attachments in state.visibleProperties) {
        TaskDetailAttachmentsSection(
            attachments =
                remember(state.attachments) {
                    state.attachments.toImmutableList()
                },
            onOpenAttachments = {
                state.sheets.show(TaskEditorSheet.Attachments)
            },
            onDelete = {
                state.attachmentsVm.onIntent(
                    AttachmentsIntent.Delete(it),
                )
            },
            onOpen = { id -> navigator.openAttachment(id) },
            expanded =
                TaskOptionalProperty.Attachments in
                    state.expandedProperties,
            onToggleExpanded = {
                state.onToggleSection(TaskOptionalProperty.Attachments)
            },
        )
    }
}

/**
 * The sections that tell what happened to the task: the backlinks, the series
 * card, the timer and the logbook.
 */
@Composable
private fun TaskDetailFooterSections(state: TaskDetailEditorState) {
    val ui = state.ui
    val coordinator = state.coordinator
    val navigator = LocalTasksNavigator.current
    if (ui.linkedNotes.isNotEmpty() || ui.linkedTasks.isNotEmpty()) {
        LinkedBacklinksCard(
            linkedNotes = ui.linkedNotes,
            linkedTasks = ui.linkedTasks,
            onOpenNote = { navigator.openNote(it) },
            onOpenTask = { navigator.openDetail(it) },
        )
    }
    // The series card. Rendered only for a task that
    // belongs to one: a task that stands alone has
    // nothing to say about other occurrences.
    TaskSeriesCard(
        members = ui.seriesMembers,
        onOpenMember = { navigator.openDetail(it) },
        onApplyToAll = {
            coordinator.onIntent(
                TaskDetailIntent.Domain.ApplyToAllOccurrences,
            )
        },
        onDetach = {
            coordinator.onIntent(TaskDetailIntent.Domain.DetachFromSeries)
        },
        onDeleteSeries = {
            coordinator.onIntent(TaskDetailIntent.Domain.DeleteSeries)
        },
    )
    if (TaskOptionalProperty.TimeTracking in state.visibleProperties) {
        TimeTrackingSection(
            state = ui.timeSlotState,
            onStart = {
                coordinator.onIntent(TaskDetailIntent.Domain.Start)
            },
            onStop = {
                coordinator.onIntent(TaskDetailIntent.Domain.Stop)
            },
            onAddManual = { state.onShowTimeEntrySheet() },
            expanded =
                TaskOptionalProperty.TimeTracking in
                    state.expandedProperties,
            onToggleExpanded = {
                state.onToggleSection(TaskOptionalProperty.TimeTracking)
            },
        )
    }
    if (TaskOptionalProperty.Logbook in state.visibleProperties) {
        LogbookSection(
            entries = ui.logbookEntries,
            onOpenNote = { navigator.openNote(it) },
            onAddNote = { taskId ->
                navigator.openCreateNote(taskId)
            },
            currentTaskId = ui.task.id,
            now = state.now,
            expanded =
                TaskOptionalProperty.Logbook in state.expandedProperties,
            onToggleExpanded = {
                state.onToggleSection(TaskOptionalProperty.Logbook)
            },
        )
    }
}

/**
 * The relations of the task, with the projects they point at.
 *
 * Computed here and not inside the section slot: whether the related-tasks
 * section is on the screen is a question about the task, and the slot that
 * draws the section cannot answer it.
 */
@Composable
internal fun rememberTaskRelations(ui: TaskDetailUi): TaskDetailRelations {
    val projectsRepo: ProjectsRepository = koinInject()
    val projects by
        projectsRepo
            .observeAllIncludingClosed()
            .collectAsStateWithLifecycle(initialValue = emptyList())
    val relatedProjects =
        remember(projects) { projects.associate { it.id to it.name } }
    val items =
        remember(ui.blockedBy, ui.followsUp, ui.relatedTasks, relatedProjects) {
            val byId = ui.relatedTasks.associateBy { it.id }

            fun itemFor(
                id: TaskId,
                verb: DependencyVerb,
            ): RelatedTaskItemUi {
                val task = byId[id]
                return if (task != null) {
                    RelatedTaskItemUi(
                        id = id,
                        title = task.title,
                        verb = verb,
                        projectName = task.projectId?.let { relatedProjects[it] },
                        canOpen = true,
                    )
                } else {
                    RelatedTaskItemUi(
                        id = id,
                        title = "Unavailable task",
                        verb = verb,
                        projectName = null,
                        canOpen = false,
                    )
                }
            }
            buildList {
                ui.blockedBy.forEach { add(itemFor(it, DependencyVerb.BLOCKS)) }
                ui.followsUp.forEach { add(itemFor(it, DependencyVerb.FOLLOWS_UP)) }
            }.sortedBy { it.title.lowercase() }.toImmutableList()
        }
    val current =
        remember(ui.blockedBy, ui.followsUp) {
            buildMap {
                ui.blockedBy.forEach { put(it, DependencyVerb.BLOCKS) }
                ui.followsUp.forEach { put(it, DependencyVerb.FOLLOWS_UP) }
            }
        }
    return TaskDetailRelations(items = items, current = current)
}
