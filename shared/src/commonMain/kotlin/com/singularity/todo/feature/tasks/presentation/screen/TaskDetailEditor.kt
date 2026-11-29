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
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.components.DialogState
import com.singularity.todo.core.ui.components.Notification
import com.singularity.todo.core.ui.components.TaggedSnackbarHost
import com.singularity.todo.core.ui.components.localizedShortDateWithYear
import com.singularity.todo.core.ui.rich.LinkKind
import com.singularity.todo.core.ui.rich.LinkResult
import com.singularity.todo.feature.attachments.AttachmentsIntent
import com.singularity.todo.feature.attachments.AttachmentsUiEvent
import com.singularity.todo.feature.attachments.AttachmentsViewModel
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.search.domain.port.InternalLinkRepository
import com.singularity.todo.feature.tasks.domain.model.RecurrenceSpec
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskPriority
import com.singularity.todo.feature.tasks.domain.model.TaskWorkflowState
import com.singularity.todo.feature.tasks.domain.state.ScheduleChange
import com.singularity.todo.feature.tasks.domain.state.TaskDetailExtras
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import com.singularity.todo.feature.tasks.domain.state.TaskEditorSheet
import com.singularity.todo.feature.tasks.domain.state.TaskTitleValidation
import com.singularity.todo.feature.tasks.presentation.components.detail.AttachmentsCallbacks
import com.singularity.todo.feature.tasks.presentation.components.detail.DateRowCallbacks
import com.singularity.todo.feature.tasks.presentation.components.detail.DeadlineRowCallbacks
import com.singularity.todo.feature.tasks.presentation.components.detail.RelatedTaskItemUi
import com.singularity.todo.feature.tasks.presentation.components.detail.ReminderRowCallbacks
import com.singularity.todo.feature.tasks.presentation.components.detail.RowCallbacks
import com.singularity.todo.feature.tasks.presentation.components.detail.ScheduleCallbacks
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskEditorCallbacks
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskEditorContent
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskEditorMenuItem
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskEditorModel
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskLinkPreview
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskOptionalProperty
import com.singularity.todo.feature.tasks.presentation.components.detail.ToggleCallbacks
import com.singularity.todo.feature.tasks.presentation.components.detail.hiddenOptionalProperties
import com.singularity.todo.feature.tasks.presentation.components.detail.rememberSavedOptionalProperties
import com.singularity.todo.feature.tasks.presentation.nav.LocalTasksNavigator
import com.singularity.todo.feature.tasks.presentation.state.TaskDetailUi
import com.singularity.todo.feature.tasks.presentation.state.TaskDetailUiState
import com.singularity.todo.feature.tasks.presentation.viewmodel.TaskDetailCoordinator
import com.singularity.todo.feature.timetracking.domain.model.hasTrackedTime
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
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
import singularity_todo.shared.generated.resources.menu_archive
import singularity_todo.shared.generated.resources.menu_delete
import singularity_todo.shared.generated.resources.menu_restore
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
        model = taskEditorModel(editorState),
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
            val url = remember(ui.titleDraft.value) { PreviewUrls.primaryIn(ui.titleDraft.value) }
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
        callbacks = taskEditorCallbacks(editorState, banner),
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
 * Everything the editor and the task's own sections read.
 *
 * A parameter object rather than a dozen parameters: the model, the callbacks
 * and the sections all read the same screen state, and a list of parameters
 * would have to be threaded through three layers of the same values.
 */
internal data class TaskDetailEditorState(
    val ui: TaskDetailUi,
    val coordinator: TaskDetailCoordinator,
    val sheets: DialogState<TaskEditorSheet>,
    val now: Instant,
    val timeZone: TimeZone,
    val notificationPermission: NotificationPermissionRequester,
    val notificationSettings: NotificationSettingsPort,
    val attachmentsVm: AttachmentsViewModel,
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
)

