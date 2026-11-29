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
import com.singularity.todo.core.attachments.Attachment
import com.singularity.todo.core.attachments.AttachmentId
import com.singularity.todo.feature.checklist.ChecklistItem
import com.singularity.todo.feature.checklist.ChecklistItemId
import com.singularity.todo.feature.checklist.ChecklistMove
import com.singularity.todo.feature.notes.Note
import com.singularity.todo.feature.notes.NoteId
import com.singularity.todo.feature.projects.domain.port.ProjectsRepository
import com.singularity.todo.feature.tags.Tag
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tasks.domain.model.DependencyVerb
import com.singularity.todo.feature.tasks.domain.model.RecurrenceSpec
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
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
import com.singularity.todo.feature.tasks.presentation.state.TaskDetailUi
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.LogbookEntry
import com.singularity.todo.feature.timetracking.domain.model.TaskTimeSlotState
import com.singularity.todo.feature.timetracking.presentation.components.TimeTrackingSection
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.toImmutableList
import kotlinx.datetime.LocalDate
import org.koin.compose.koinInject
import kotlin.time.Instant

/**
 * The relations of the task, with the projects they point at.
 */
internal data class TaskDetailRelations(
    val items: ImmutableList<RelatedTaskItemUi>,
    val current: Map<TaskId, DependencyVerb>,
)

/**
 * Everything the task's own sections render.
 *
 * A narrow contract: the sections read only the values they draw. The editor host
 * owns the coordinator, the attachment integration and the sheet lifecycle; they do
 * not leak through here.
 */
internal data class TaskDetailSectionsModel(
    val taskId: TaskId,
    val relations: TaskDetailRelations,
    val visibleProperties: ImmutableSet<TaskOptionalProperty>,
    val expandedProperties: ImmutableSet<TaskOptionalProperty>,
    val tags: ImmutableList<Tag>,
    val recurrence: RecurrenceSpec?,
    val dueDate: LocalDate?,
    val checklist: ImmutableList<ChecklistItem>,
    val subtasks: ImmutableList<Task>,
    val attachments: ImmutableList<Attachment>,
    val linkedNotes: ImmutableList<Note>,
    val linkedTasks: ImmutableList<Task>,
    val seriesMembers: ImmutableList<Task>,
    val timeSlotState: TaskTimeSlotState,
    val logbookEntries: ImmutableList<LogbookEntry>,
    val now: Instant,
)

/**
 * Every user action the task's own sections invoke.
 *
 * Plain callbacks — no coordinator, no ViewModel, no sheet state. The host wires
 * each one to the owner that performs it.
 */
internal data class TaskDetailSectionsActions(
    val onShowRelationsSheet: () -> Unit,
    val onSetDependencyRelations: (Map<TaskId, DependencyVerb>) -> Unit,
    val onOpenTask: (TaskId) -> Unit,
    val onRemoveTag: (TagId) -> Unit,
    val onToggleChecklistItem: (ChecklistItem) -> Unit,
    val onDeleteChecklistItem: (ChecklistItemId) -> Unit,
    val onAddChecklistItem: (String) -> Unit,
    val onMoveChecklistItem: (ChecklistItemId, ChecklistMove) -> Unit,
    val onToggleSubtask: (Task) -> Unit,
    val onDeleteSubtask: (Task) -> Unit,
    val onAddSubtask: (String) -> Unit,
    val onMoveSubtask: (Task, ChecklistMove) -> Unit,
    val onShowAttachmentsSheet: () -> Unit,
    val onDeleteAttachment: (AttachmentId) -> Unit,
    val onOpenAttachment: (AttachmentId) -> Unit,
    val onOpenNote: (NoteId) -> Unit,
    val onCreateNoteForTask: (TaskId) -> Unit,
    val onApplyToAllOccurrences: () -> Unit,
    val onDetachFromSeries: () -> Unit,
    val onDeleteSeries: () -> Unit,
    val onStartTimeTracking: () -> Unit,
    val onStopTimeTracking: () -> Unit,
    val onShowTimeEntrySheet: () -> Unit,
    val onToggleSection: (TaskOptionalProperty) -> Unit,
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
internal fun TaskDetailSections(
    model: TaskDetailSectionsModel,
    actions: TaskDetailSectionsActions,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TaskDetailRelationSections(model, actions)
        TaskDetailTaskSections(model, actions)
        TaskDetailAttachmentSection(model, actions)
        TaskDetailFooterSections(model, actions)
    }
}

/**
 * The sections that name what the task is related to: the related tasks, the
 * tags and the recurrence.
 */
