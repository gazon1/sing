package com.singularity.todo.feature.tasks.presentation.screen

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.singularity.todo.core.attachments.Attachment
import com.singularity.todo.core.files.FilePickPurpose
import com.singularity.todo.core.files.rememberAppFilePicker
import com.singularity.todo.core.linkpreview.LinkPreviewState
import com.singularity.todo.core.notifications.NotificationPermissionRequester
import com.singularity.todo.core.notifications.NotificationSettingsPort
import com.singularity.todo.core.notifications.rememberNotificationPermissionRequester
import com.singularity.todo.core.platform.TimeZoneProvider
import com.singularity.todo.core.ui.components.Notification
import com.singularity.todo.core.ui.components.OverlayState
import com.singularity.todo.core.ui.components.TaggedSnackbarHost
import com.singularity.todo.core.ui.components.localizedShortDateWithYear
import com.singularity.todo.core.ui.linkpreview.LinkPreview
import com.singularity.todo.core.ui.textfields.TextFieldFlush
import com.singularity.todo.feature.attachments.AttachmentsIntent
import com.singularity.todo.feature.attachments.AttachmentsUiEvent
import com.singularity.todo.feature.attachments.AttachmentsViewModel
import com.singularity.todo.feature.search.domain.port.InternalLinkRepository
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskWorkflowState
import com.singularity.todo.feature.tasks.domain.state.TaskDetailExtras
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import com.singularity.todo.feature.tasks.domain.state.TaskEditorSheet
import com.singularity.todo.feature.tasks.domain.state.TaskTitleValidation
import com.singularity.todo.feature.tasks.presentation.components.detail.RelatedTaskItemUi
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskEditorContent
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskOptionalProperty
import com.singularity.todo.feature.tasks.presentation.components.detail.hiddenOptionalProperties
import com.singularity.todo.feature.tasks.presentation.components.detail.rememberSavedOptionalProperties
import com.singularity.todo.feature.tasks.presentation.nav.LocalTasksNavigator
import com.singularity.todo.feature.tasks.presentation.state.TaskDetailUi
import com.singularity.todo.feature.tasks.presentation.state.TaskDetailUiState
import com.singularity.todo.feature.tasks.presentation.viewmodel.TaskDetailCoordinator
import com.singularity.todo.feature.timetracking.domain.model.hasTrackedTime
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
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

    // The handles the fields' push is asked through.
    //
    // The editor owns the fields, but the back button owns the flush: the bridge
    // pushes the field's text upstream a beat after the keystroke, so a back that
    // navigates right away would write the text from before the last keystroke.
    // The handle is how the back asks for that push *now*.
    val titleFlush = remember { TextFieldFlush() }
    val descriptionFlush = remember { TextFieldFlush() }
    val scope = rememberCoroutineScope()
    val navigator = LocalTasksNavigator.current

    // The back the person asked for: the draft is written, and the screen is left
    // only once the write landed.
    //
    // The write rides the writer's scope, so awaiting it does not make this screen
    // its owner. A refused write leaves the person on the screen, where the error
    // can be read, and the next back tries again — the draft is still there.
    val flushAndGoBack: () -> Unit = {
        titleFlush.flush()
        descriptionFlush.flush()
        scope.launch {
            if (coordinator.flushDraft().await().isSuccess) {
                navigator.back()
            }
        }
    }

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
            LinkPreview(
                state = preview,
                onHide = { coordinator.onIntent(TaskDetailIntent.Domain.HideLinkPreview) },
            )
        },
        callbacks = taskDetailEditorCallbacks(editorState, banner, onBack = flushAndGoBack),
        // The handles the back asks through: the last keystroke has to reach the
        // draft before the draft is written.
        titleFlush = titleFlush,
        descriptionFlush = descriptionFlush,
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
    val sheets: OverlayState<TaskEditorSheet>,
    val now: Instant,
    val timeZone: TimeZone,
    val notificationPermission: NotificationPermissionRequester,
    val notificationSettings: NotificationSettingsPort,
    val attachments: ImmutableList<Attachment>,
    val pickAttachment: () -> Unit,
    val internalLinkRepo: InternalLinkRepository,
    val visibleProperties: ImmutableSet<TaskOptionalProperty>,
    val hiddenProperties: ImmutableList<TaskOptionalProperty>,
    val expandedProperties: ImmutableSet<TaskOptionalProperty>,
    val relations: TaskDetailRelations,
    val onToggleSection: (TaskOptionalProperty) -> Unit,
    val onMoreParameterSelected: (TaskOptionalProperty) -> Unit,
    val onAskAi: () -> Unit,
    val onShowTimeEntrySheet: () -> Unit,
    val attachmentsVm: AttachmentsViewModel,
    val sectionsModel: TaskDetailSectionsModel,
    val sectionsActions: TaskDetailSectionsActions,
)

