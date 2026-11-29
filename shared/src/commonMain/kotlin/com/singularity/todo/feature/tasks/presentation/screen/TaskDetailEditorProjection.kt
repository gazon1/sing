package com.singularity.todo.feature.tasks.presentation.screen

import androidx.compose.runtime.Composable
import com.singularity.todo.core.linkpreview.PreviewUrls
import com.singularity.todo.core.reminders.ReminderOffsetState
import com.singularity.todo.core.search.SearchMode
import com.singularity.todo.core.ui.components.DialogState
import com.singularity.todo.core.ui.rich.LinkKind
import com.singularity.todo.core.ui.rich.LinkResult
import com.singularity.todo.feature.attachments.AttachmentsIntent
import com.singularity.todo.feature.attachments.AttachmentsViewModel
import com.singularity.todo.feature.search.domain.port.InternalLinkRepository
import com.singularity.todo.feature.tasks.domain.model.RecurrenceSpec
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskPriority
import com.singularity.todo.feature.tasks.domain.model.TaskWorkflowState
import com.singularity.todo.feature.tasks.domain.state.ScheduleChange
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import com.singularity.todo.feature.tasks.domain.state.TaskEditorSheet
import com.singularity.todo.feature.tasks.presentation.components.detail.AttachmentsCallbacks
import com.singularity.todo.feature.tasks.presentation.components.detail.DateRowCallbacks
import com.singularity.todo.feature.tasks.presentation.components.detail.DeadlineRowCallbacks
import com.singularity.todo.feature.tasks.presentation.components.detail.ReminderRowCallbacks
import com.singularity.todo.feature.tasks.presentation.components.detail.RowCallbacks
import com.singularity.todo.feature.tasks.presentation.components.detail.ScheduleCallbacks
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskEditorCallbacks
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskEditorMenuItem
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskEditorModel
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskOptionalProperty
import com.singularity.todo.feature.tasks.presentation.components.detail.ToggleCallbacks
import com.singularity.todo.feature.tasks.presentation.nav.LocalTasksNavigator
import com.singularity.todo.feature.tasks.presentation.viewmodel.TaskDetailCoordinator
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import org.jetbrains.compose.resources.stringResource
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.menu_archive
import singularity_todo.shared.generated.resources.menu_delete
import singularity_todo.shared.generated.resources.menu_restore

/**
 * Projects loaded task-detail state into the shared editor model.
 *
 * Pure data projection: easy to test, no coordinator/sheet/navigation reads.
 */
internal fun taskDetailEditorModel(
    ui: com.singularity.todo.feature.tasks.presentation.state.TaskDetailUi,
    attachments: List<com.singularity.todo.core.attachments.Attachment>,
    hasNotificationPermission: Boolean,
    hiddenProperties: List<TaskOptionalProperty>,
): TaskEditorModel =
    TaskEditorModel(
        taskId = ui.task.id,
        priority = ui.task.priority,
        dueDate = ui.task.dueDate,
        dueTime = ui.task.dueTime,
        startDate = ui.task.startDate,
        startTime = ui.task.startTime,
        project = ui.task.projectId,
        projectName = ui.project?.name,
        projectColor = ui.project?.color,
        tags = ui.tags.map { it.id }.toImmutableList(),
        recurrence = ui.task.recurrence,
        isPinned = ui.task.isPinned,
        estimateMinutes = ui.task.estimateMinutes,
        blockedBy = ui.blockedBy,
        followsUp = ui.followsUp,
        workflowState = ui.task.workflowState,
        relatedTasks = ui.relatedTasks,
        attachments = attachments.toImmutableList(),
        someday = ui.task.someday,
        deadline = ui.task.endDate,
        reminderState = ReminderOffsetState.of(ui.reminders.firstOrNull()?.offsetMinutes),
        notificationsEnabled = hasNotificationPermission,
        moreParameters = hiddenProperties.toImmutableList(),
    )

internal fun taskDetailEditorModel(state: TaskDetailEditorState): TaskEditorModel =
    taskDetailEditorModel(
        ui = state.ui,
        attachments = state.attachments,
        hasNotificationPermission = state.notificationPermission.hasPermissions,
        hiddenProperties = state.hiddenProperties,
    )

/**
 * Projects task-detail intents/actions into shared editor callbacks.
 *
 * The detail screen/editor host remains responsible for owning the coordinator,
 * sheet state, navigation and attachment integration.
 */
