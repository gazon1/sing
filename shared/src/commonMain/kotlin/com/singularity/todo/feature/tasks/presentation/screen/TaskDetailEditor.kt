package com.singularity.todo.feature.tasks.presentation.screen

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.singularity.todo.core.attachments.Attachment
import com.singularity.todo.core.files.FilePickPurpose
import com.singularity.todo.core.files.rememberAppFilePicker
import com.singularity.todo.core.linkpreview.LinkPreviewState
import com.singularity.todo.core.linkpreview.PreviewUrls
import com.singularity.todo.core.notifications.NotificationPermissionRequester
import com.singularity.todo.core.notifications.NotificationSettingsPort
import com.singularity.todo.core.notifications.rememberNotificationPermissionRequester
import com.singularity.todo.core.platform.TimeZoneProvider
import com.singularity.todo.core.reminders.ReminderOffsetState
import com.singularity.todo.core.search.SearchMode
import com.singularity.todo.core.ui.components.DialogState
import com.singularity.todo.core.ui.components.Notification
import com.singularity.todo.core.ui.components.TaggedSnackbarHost
import com.singularity.todo.core.ui.components.localizedShortDateWithYear
import com.singularity.todo.feature.attachments.AttachmentsIntent
import com.singularity.todo.feature.attachments.AttachmentsUiEvent
import com.singularity.todo.feature.attachments.AttachmentsViewModel
import com.singularity.todo.feature.search.domain.port.InternalLinkRepository
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.state.TaskDetailExtras
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import com.singularity.todo.feature.tasks.domain.state.TaskEditorSheet
import com.singularity.todo.feature.tasks.domain.state.TaskTitleValidation
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskEditorContent
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskLinkPreview
import com.singularity.todo.feature.tasks.presentation.components.detail.RelatedTaskItemUi
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskOptionalProperty
import com.singularity.todo.feature.tasks.presentation.components.detail.hiddenOptionalProperties
import com.singularity.todo.feature.tasks.presentation.components.detail.rememberSavedOptionalProperties
import com.singularity.todo.feature.tasks.presentation.nav.LocalTasksNavigator
import com.singularity.todo.feature.tasks.presentation.state.TaskDetailUi
import com.singularity.todo.feature.tasks.presentation.state.TaskDetailUiState
import com.singularity.todo.feature.tasks.presentation.viewmodel.TaskDetailCoordinator
import com.singularity.todo.feature.tasks.domain.model.TaskWorkflowState
import com.singularity.todo.feature.timetracking.domain.model.hasTrackedTime
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.channels.Channel
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.completed_on
import kotlin.time.Instant

// ─── The editor ──────────────────────────────────────────────────────────────

/**
 * The editor of the loaded task: the hero, the attribute rows and the two slots
 * that carry the task's own content.
 */
