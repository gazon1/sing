package com.singularity.todo.feature.tasks.presentation.screen

import com.singularity.todo.core.attachments.Attachment
import com.singularity.todo.feature.attachments.AttachmentsIntent
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import com.singularity.todo.feature.tasks.domain.state.TaskEditorSheet
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskOptionalProperty
import com.singularity.todo.feature.tasks.presentation.nav.TasksNavigator
import com.singularity.todo.feature.tasks.presentation.state.TaskDetailUi
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableSet
import kotlin.time.Instant

/**
 * Projects the loaded task into the values the task's own sections read.
 *
 * Pure mapping: no coordinator, no ViewModel, no navigation. The editor host owns
 * the integrations; this owns only the projection, so the mapping can be checked
 * without a composition.
 */
internal fun taskDetailSectionsModel(
    ui: TaskDetailUi,
    relations: TaskDetailRelations,
    visibleProperties: Set<TaskOptionalProperty>,
    expandedProperties: Set<TaskOptionalProperty>,
    attachments: List<Attachment>,
    now: Instant,
): TaskDetailSectionsModel =
    TaskDetailSectionsModel(
        taskId = ui.task.id,
        relations = relations,
        visibleProperties = visibleProperties.toImmutableSet(),
        expandedProperties = expandedProperties.toImmutableSet(),
        tags = ui.tags,
        recurrence = ui.task.recurrence,
        dueDate = ui.task.dueDate,
        checklist = ui.checklist,
        subtasks = ui.subtasks,
        attachments = attachments.toImmutableList(),
        linkedNotes = ui.linkedNotes,
        linkedTasks = ui.linkedTasks,
        seriesMembers = ui.seriesMembers,
        timeSlotState = ui.timeSlotState,
        logbookEntries = ui.logbookEntries,
        now = now,
    )

/**
 * Binds the sections' actions to the owners that perform them.
 *
 * The sections never see the coordinator or the attachments ViewModel: they see
 * these callbacks, and the host decides who answers them. Every action is bound
 * here, so a wrong intent or a lost identifier is a mistake of this one function.
 */
internal fun taskDetailSectionsActions(
    onIntent: (TaskDetailIntent.Domain) -> Unit,
    onAttachmentIntent: (AttachmentsIntent) -> Unit,
    showSheet: (TaskEditorSheet) -> Unit,
    navigator: TasksNavigator,
    onShowTimeEntrySheet: () -> Unit,
    onToggleSection: (TaskOptionalProperty) -> Unit,
): TaskDetailSectionsActions =
    TaskDetailSectionsActions(
        onShowRelationsSheet = { showSheet(TaskEditorSheet.Dependencies) },
        onSetDependencyRelations = {
            onIntent(TaskDetailIntent.Domain.SetDependencyRelations(it))
        },
        onOpenTask = { navigator.openDetail(it) },
        onRemoveTag = { onIntent(TaskDetailIntent.Domain.RemoveTag(it)) },
        onToggleChecklistItem = { onIntent(TaskDetailIntent.Domain.ToggleChecklistItem(it)) },
        onDeleteChecklistItem = { onIntent(TaskDetailIntent.Domain.DeleteChecklistItem(it)) },
        onAddChecklistItem = { onIntent(TaskDetailIntent.Domain.AddChecklistItem(it)) },
        onMoveChecklistItem = { id, direction ->
            onIntent(TaskDetailIntent.Domain.MoveChecklistItem(id, direction))
        },
        onToggleSubtask = { onIntent(TaskDetailIntent.Domain.ToggleSubtask(it)) },
        onDeleteSubtask = { onIntent(TaskDetailIntent.Domain.DeleteSubtask(it)) },
        onAddSubtask = { onIntent(TaskDetailIntent.Domain.AddSubtask(it)) },
        onMoveSubtask = { task, direction ->
            onIntent(TaskDetailIntent.Domain.MoveSubtask(task.id, direction))
        },
        onShowAttachmentsSheet = { showSheet(TaskEditorSheet.Attachments) },
        onDeleteAttachment = { onAttachmentIntent(AttachmentsIntent.Delete(it)) },
        onOpenAttachment = { navigator.openAttachment(it) },
        onOpenNote = { navigator.openNote(it) },
        onCreateNoteForTask = { navigator.openCreateNote(it) },
        onApplyToAllOccurrences = {
            onIntent(TaskDetailIntent.Domain.ApplyToAllOccurrences)
        },
        onDetachFromSeries = { onIntent(TaskDetailIntent.Domain.DetachFromSeries) },
        onDeleteSeries = { onIntent(TaskDetailIntent.Domain.DeleteSeries) },
        onStartTimeTracking = { onIntent(TaskDetailIntent.Domain.Start) },
        onStopTimeTracking = { onIntent(TaskDetailIntent.Domain.Stop) },
        onShowTimeEntrySheet = onShowTimeEntrySheet,
        onToggleSection = onToggleSection,
    )