@Composable
internal fun taskDetailEditorCallbacks(
    state: TaskDetailEditorState,
    banner: (@Composable () -> Unit)?,
): TaskEditorCallbacks {
    val navigator = LocalTasksNavigator.current
    val coordinator = state.coordinator
    val sheets = state.sheets
    return TaskEditorCallbacks(
        bannerSections = banner,
        onBack = { navigator.back() },
        onCheckToggle = { coordinator.onIntent(TaskDetailIntent.Domain.ToggleComplete) },
        startDate =
            DateRowCallbacks(
                onChangeDate = { coordinator.onIntent(TaskDetailIntent.Domain.SetStartDate(it)) },
                onChangeTime = { coordinator.onIntent(TaskDetailIntent.Domain.SetStartTime(it)) },
                onClick = { sheets.show(TaskEditorSheet.StartDate) },
                onClear = { coordinator.onIntent(TaskDetailIntent.Domain.SetStartDate(null)) },
            ),
        project =
            RowCallbacks(
                onChange = { coordinator.onIntent(TaskDetailIntent.Domain.SetProject(it)) },
                onClick = { sheets.show(TaskEditorSheet.Project) },
                onClear = { coordinator.onIntent(TaskDetailIntent.Domain.SetProject(null)) },
            ),
        tags =
            RowCallbacks(
                onChange = { coordinator.onIntent(TaskDetailIntent.Domain.SetTags(it)) },
                onClick = { sheets.show(TaskEditorSheet.Tags) },
                onClear = { coordinator.onIntent(TaskDetailIntent.Domain.SetTags(emptyList())) },
            ),
        recurrence = recurrenceRow(coordinator, sheets),
        estimate = estimateRow(coordinator, sheets),
        attachments = attachmentsRow(state.attachmentsVm, state.ui.task.id, sheets, state.pickAttachment),
        pin = ToggleCallbacks(onToggle = { coordinator.onIntent(TaskDetailIntent.Domain.TogglePinned) }),
        dependencies =
            RowCallbacks(
                onChange = {
                    coordinator.onIntent(TaskDetailIntent.Domain.SetDependencyRelations(it))
                },
            ),
        checklist = null,
        onTimeEntryAdd = null,
        onTimeEntrySave = null,
    ).withScheduleRows(coordinator, sheets)
        .withValueRows(coordinator, sheets, state.visibleProperties)
        .withScreenRows(state)
}

internal fun taskDetailLinkPreviewUrl(title: String): String? = PreviewUrls.primaryIn(title)

private fun TaskEditorCallbacks.withScheduleRows(
    coordinator: TaskDetailCoordinator,
    sheets: DialogState<TaskEditorSheet>,
): TaskEditorCallbacks =
    copy(
        dueDate =
            DateRowCallbacks(
                onChangeDate = { date ->
                    coordinator.onIntent(
                        TaskDetailIntent.Domain.SetSchedule(dueDate = ScheduleChange.Value(date)),
                    )
                },
                onChangeTime = { time ->
                    coordinator.onIntent(
                        TaskDetailIntent.Domain.SetSchedule(dueTime = ScheduleChange.Value(time)),
                    )
                },
                onClick = { sheets.show(TaskEditorSheet.Date) },
                onClear = {
                    coordinator.onIntent(
                        TaskDetailIntent.Domain.SetSchedule(dueDate = ScheduleChange.Value(null)),
                    )
                },
            ),
        reminder =
            ReminderRowCallbacks(
                onSet = { offset -> coordinator.onIntent(TaskDetailIntent.Domain.SetReminder(offset)) },
                onClear = { coordinator.onIntent(TaskDetailIntent.Domain.DeleteReminder) },
                onClick = { sheets.show(TaskEditorSheet.Reminder) },
            ),
        deadline =
            DeadlineRowCallbacks(
                onClick = { sheets.show(TaskEditorSheet.Deadline) },
                onClear = {
                    coordinator.onIntent(
                        TaskDetailIntent.Domain.SetSchedule(deadline = ScheduleChange.Value(null)),
                    )
                },
            ),
        schedule = ScheduleCallbacks(onChange = { coordinator.onIntent(it) }),
    )