@Composable
private fun TaskDetailRelationSections(
    model: TaskDetailSectionsModel,
    actions: TaskDetailSectionsActions,
) {
    if (TaskOptionalProperty.RelatedTasks in model.visibleProperties) {
        RelatedTasksSection(
            items = model.relations.items,
            onAdd = actions.onShowRelationsSheet,
            onRemove = { id ->
                actions.onSetDependencyRelations(model.relations.current - id)
            },
            onOpen = actions.onOpenTask,
            expanded = TaskOptionalProperty.RelatedTasks in model.expandedProperties,
            onToggleExpanded = { actions.onToggleSection(TaskOptionalProperty.RelatedTasks) },
        )
    }
    TaskDetailTagsSection(
        tags = model.tags,
        onDeleteTag = actions.onRemoveTag,
    )
    val recurrence = model.recurrence
    if (recurrence != null) {
        TaskDetailRecurrenceSection(
            recurrence = recurrence,
            // The rule hangs on the task's due date when its base says so, and
            // then the sentence says when the series starts.
            dueDate = model.dueDate,
        )
    }
}

/**
 * The sections that hold the task's own work: the checklist and the subtasks.
 */
@Composable
private fun TaskDetailTaskSections(
    model: TaskDetailSectionsModel,
    actions: TaskDetailSectionsActions,
) {
    TaskDetailChecklistSection(
        checklist = model.checklist,
        onToggle = actions.onToggleChecklistItem,
        onDelete = actions.onDeleteChecklistItem,
        // The add-row lives in the section itself, so a checklist item is
        // created from the task screen without a sheet opening.
        onAddItem = actions.onAddChecklistItem,
        expanded = TaskOptionalProperty.Checklist in model.expandedProperties,
        onToggleExpanded = { actions.onToggleSection(TaskOptionalProperty.Checklist) },
        onMove = actions.onMoveChecklistItem,
    )
    SubtasksSection(
        subtasks = model.subtasks,
        onToggle = actions.onToggleSubtask,
        onDelete = actions.onDeleteSubtask,
        onOpen = { actions.onOpenTask(it.id) },
        onAddSubtask = actions.onAddSubtask,
        onMove = actions.onMoveSubtask,
        expanded = TaskOptionalProperty.Subtasks in model.expandedProperties,
        onToggleExpanded = { actions.onToggleSection(TaskOptionalProperty.Subtasks) },
    )
}

/**
 * The section that holds the files of the task.
 */
@Composable
private fun TaskDetailAttachmentSection(
    model: TaskDetailSectionsModel,
    actions: TaskDetailSectionsActions,
) {
    // Drawn only when the task has attachments or the user has asked for the
    // section. The add-row is inside it, so the section is where the first file
    // is attached from.
    if (TaskOptionalProperty.Attachments in model.visibleProperties) {
        TaskDetailAttachmentsSection(
            attachments = remember(model.attachments) { model.attachments.toImmutableList() },
            onOpenAttachments = actions.onShowAttachmentsSheet,
            onDelete = actions.onDeleteAttachment,
            onOpen = actions.onOpenAttachment,
            expanded = TaskOptionalProperty.Attachments in model.expandedProperties,
            onToggleExpanded = { actions.onToggleSection(TaskOptionalProperty.Attachments) },
        )
    }
}

/**
 * The sections that tell what happened to the task: the backlinks, the series
 * card, the timer and the logbook.
 */
@Composable
private fun TaskDetailFooterSections(
    model: TaskDetailSectionsModel,
    actions: TaskDetailSectionsActions,
) {
    if (model.linkedNotes.isNotEmpty() || model.linkedTasks.isNotEmpty()) {
        LinkedBacklinksCard(
            linkedNotes = model.linkedNotes,
            linkedTasks = model.linkedTasks,
            onOpenNote = actions.onOpenNote,
            onOpenTask = actions.onOpenTask,
        )
    }
    // The series card. Rendered only for a task that belongs to one: a task
    // that stands alone has nothing to say about other occurrences.
    TaskSeriesCard(
        members = model.seriesMembers,
        onOpenMember = actions.onOpenTask,
        onApplyToAll = actions.onApplyToAllOccurrences,
        onDetach = actions.onDetachFromSeries,
        onDeleteSeries = actions.onDeleteSeries,
    )
    if (TaskOptionalProperty.TimeTracking in model.visibleProperties) {
        TimeTrackingSection(
            state = model.timeSlotState,
            onStart = actions.onStartTimeTracking,
            onStop = actions.onStopTimeTracking,
            onAddManual = actions.onShowTimeEntrySheet,
            expanded = TaskOptionalProperty.TimeTracking in model.expandedProperties,
            onToggleExpanded = { actions.onToggleSection(TaskOptionalProperty.TimeTracking) },
        )
    }
    if (TaskOptionalProperty.Logbook in model.visibleProperties) {
        LogbookSection(
            entries = model.logbookEntries,
            onOpenNote = actions.onOpenNote,
            onAddNote = actions.onCreateNoteForTask,
            currentTaskId = model.taskId,
            now = model.now,
            expanded = TaskOptionalProperty.Logbook in model.expandedProperties,
            onToggleExpanded = { actions.onToggleSection(TaskOptionalProperty.Logbook) },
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