@Composable
private fun rememberTaskDetailEditorState(
    state: TaskDetailUiState.Loaded,
    context: TaskDetailContext,
    overlays: TaskDetailOverlays,
): TaskDetailEditorState {
    val ui = state.ui
    val coordinator = context.coordinator

    // The attachments of the task, and the undo offers their deletions make.
    val attachmentsVm: AttachmentsViewModel = koinViewModel { parametersOf(ui.task.id) }
    val attachments by attachmentsVm.attachments.collectAsStateWithLifecycle()
    TaskDetailAttachmentEvents(attachmentsVm = attachmentsVm, notifications = context.notifications)
    val pickAttachment = rememberAttachmentPicker(attachmentsVm = attachmentsVm, taskId = ui.task.id)

    // The properties the user has added through the `+ Ещё` sheet,
    // and the sections that are open.
    //
    // Both are the screen's own state and not the task's: a section
    // that is open is a way of looking at the task, not a fact about
    // it, and nothing is written until the user writes something into
    // it.
    //
    // Saved, not merely remembered: a rotation rebuilds the
    // composition from nothing, and a screen that forgets what the
    // user just asked for takes the section away again — the one
    // thing the `+ Ещё` sheet promised.
    var revealedProperties by rememberSavedOptionalProperties(ui.task.id)
    var expandedProperties by rememberSavedOptionalProperties(ui.task.id)

    val toggleSection: (TaskOptionalProperty) -> Unit = { property ->
        expandedProperties = expandedProperties.toggled(property)
    }

    // The `+ Ещё` sheet.
    //
    // Picking a property puts it on the screen and opens
    // it. The sheet answers "what may I add to this
    // task", not "what is this task missing" — it
    // opens nothing by itself, because a sheet that
    // appears on top of the one the user just chose
    // is a sheet the user cannot tell apart from the
    // first.
    val onMoreParameterSelected: (TaskOptionalProperty) -> Unit = { property ->
        revealedProperties = revealedProperties + property
        if (property != TaskOptionalProperty.WorkflowState) {
            // The state is a row, not a section: it has
            // nothing to open.
            expandedProperties = expandedProperties + property
        }
    }

    val relations = rememberTaskRelations(ui)

    // Which of the optional properties the task has something to
    // show, and which of them are therefore on the screen.
    //
    // One owner for the rule: a section with nothing in it is not
    // drawn, and the `+ Ещё` sheet offers exactly the ones that are
    // not drawn. Two owners would let the sheet offer a section
    // that is on the screen, or hide one that is.
    val hiddenProperties =
        hiddenOptionalProperties(
            hasContent = propertiesWithContent(ui, attachments, relations.items),
            revealed = revealedProperties,
        )
    val visibleProperties = TaskOptionalProperty.entries.toSet() - hiddenProperties.toSet()

    // The zone the completion date is rendered in. The injected provider,
    // not `TimeZone.currentSystemDefault()`: the port is what the rest of
    // the app reads "today" through, so a screen that reached past it
    // would disagree with them on a simulated clock.
    val timeZone: TimeZone = koinInject<TimeZoneProvider>().current()

    // The notification permission and the way out of it.
    //
    // The permission state decides whether the reminder row
    // says «Уведомления выключены» or the offset it holds.
    // The settings port decides whether there is a screen to
    // open at all — the desktop app has none, so it offers no
    // action rather than one that opens nothing.
    val notificationPermission = rememberNotificationPermissionRequester()
    val notificationSettings: NotificationSettingsPort = koinInject()
    val internalLinkRepo: InternalLinkRepository = koinInject()

    return TaskDetailEditorState(
        ui = ui,
        coordinator = coordinator,
        sheets = context.sheets,
        now = context.now,
        timeZone = timeZone,
        notificationPermission = notificationPermission,
        notificationSettings = notificationSettings,
        attachmentsVm = attachmentsVm,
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

// ─── The model ───────────────────────────────────────────────────────────────

@Composable
private fun taskEditorModel(state: TaskDetailEditorState): TaskEditorModel {
    val ui = state.ui
    return TaskEditorModel(
        taskId = ui.task.id,
        priority = ui.task.priority,
        dueDate = ui.task.dueDate,
        dueTime = ui.task.dueTime,
        startDate = ui.task.startDate,
        startTime = ui.task.startTime,
        project = ui.task.projectId,
        projectName = ui.project?.name,
        projectColor = ui.project?.color,
        tags = remember(ui.tags) { ui.tags.map { it.id }.toImmutableList() },
        recurrence = ui.task.recurrence,
        isPinned = ui.task.isPinned,
        estimateMinutes = ui.task.estimateMinutes,
        blockedBy = ui.blockedBy,
        followsUp = ui.followsUp,
        workflowState = ui.task.workflowState,
        relatedTasks = ui.relatedTasks,
        // The attachments sheet reads the model's list, and the
        // sheet is where an attachment is deleted. The detail
        // kept its attachments out of the model — the section
        // below the fields had them — so the sheet said "no
        // attachments yet" on a task that had them, and there
        // was nothing to delete from the one place that
        // deletes.
        attachments = remember(state.attachments) { state.attachments.toImmutableList() },
        // The three planning facts that used to have no
        // row on this screen: the deferred bucket, the
        // deadline and the reminder.
        //
        // The deadline is the task's `endDate`, and the
        // reminder's offset is read back from the stored
        // reminder — the offset is not stored on the
        // task, so there is no other place to read it
        // from.
        someday = ui.task.someday,
        deadline = ui.task.endDate,
        // What the app knows about the reminder. A
        // reminder whose offset this build does not
        // know is still a reminder: it is shown as
        // one, and it is not rewritten into the
        // nearest offset the app happens to offer.
        reminderState =
            remember(ui.reminders) {
                ReminderOffsetState.of(
                    ui.reminders.firstOrNull()?.offsetMinutes,
                )
            },
        notificationsEnabled = state.notificationPermission.hasPermissions,
        // The properties that are not on the screen. The
        // `+ Ещё` sheet offers exactly these, and the row
        // that opens it is drawn only when there is
        // something to offer.
        moreParameters = remember(state.hiddenProperties) { state.hiddenProperties.toImmutableList() },
    )
}

// ─── The callbacks ───────────────────────────────────────────────────────────

@Composable
private fun taskEditorCallbacks(
    state: TaskDetailEditorState,
    banner: (@Composable () -> Unit)?,
): TaskEditorCallbacks {
    val navigator = LocalTasksNavigator.current
    val coordinator = state.coordinator
    val sheets = state.sheets
    return TaskEditorCallbacks(
        // The offers the screen makes to the person: the first-run
        // banner and the pending AI proposals. The screen builds them
        // and the editor only draws them — they have a slot of their
        // own, so their place on the screen is the editor's decision
        // and not a side effect of which child sections the slot below
        // happens to carry: the editor draws them directly under the
        // title and the description, above the attribute rows, for
        // every task.
        //
        // Null when there is no offer. The editor draws the slot's
        // group gap whenever the lambda is not null, so an empty
        // slot is a gap between the description and the first
        // attribute row on every task with nothing to offer.
        bannerSections = banner,
        onBack = {
            // The flush rides along with the pop.
            navigator.back()
        },
        onCheckToggle = { coordinator.onIntent(TaskDetailIntent.Domain.ToggleComplete) },
        // The start date is a field Create has always offered and
        // the detail always hid: the task can carry it, the row
        // writes it through the intents that already exist, and
        // the two surfaces are one editor — so a row on one and
        // not the other is a difference with no reason behind it.
        startDate =
            DateRowCallbacks(
                onChangeDate = {
                    coordinator.onIntent(TaskDetailIntent.Domain.SetStartDate(it))
                },
                onChangeTime = {
                    coordinator.onIntent(TaskDetailIntent.Domain.SetStartTime(it))
                },
                onClick = { sheets.show(TaskEditorSheet.StartDate) },
                onClear = {
                    coordinator.onIntent(TaskDetailIntent.Domain.SetStartDate(null))
                },
            ),
        project = projectRow(coordinator, sheets),
        tags =
            RowCallbacks(
                onChange = { coordinator.onIntent(TaskDetailIntent.Domain.SetTags(it)) },
                onClick = { sheets.show(TaskEditorSheet.Tags) },
                onClear = {
                    coordinator.onIntent(
                        TaskDetailIntent.Domain.SetTags(emptyList()),
                    )
                },
            ),
        recurrence = recurrenceRow(coordinator, sheets),
        estimate = estimateRow(coordinator, sheets),
        attachments = attachmentsRow(state),
        pin =
            ToggleCallbacks(
                onToggle = { coordinator.onIntent(TaskDetailIntent.Domain.TogglePinned) },
            ),
        dependencies =
            RowCallbacks(
                onChange = {
                    coordinator.onIntent(
                        TaskDetailIntent.Domain.SetDependencyRelations(it),
                    )
                },
            ),
        checklist = null,
        onTimeEntryAdd = null,
        onTimeEntrySave = null,
    ).withScheduleRows(coordinator, sheets)
        .withValueRows(coordinator, sheets, state.visibleProperties)
        .withScreenRows(state)
}

/**
 * The schedule of the task: the due date and its time, the deadline and the
 * `someday` bucket, and the reminder.
 */
private fun TaskEditorCallbacks.withScheduleRows(
    coordinator: TaskDetailCoordinator,
    sheets: DialogState<TaskEditorSheet>,
): TaskEditorCallbacks =
    copy(
        dueDate =
            DateRowCallbacks(
                // The date and its time are facts of
                // the schedule, so they are written
                // through it: one write, one copy of
                // the task, one place where the rules
                // between the facts are applied.
                onChangeDate = { date ->
                    coordinator.onIntent(
                        TaskDetailIntent.Domain.SetSchedule(
                            dueDate = ScheduleChange.Value(date),
                        ),
                    )
                },
                onChangeTime = { time ->
                    coordinator.onIntent(
                        TaskDetailIntent.Domain.SetSchedule(
                            dueTime = ScheduleChange.Value(time),
                        ),
                    )
                },
                onClick = { sheets.show(TaskEditorSheet.Date) },
                onClear = {
                    coordinator.onIntent(
                        TaskDetailIntent.Domain.SetSchedule(
                            dueDate = ScheduleChange.Value(null),
                        ),
                    )
                },
            ),
        // The reminder.
        //
        // The sheet supplies the offset and the
        // existing intents do the write — the
        // reminders slot owns the scheduler and the
        // capability gate. The row itself only opens
        // the sheet.
        reminder =
            ReminderRowCallbacks(
                onSet = { offset ->
                    coordinator.onIntent(
                        TaskDetailIntent.Domain.SetReminder(offset),
                    )
                },
                onClear = {
                    coordinator.onIntent(TaskDetailIntent.Domain.DeleteReminder)
                },
                onClick = { sheets.show(TaskEditorSheet.Reminder) },
            ),
        // The deadline — the bound by which the work
        // has to be done. Independent of the due date:
        // clearing one leaves the other alone.
        deadline =
            DeadlineRowCallbacks(
                onClick = { sheets.show(TaskEditorSheet.Deadline) },
                onClear = {
                    coordinator.onIntent(
                        TaskDetailIntent.Domain.SetSchedule(
                            deadline = ScheduleChange.Value(null),
                        ),
                    )
                },
            ),
        // The schedule — the due date and its time,
        // the deadline and the `someday` bucket.
        //
        // One bundle, because they are one decision
        // and one write: the sheet that edits them
        // reports what changed, and the slot applies
        // it to a single copy of the task.
        schedule =
            ScheduleCallbacks(
                onChange = { coordinator.onIntent(it) },
            ),
    )

/**
 * The rows that hold a value the user picks from a list.
 */
private fun TaskEditorCallbacks.withValueRows(
    coordinator: TaskDetailCoordinator,
    sheets: DialogState<TaskEditorSheet>,
    visibleProperties: Set<TaskOptionalProperty>,
): TaskEditorCallbacks =
    copy(
        priority =
            RowCallbacks(
                onChange = {
                    coordinator.onIntent(
                        TaskDetailIntent.Domain.SetPriority(it),
                    )
                },
                onClick = { sheets.show(TaskEditorSheet.Priority) },
                onClear = {
                    coordinator.onIntent(
                        TaskDetailIntent.Domain.SetPriority(TaskPriority.None),
                    )
                },
            ),
        // The state row is drawn only when the task has a
        // state or the user has asked for the row: an unset
        // state is not a fact about the work, and a row that
        // says "Open" about work nobody claimed is a
        // leftover.
        workflowState =
            if (TaskOptionalProperty.WorkflowState in visibleProperties) {
                RowCallbacks(
                    onChange = {
                        coordinator.onIntent(
                            TaskDetailIntent.Domain.SetWorkflowState(it),
                        )
                    },
                    onClick = { sheets.show(TaskEditorSheet.WorkflowState) },
                )
            } else {
                null
            },
    )

/**
 * The parts of the bundle that belong to the screen rather than to a row: the
 * search behind the internal links, the ways out of a refused notification
 * permission, the `+ Ещё` sheet and the two slots.
 */
@Composable
private fun TaskEditorCallbacks.withScreenRows(state: TaskDetailEditorState): TaskEditorCallbacks =
    copy(
        searchInternalLinks = { query ->
            val notes =
                state.internalLinkRepo
                    .searchNotes(query, SearchMode.Word)
                    .map { LinkResult(it.id.value, it.title, LinkKind.Note) }
            val tasks =
                state.internalLinkRepo
                    .searchTasks(query, SearchMode.Word)
                    .map { LinkResult(it.id.value, it.title, LinkKind.Task) }
            notes + tasks
        },
        // The two ways out of a refused notification
        // permission. A refusal with no way out is a
        // dead end, so both are offered where the
        // platform has them.
        onRequestNotificationPermission =
            if (state.notificationPermission.hasPermissions) {
                null
            } else {
                { state.notificationPermission.requestPermissions() }
            },
        onOpenNotificationSettings =
            if (state.notificationSettings.isSupported) {
                { state.notificationSettings.open() }
            } else {
                null
            },
        onMoreParameterSelected = state.onMoreParameterSelected,
        // The child sections: the task's own content, drawn after
        // the attribute rows so the due date, the priority and the
        // project stay on the first screen. Where they sit is the
        // editor's business, and the offers above do not travel
        // with them.
        extraSections = { TaskDetailSections(state) },
        bottomBar = null,
        menuItems =
            buildDetailMenuItems(isTrashed = state.ui.task.isTrashed) { intent ->
                state.coordinator.onIntent(intent)
            },
        onAiClick = state.onAskAi,
    )

/**
 * The project row: the project the task is in, and the way out of it.
 */
private fun projectRow(
    coordinator: TaskDetailCoordinator,
    sheets: DialogState<TaskEditorSheet>,
): RowCallbacks<ProjectId?> =
    RowCallbacks(
        onChange = { coordinator.onIntent(TaskDetailIntent.Domain.SetProject(it)) },
        onClick = { sheets.show(TaskEditorSheet.Project) },
        onClear = {
            coordinator.onIntent(
                TaskDetailIntent.Domain.SetProject(null),
            )
        },
    )

/**
 * The recurrence row: the rule the task repeats by, and the way out of it.
 */
private fun recurrenceRow(
    coordinator: TaskDetailCoordinator,
    sheets: DialogState<TaskEditorSheet>,
): RowCallbacks<RecurrenceSpec?> =
    RowCallbacks(
        onChange = {
            coordinator.onIntent(
                TaskDetailIntent.Domain.SetRecurrence(it),
            )
        },
        onClick = { sheets.show(TaskEditorSheet.Recurrence) },
        onClear = {
            coordinator.onIntent(
                TaskDetailIntent.Domain.SetRecurrence(null),
            )
        },
    )

/**
 * The estimate row: the minutes the work is expected to take, and the way out
 * of it.
 */
private fun estimateRow(
    coordinator: TaskDetailCoordinator,
    sheets: DialogState<TaskEditorSheet>,
): RowCallbacks<Int?> =
    RowCallbacks(
        onChange = {
            coordinator.onIntent(
                TaskDetailIntent.Domain.SetEstimate(it),
            )
        },
        onClick = { sheets.show(TaskEditorSheet.Estimate) },
        onClear = {
            coordinator.onIntent(
                TaskDetailIntent.Domain.SetEstimate(null),
            )
        },
    )

/**
 * The bundle that gives the attachments sheet its behaviour: without it the
 * sheet opens with no way to add a link or a file. A URL attachment — the kind a
 * person types — had no way in at all.
 */
private fun attachmentsRow(state: TaskDetailEditorState): AttachmentsCallbacks =
    AttachmentsCallbacks(
        onOpen = { state.sheets.show(TaskEditorSheet.Attachments) },
        onAddUrl = { url, title ->
            state.attachmentsVm.onIntent(
                AttachmentsIntent.AddUrl(state.ui.task.id, url, title),
            )
        },
        onAttachFile = { state.pickAttachment() },
        onDelete = {
            state.attachmentsVm.onIntent(AttachmentsIntent.Delete(it))
        },
    )

// ─── Menu items ─────────────────────────────────────────────────────────────

@Composable
private fun buildDetailMenuItems(
    isTrashed: Boolean,
    onIntent: (TaskDetailIntent.Domain) -> Unit,
): ImmutableList<TaskEditorMenuItem> =
    if (isTrashed) {
        persistentListOf(
            TaskEditorMenuItem(
                label = stringResource(Res.string.menu_restore),
                onClick = { onIntent(TaskDetailIntent.Domain.Unarchive) },
                testTag = TestTags.EditorOverflow.RESTORE,
            ),
        )
    } else {
        persistentListOf(
            TaskEditorMenuItem(
                label = stringResource(Res.string.menu_archive),
                onClick = { onIntent(TaskDetailIntent.Domain.Archive) },
                testTag = TestTags.EditorOverflow.ARCHIVE,
            ),
            TaskEditorMenuItem(
                label = stringResource(Res.string.menu_delete),
                onClick = { onIntent(TaskDetailIntent.Domain.Delete) },
                testTag = TestTags.EditorOverflow.DELETE,
            ),
        )
    }