@Composable
internal fun TaskDetailEditor(
    state: TaskDetailUiState.Loaded,
    context: TaskDetailContext,
    overlays: TaskDetailOverlays,
    banner: (@Composable () -> Unit)?,
) {
    val editorState =
        rememberTaskDetailEditorState(
            state = state,
            context = context,
            overlays = overlays,
        )
    val ui = editorState.ui
    val coordinator = editorState.coordinator
    TaskEditorContent(
        model = taskDetailEditorModel(editorState),
        titleSource = ui.titleSource,
        // Nothing under the field until the title has been edited — a
        // task that arrived with a valid title is not an edit in progress,
        // and opening it must not paint a red message. A task that arrived
        // with a blank title keeps the message: the title is still invalid,
        // and hiding it would hide why the autosave refuses the write.
        titleError =
            TaskTitleValidation
                .error(ui.titleDraft.value)
                .takeIf { ui.task.title.isBlank() || ui.titleDraft.value != ui.task.title },
        descriptionSource = ui.descriptionSource,
        savedVisible = context.savedPill.visible,
        onTitleChange = { coordinator.onIntent(TaskDetailIntent.Domain.TitleChanged(it)) },
        onDescriptionChange = {
            coordinator.onIntent(TaskDetailIntent.Domain.DescriptionChanged(it))
        },
        // The preview of the address in the title.
        //
        // The refresh is keyed by the address, not fired unconditionally:
        // `LaunchedEffect` re-runs when the key changes, and the cache
        // answers a fresh entry without a request — so opening the task
        // once costs one fetch, and editing the title costs one per
        // *different* address. Nothing is fetched on recomposition.
        heroExtra = {
            val preview =
                when (val ex = state.extras) {
                    is TaskDetailExtras.Unresolved -> LinkPreviewState.None
                    is TaskDetailExtras.Ready -> ex.linkPreview
                }
            val url = remember(ui.titleDraft.value) { taskDetailLinkPreviewUrl(ui.titleDraft.value) }
            LaunchedEffect(url) {
                if (url != null) {
                    coordinator.onIntent(TaskDetailIntent.Domain.RefreshLinkPreview)
                }
            }
            TaskLinkPreview(
                state = preview,
                onHide = { coordinator.onIntent(TaskDetailIntent.Domain.HideLinkPreview) },
            )
        },
        callbacks = taskDetailEditorCallbacks(editorState, banner),
        isCompleted = ui.task.isCompleted,
        // A finished task says when it finished, in words. The date
        // comes from the task's own `completedAt` — there is no other
        // copy of it, and the screen does not invent one.
        completedLabel =
            ui.task.completedAt?.let {
                stringResource(
                    Res.string.completed_on,
                    localizedShortDateWithYear(it.toLocalDateTime(editorState.timeZone).date),
                )
            },
        barTitle = ui.task.title.ifBlank { null },
        now = context.now,
        // The state the rows open their sheets through. The editor renders
        // the sheets from the same state, so the row that opens one and the
        // host that shows it are looking at one thing.
        sheets = context.sheets,
        // The detail lists its attachments under the fields, the way
        // it lists its checklist items — so no card here. The sheet
        // is opened from that list instead, and the callbacks the
        // sheet needs travel with the bundle, not with the card.
        showAttachmentsRow = false,
        snackbarHost = { TaggedSnackbarHost(context.snackbarHostState) },
    )
}

/**
 * Everything the task-detail editor needs to render the attribute rows and wire
 * the sections slot.
 *
 * The sections get their own narrow contracts ([TaskDetailSectionsModel] and
 * [TaskDetailSectionsActions]) built at the boundary — this state keeps the
 * coordinator, attachments integration and sheet lifecycle out of section code.
 */
internal data class TaskDetailEditorState(
    val ui: TaskDetailUi,
    val coordinator: TaskDetailCoordinator,
    val sheets: DialogState<TaskEditorSheet>,
    val now: Instant,
    val timeZone: TimeZone,
    val notificationPermission: NotificationPermissionRequester,
    val notificationSettings: NotificationSettingsPort,
    val attachments: List<Attachment>,
    val pickAttachment: () -> Unit,
    val internalLinkRepo: InternalLinkRepository,
    val visibleProperties: Set<TaskOptionalProperty>,
    val hiddenProperties: List<TaskOptionalProperty>,
    val expandedProperties: Set<TaskOptionalProperty>,
    val relations: TaskDetailRelations,
    val onToggleSection: (TaskOptionalProperty) -> Unit,
    val onMoreParameterSelected: (TaskOptionalProperty) -> Unit,
    val onAskAi: () -> Unit,
    val onShowTimeEntrySheet: () -> Unit,
    val attachmentsVm: AttachmentsViewModel,
    val sectionsModel: TaskDetailSectionsModel,
    val sectionsActions: TaskDetailSectionsActions,
)