private fun TaskEditorCallbacks.withValueRows(
    coordinator: TaskDetailCoordinator,
    sheets: DialogState<TaskEditorSheet>,
    visibleProperties: Set<TaskOptionalProperty>,
): TaskEditorCallbacks =
    copy(
        priority =
            RowCallbacks(
                onChange = { coordinator.onIntent(TaskDetailIntent.Domain.SetPriority(it)) },
                onClick = { sheets.show(TaskEditorSheet.Priority) },
                onClear = { coordinator.onIntent(TaskDetailIntent.Domain.SetPriority(TaskPriority.None)) },
            ),
        workflowState =
            if (TaskOptionalProperty.WorkflowState in visibleProperties) {
                RowCallbacks(
                    onChange = { coordinator.onIntent(TaskDetailIntent.Domain.SetWorkflowState(it)) },
                    onClick = { sheets.show(TaskEditorSheet.WorkflowState) },
                )
            } else {
                null
            },
    )

@Composable
private fun TaskEditorCallbacks.withScreenRows(state: TaskDetailEditorState): TaskEditorCallbacks =
    copy(
        searchInternalLinks = { query -> searchTaskDetailInternalLinks(state.internalLinkRepo, query) },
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
        extraSections = { TaskDetailSections(state.sectionsModel, state.sectionsActions) },
        bottomBar = null,
        menuItems =
            buildTaskDetailMenuItems(isTrashed = state.ui.task.isTrashed) { intent ->
                state.coordinator.onIntent(intent)
            },
        onAiClick = state.onAskAi,
    )

private fun recurrenceRow(
    coordinator: TaskDetailCoordinator,
    sheets: DialogState<TaskEditorSheet>,
): RowCallbacks<RecurrenceSpec?> =
    RowCallbacks(
        onChange = { coordinator.onIntent(TaskDetailIntent.Domain.SetRecurrence(it)) },
        onClick = { sheets.show(TaskEditorSheet.Recurrence) },
        onClear = { coordinator.onIntent(TaskDetailIntent.Domain.SetRecurrence(null)) },
    )

private fun estimateRow(
    coordinator: TaskDetailCoordinator,
    sheets: DialogState<TaskEditorSheet>,
): RowCallbacks<Int?> =
    RowCallbacks(
        onChange = { coordinator.onIntent(TaskDetailIntent.Domain.SetEstimate(it)) },
        onClick = { sheets.show(TaskEditorSheet.Estimate) },
        onClear = { coordinator.onIntent(TaskDetailIntent.Domain.SetEstimate(null)) },
    )

private fun attachmentsRow(
    attachmentsVm: AttachmentsViewModel,
    taskId: TaskId,
    sheets: DialogState<TaskEditorSheet>,
    pickAttachment: () -> Unit,
): AttachmentsCallbacks =
    AttachmentsCallbacks(
        onOpen = { sheets.show(TaskEditorSheet.Attachments) },
        onAddUrl = { url, title -> attachmentsVm.onIntent(AttachmentsIntent.AddUrl(taskId, url, title)) },
        onAttachFile = pickAttachment,
        onDelete = { attachmentsVm.onIntent(AttachmentsIntent.Delete(it)) },
    )

internal suspend fun searchTaskDetailInternalLinks(
    internalLinkRepo: InternalLinkRepository,
    query: String,
): List<LinkResult> {
    val notes =
        internalLinkRepo
            .searchNotes(query, SearchMode.Word)
            .map { LinkResult(it.id.value, it.title, LinkKind.Note) }
    val tasks =
        internalLinkRepo
            .searchTasks(query, SearchMode.Word)
            .map { LinkResult(it.id.value, it.title, LinkKind.Task) }
    return notes + tasks
}

@Composable
internal fun buildTaskDetailMenuItems(
    isTrashed: Boolean,
    onIntent: (TaskDetailIntent.Domain) -> Unit,
): ImmutableList<TaskEditorMenuItem> =
    if (isTrashed) {
        persistentListOf(
            TaskEditorMenuItem(
                label = stringResource(Res.string.menu_restore),
                onClick = { onIntent(TaskDetailIntent.Domain.Unarchive) },
                testTag = com.singularity.todo.core.ui.TestTags.EditorOverflow.RESTORE,
            ),
        )
    } else {
        persistentListOf(
            TaskEditorMenuItem(
                label = stringResource(Res.string.menu_archive),
                onClick = { onIntent(TaskDetailIntent.Domain.Archive) },
                testTag = com.singularity.todo.core.ui.TestTags.EditorOverflow.ARCHIVE,
            ),
            TaskEditorMenuItem(
                label = stringResource(Res.string.menu_delete),
                onClick = { onIntent(TaskDetailIntent.Domain.Delete) },
                testTag = com.singularity.todo.core.ui.TestTags.EditorOverflow.DELETE,
            ),
        )
    }