/**
 * Which of the optional properties are on the screen, and which of them are open.
 *
 * The collections are persistent: the composable that hands them over must be
 * able to skip itself, and only a persistent collection lets the Compose
 * compiler decide that.
 */
internal data class TaskDetailVisibility(
    val visibleProperties: ImmutableSet<TaskOptionalProperty>,
    val hiddenProperties: ImmutableList<TaskOptionalProperty>,
    val expandedProperties: ImmutableSet<TaskOptionalProperty>,
)

/**
 * The screen state of the optional sections: which properties the user has
 * revealed, and which of the revealed ones are open.
 */
internal data class TaskDetailPropertyToggles(
    val revealedProperties: Set<TaskOptionalProperty>,
    val expandedProperties: Set<TaskOptionalProperty>,
    val onToggleSection: (TaskOptionalProperty) -> Unit,
    val onMoreParameterSelected: (TaskOptionalProperty) -> Unit,
)

@Composable
private fun rememberTaskDetailPropertyToggles(taskId: TaskId): TaskDetailPropertyToggles {
    // The properties the user has added through the `+ Ещё` sheet, and the
    // sections that are open. Both are screen state, not task state: saved so a
    // rotation does not drop what the user just revealed.
    var revealedProperties by rememberSavedOptionalProperties(taskId)
    var expandedProperties by rememberSavedOptionalProperties(taskId)

    val onToggleSection: (TaskOptionalProperty) -> Unit = { property ->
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

    return TaskDetailPropertyToggles(
        revealedProperties = revealedProperties,
        expandedProperties = expandedProperties,
        onToggleSection = onToggleSection,
        onMoreParameterSelected = onMoreParameterSelected,
    )
}

/**
 * One owner for visibility: a section with content is on the screen, the
 * `+ Ещё` sheet offers exactly the ones that are not.
 *
 * The collections are built here rather than in the composable, so the
 * composable hands over the very instance it owns.
 */
private fun taskDetailVisibility(
    hasContent: Set<TaskOptionalProperty>,
    revealed: Set<TaskOptionalProperty>,
    expanded: Set<TaskOptionalProperty>,
): TaskDetailVisibility {
    val hidden = hiddenOptionalProperties(hasContent = hasContent, revealed = revealed).toImmutableList()
    val visible = (TaskOptionalProperty.entries.toSet() - hidden.toSet()).toImmutableSet()
    return TaskDetailVisibility(
        visibleProperties = visible,
        hiddenProperties = hidden,
        expandedProperties = expanded.toImmutableSet(),
    )
}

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
    val attachmentsState by attachmentsVm.state.collectAsStateWithLifecycle()
    val attachments = attachmentsState.attachments
    TaskDetailAttachmentEvents(attachmentsVm = attachmentsVm, notifications = context.notifications)
    val pickAttachment = rememberAttachmentPicker(attachmentsVm = attachmentsVm, taskId = ui.task.id)

    val toggles = rememberTaskDetailPropertyToggles(ui.task.id)
    val relations = rememberTaskRelations(ui)

    val visibility =
        taskDetailVisibility(
            hasContent = propertiesWithContent(ui, attachments, relations.items),
            revealed = toggles.revealedProperties,
            expanded = toggles.expandedProperties,
        )

    val timeZone: TimeZone = koinInject<TimeZoneProvider>().current()
    val notificationPermission = rememberNotificationPermissionRequester()
    val notificationSettings: NotificationSettingsPort = koinInject()
    val internalLinkRepo: InternalLinkRepository = koinInject()

    val sectionAttachments = remember(attachments) { attachments.toImmutableList() }
    val sectionsModel =
        taskDetailSectionsModel(
            ui = ui,
            relations = relations,
            visibleProperties = visibility.visibleProperties,
            expandedProperties = visibility.expandedProperties,
            attachments = sectionAttachments,
            now = context.now,
        )
    val sectionsActions =
        taskDetailSectionsActions(
            onIntent = { coordinator.onIntent(it) },
            onAttachmentIntent = { attachmentsVm.onIntent(it) },
            showSheet = { context.sheets.show(it) },
            navigator = navigator,
            onShowTimeEntrySheet = overlays.onShowTimeEntrySheet,
            onToggleSection = toggles.onToggleSection,
        )

    return TaskDetailEditorState(
        ui = ui,
        coordinator = coordinator,
        sheets = context.sheets,
        now = context.now,
        timeZone = timeZone,
        notificationPermission = notificationPermission,
        notificationSettings = notificationSettings,
        attachments = sectionAttachments,
        pickAttachment = pickAttachment,
        internalLinkRepo = internalLinkRepo,
        visibleProperties = visibility.visibleProperties,
        hiddenProperties = visibility.hiddenProperties,
        expandedProperties = visibility.expandedProperties,
        relations = relations,
        onToggleSection = toggles.onToggleSection,
        onMoreParameterSelected = toggles.onMoreParameterSelected,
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