@Composable
private fun rememberTaskDetailEditorState(
    state: TaskDetailUiState.Loaded,
    context: TaskDetailContext,
    overlays: TaskDetailOverlays,
): TaskDetailEditorState {
    val ui = state.ui
    val coordinator = context.coordinator
    val navigator = LocalTasksNavigator.current

    // The attachments of the task, and the undo offers their deletions make.
    val attachmentsVm: AttachmentsViewModel = koinViewModel { parametersOf(ui.task.id) }
    val attachments by attachmentsVm.attachments.collectAsStateWithLifecycle()
    TaskDetailAttachmentEvents(attachmentsVm = attachmentsVm, notifications = context.notifications)
    val pickAttachment = rememberAttachmentPicker(attachmentsVm = attachmentsVm, taskId = ui.task.id)

    // The properties the user has added through the `+ Ещё` sheet, and the
    // sections that are open. Both are screen state, not task state: saved so a
    // rotation does not drop what the user just revealed.
    var revealedProperties by rememberSavedOptionalProperties(ui.task.id)
    var expandedProperties by rememberSavedOptionalProperties(ui.task.id)

    val toggleSection: (TaskOptionalProperty) -> Unit = { property ->
        expandedProperties = expandedProperties.toggled(property)
    }

    // Picking a property puts it on the screen and opens it. A sheet that
    // opened on top of the picker would be the wrong sheet, so nothing opens
    // by itself here; WorkflowState is a row, not a section.
    val onMoreParameterSelected: (TaskOptionalProperty) -> Unit = { property ->
        revealedProperties = revealedProperties + property
        if (property != TaskOptionalProperty.WorkflowState) {
            expandedProperties = expandedProperties + property
        }
    }

    val relations = rememberTaskRelations(ui)

    // One owner for visibility: a section with content is on the screen, the
    // `+ Ещё` sheet offers exactly the ones that are not.
    val hiddenProperties =
        hiddenOptionalProperties(
            hasContent = propertiesWithContent(ui, attachments, relations.items),
            revealed = revealedProperties,
        )
    val visibleProperties = TaskOptionalProperty.entries.toSet() - hiddenProperties.toSet()

    val timeZone: TimeZone = koinInject<TimeZoneProvider>().current()
    val notificationPermission = rememberNotificationPermissionRequester()
    val notificationSettings: NotificationSettingsPort = koinInject()
    val internalLinkRepo: InternalLinkRepository = koinInject()

    val sectionAttachments = remember(attachments) { attachments.toImmutableList() }
    val sectionsModel =
        TaskDetailSectionsModel(
            taskId = ui.task.id,
            relations = relations,
            visibleProperties = visibleProperties,
            expandedProperties = expandedProperties,
            tags = ui.tags,
            recurrence = ui.task.recurrence,
            dueDate = ui.task.dueDate,
            checklist = ui.checklist,
            subtasks = ui.subtasks,
            attachments = sectionAttachments,
            linkedNotes = ui.linkedNotes,
            linkedTasks = ui.linkedTasks,
            seriesMembers = ui.seriesMembers,
            timeSlotState = ui.timeSlotState,
            logbookEntries = ui.logbookEntries,
            now = context.now,
        )
    val sectionsActions =
        TaskDetailSectionsActions(
            onShowRelationsSheet = { context.sheets.show(TaskEditorSheet.Dependencies) },
            onSetDependencyRelations = {
                coordinator.onIntent(TaskDetailIntent.Domain.SetDependencyRelations(it))
            },
            onOpenTask = { navigator.openDetail(it) },
            onRemoveTag = { coordinator.onIntent(TaskDetailIntent.Domain.RemoveTag(it)) },
            onToggleChecklistItem = {
                coordinator.onIntent(TaskDetailIntent.Domain.ToggleChecklistItem(it))
            },
            onDeleteChecklistItem = {
                coordinator.onIntent(TaskDetailIntent.Domain.DeleteChecklistItem(it))
            },
            onAddChecklistItem = {
                coordinator.onIntent(TaskDetailIntent.Domain.AddChecklistItem(it))
            },
            onMoveChecklistItem = { id, direction ->
                coordinator.onIntent(TaskDetailIntent.Domain.MoveChecklistItem(id, direction))
            },
            onToggleSubtask = { coordinator.onIntent(TaskDetailIntent.Domain.ToggleSubtask(it)) },
            onDeleteSubtask = { coordinator.onIntent(TaskDetailIntent.Domain.DeleteSubtask(it)) },
            onAddSubtask = { coordinator.onIntent(TaskDetailIntent.Domain.AddSubtask(it)) },
            onMoveSubtask = { task, direction ->
                coordinator.onIntent(TaskDetailIntent.Domain.MoveSubtask(task.id, direction))
            },
            onShowAttachmentsSheet = { context.sheets.show(TaskEditorSheet.Attachments) },
            onDeleteAttachment = { attachmentsVm.onIntent(AttachmentsIntent.Delete(it)) },
            onOpenAttachment = { navigator.openAttachment(it) },
            onOpenNote = { navigator.openNote(it) },
            onCreateNoteForTask = { navigator.openCreateNote(it) },
            onApplyToAllOccurrences = {
                coordinator.onIntent(TaskDetailIntent.Domain.ApplyToAllOccurrences)
            },
            onDetachFromSeries = { coordinator.onIntent(TaskDetailIntent.Domain.DetachFromSeries) },
            onDeleteSeries = { coordinator.onIntent(TaskDetailIntent.Domain.DeleteSeries) },
            onStartTimeTracking = { coordinator.onIntent(TaskDetailIntent.Domain.Start) },
            onStopTimeTracking = { coordinator.onIntent(TaskDetailIntent.Domain.Stop) },
            onShowTimeEntrySheet = overlays.onShowTimeEntrySheet,
            onToggleSection = toggleSection,
        )

    return TaskDetailEditorState(
        ui = ui,
        coordinator = coordinator,
        sheets = context.sheets,
        now = context.now,
        timeZone = timeZone,
        notificationPermission = notificationPermission,
        notificationSettings = notificationSettings,
        attachments = attachments,
        pickAttachment = pickAttachment,
        internalLinkRepo = internalLinkRepo,
        visibleProperties = visibleProperties,
        hiddenProperties = hiddenProperties,
        expandedProperties = expandedProperties,
        relations = relations,
        onToggleSection = toggleSection,
        onMoreParameterSelected = onMoreParameterSelected,
        onAskAi = overlays.onShowAiSheet,
        onShowTimeEntrySheet = overlays.onShowTimeEntrySheet,
        attachmentsVm = attachmentsVm,
        sectionsModel = sectionsModel,
        sectionsActions = sectionsActions,
    )
}

/**
 * The attach-file entry point.
 *
 * Declared here rather than inside the attachments card so the launcher
 * survives recomposition with the same identity, and so the card stays a
 * presentational component.
 */
@Composable
private fun rememberAttachmentPicker(
    attachmentsVm: AttachmentsViewModel,
    taskId: TaskId,
): () -> Unit =
    rememberAppFilePicker(FilePickPurpose.Attachment) { picked ->
        if (picked != null) {
            attachmentsVm.onIntent(
                AttachmentsIntent.SaveFile(
                    sourcePath = picked.path,
                    mimeType = picked.mimeType,
                    taskId = taskId,
                ),
            )
        }
    }

/**
 * A property that is open becomes closed, and a closed one becomes open.
 */
private fun Set<TaskOptionalProperty>.toggled(property: TaskOptionalProperty): Set<TaskOptionalProperty> =
    if (property in this) this - property else this + property

/**
 * Which of the optional properties the task has something to show.
 */
private fun propertiesWithContent(
    ui: TaskDetailUi,
    attachments: List<Attachment>,
    relationItems: ImmutableList<RelatedTaskItemUi>,
): Set<TaskOptionalProperty> =
    buildSet {
        if (attachments.isNotEmpty()) add(TaskOptionalProperty.Attachments)
        if (ui.logbookEntries.isNotEmpty()) add(TaskOptionalProperty.Logbook)
        if (relationItems.isNotEmpty()) add(TaskOptionalProperty.RelatedTasks)
        if (ui.timeSlotState.hasTrackedTime) add(TaskOptionalProperty.TimeTracking)
        if (ui.task.workflowState != TaskWorkflowState.Open) {
            add(TaskOptionalProperty.WorkflowState)
        }
    }

/**
 * The undo offer of the attachments: the attachment is gone, and the person may
 * want it back.
 */
@Composable
private fun TaskDetailAttachmentEvents(
    attachmentsVm: AttachmentsViewModel,
    notifications: Channel<Notification>,
) {
    LaunchedEffect(attachmentsVm) {
        attachmentsVm.events.collect { event ->
            when (event) {
                is AttachmentsUiEvent.UndoDelete -> {
                    notifications.send(
                        Notification.Undo(
                            title = "Attachment deleted",
                            actionLabel = "Undo",
                            onAction = {
                                attachmentsVm.onIntent(
                                    AttachmentsIntent.RestoreAttachment(event.attachmentId),
                                )
                            },
                        ),
                    )
                }

                else -> {}
            }
        }
    }
}

// Task-detail model/callback projection lives in TaskDetailEditorProjection.kt.
