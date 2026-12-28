package com.singularity.todo.feature.tasks.presentation.screen

import androidx.compose.runtime.Composable
import com.singularity.todo.core.reminders.ReminderOffsetState
import com.singularity.todo.core.search.SearchMode
import com.singularity.todo.core.ui.rich.LinkKind
import com.singularity.todo.core.ui.rich.LinkResult
import com.singularity.todo.feature.attachments.AttachmentsIntent
import com.singularity.todo.feature.search.domain.port.InternalLinkRepository
import com.singularity.todo.feature.tasks.domain.model.RecurrenceSpec
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskPriority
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
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import org.jetbrains.compose.resources.stringResource
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.menu_archive
import singularity_todo.shared.generated.resources.menu_delete
import singularity_todo.shared.generated.resources.menu_restore
import singularity_todo.shared.generated.resources.share_action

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
 * The owners the task-detail editor callbacks talk to.
 *
 * Plain values only, so callback wiring can be regression-tested without
 * Compose/runtime host state.
 */
internal data class TaskDetailEditorBindings(
    val taskId: TaskId,
    val onIntent: (TaskDetailIntent.Domain) -> Unit,
    val onAttachmentIntent: (AttachmentsIntent) -> Unit,
    val showSheet: (TaskEditorSheet) -> Unit,
    val pickAttachment: () -> Unit,
    val internalLinkRepo: InternalLinkRepository,
    val hasNotificationPermission: Boolean,
    val requestNotificationPermission: () -> Unit,
    val notificationSettingsSupported: Boolean,
    val openNotificationSettings: () -> Unit,
    val visibleProperties: Set<TaskOptionalProperty>,
    val onMoreParameterSelected: (TaskOptionalProperty) -> Unit,
    val onAskAi: () -> Unit,
    val menuItems: ImmutableList<TaskEditorMenuItem>,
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
    onBack: () -> Unit,
): TaskEditorCallbacks =
    taskDetailEditorCallbacks(
        bindings =
            TaskDetailEditorBindings(
                taskId = state.ui.task.id,
                onIntent = state.coordinator::onIntent,
                onAttachmentIntent = state.attachmentsVm::onIntent,
                showSheet = state.sheets::show,
                pickAttachment = state.pickAttachment,
                internalLinkRepo = state.internalLinkRepo,
                hasNotificationPermission = state.notificationPermission.hasPermissions,
                requestNotificationPermission = state.notificationPermission::requestPermissions,
                notificationSettingsSupported = state.notificationSettings.isSupported,
                openNotificationSettings = state.notificationSettings::open,
                visibleProperties = state.visibleProperties,
                onMoreParameterSelected = state.onMoreParameterSelected,
                onAskAi = state.onAskAi,
                menuItems =
                    buildTaskDetailMenuItems(isTrashed = state.ui.task.isTrashed) { intent ->
                        state.coordinator.onIntent(intent)
                    },
            ),
        bannerSections = banner,
        extraSections = { TaskDetailSections(state.sectionsModel, state.sectionsActions) },
        onBack = onBack,
    )

/**
 * Pure callback projection for task-detail editor.
 *
 * Accepts plain dependencies so callback wiring can be regression-tested without
 * Compose/runtime host state.
 */
internal fun taskDetailEditorCallbacks(
    bindings: TaskDetailEditorBindings,
    bannerSections: (@Composable () -> Unit)?,
    extraSections: (@Composable () -> Unit)?,
    onBack: () -> Unit,
): TaskEditorCallbacks {
    val onIntent = bindings.onIntent
    val showSheet = bindings.showSheet
    return TaskEditorCallbacks(
        bannerSections = bannerSections,
        onBack = onBack,
        onCheckToggle = { onIntent(TaskDetailIntent.Domain.ToggleComplete) },
        startDate =
            DateRowCallbacks(
                onChangeDate = { onIntent(TaskDetailIntent.Domain.SetStartDate(it)) },
                onChangeTime = { onIntent(TaskDetailIntent.Domain.SetStartTime(it)) },
                onClick = { showSheet(TaskEditorSheet.StartDate) },
                onClear = { onIntent(TaskDetailIntent.Domain.SetStartDate(null)) },
            ),
        project =
            RowCallbacks(
                onChange = { onIntent(TaskDetailIntent.Domain.SetProject(it)) },
                onClick = { showSheet(TaskEditorSheet.Project) },
                onClear = { onIntent(TaskDetailIntent.Domain.SetProject(null)) },
            ),
        tags =
            RowCallbacks(
                onChange = { onIntent(TaskDetailIntent.Domain.SetTags(it)) },
                onClick = { showSheet(TaskEditorSheet.Tags) },
                onClear = { onIntent(TaskDetailIntent.Domain.SetTags(emptyList())) },
            ),
        recurrence = recurrenceRow(onIntent, showSheet),
        estimate = estimateRow(onIntent, showSheet),
        attachments =
            attachmentsRow(
                onAttachmentIntent = bindings.onAttachmentIntent,
                taskId = bindings.taskId,
                showSheet = showSheet,
                pickAttachment = bindings.pickAttachment,
            ),
        pin = ToggleCallbacks(onToggle = { onIntent(TaskDetailIntent.Domain.TogglePinned) }),
        dependencies =
            RowCallbacks(
                onChange = { onIntent(TaskDetailIntent.Domain.SetDependencyRelations(it)) },
            ),
        checklist = null,
        onTimeEntryAdd = null,
        onTimeEntrySave = null,
    ).withScheduleRows(onIntent, showSheet)
        .withValueRows(onIntent, showSheet, bindings.visibleProperties)
        .withScreenRows(bindings, extraSections)
}

private fun TaskEditorCallbacks.withScheduleRows(
    onIntent: (TaskDetailIntent.Domain) -> Unit,
    showSheet: (TaskEditorSheet) -> Unit,
): TaskEditorCallbacks =
    copy(
        dueDate =
            DateRowCallbacks(
                onChangeDate = { date ->
                    onIntent(
                        TaskDetailIntent.Domain.SetSchedule(dueDate = ScheduleChange.Value(date)),
                    )
                },
                onChangeTime = { time ->
                    onIntent(
                        TaskDetailIntent.Domain.SetSchedule(dueTime = ScheduleChange.Value(time)),
                    )
                },
                onClick = { showSheet(TaskEditorSheet.Date) },
                onClear = {
                    onIntent(
                        TaskDetailIntent.Domain.SetSchedule(dueDate = ScheduleChange.Value(null)),
                    )
                },
            ),
        reminder =
            ReminderRowCallbacks(
                onSet = { offset -> onIntent(TaskDetailIntent.Domain.SetReminder(offset)) },
                onClear = { onIntent(TaskDetailIntent.Domain.DeleteReminder) },
                onClick = { showSheet(TaskEditorSheet.Reminder) },
            ),
        deadline =
            DeadlineRowCallbacks(
                onClick = { showSheet(TaskEditorSheet.Deadline) },
                onClear = {
                    onIntent(
                        TaskDetailIntent.Domain.SetSchedule(deadline = ScheduleChange.Value(null)),
                    )
                },
            ),
        schedule = ScheduleCallbacks(onChange = { onIntent(it) }),
    )

private fun TaskEditorCallbacks.withValueRows(
    onIntent: (TaskDetailIntent.Domain) -> Unit,
    showSheet: (TaskEditorSheet) -> Unit,
    visibleProperties: Set<TaskOptionalProperty>,
): TaskEditorCallbacks =
    copy(
        priority =
            RowCallbacks(
                onChange = { onIntent(TaskDetailIntent.Domain.SetPriority(it)) },
                onClick = { showSheet(TaskEditorSheet.Priority) },
                onClear = { onIntent(TaskDetailIntent.Domain.SetPriority(TaskPriority.None)) },
            ),
        workflowState =
            if (TaskOptionalProperty.WorkflowState in visibleProperties) {
                RowCallbacks(
                    onChange = { onIntent(TaskDetailIntent.Domain.SetWorkflowState(it)) },
                    onClick = { showSheet(TaskEditorSheet.WorkflowState) },
                )
            } else {
                null
            },
    )

private fun TaskEditorCallbacks.withScreenRows(
    bindings: TaskDetailEditorBindings,
    extraSections: (@Composable () -> Unit)?,
): TaskEditorCallbacks =
    copy(
        searchInternalLinks = { query -> searchTaskDetailInternalLinks(bindings.internalLinkRepo, query) },
        onRequestNotificationPermission =
            if (bindings.hasNotificationPermission) null else bindings.requestNotificationPermission,
        onOpenNotificationSettings =
            if (bindings.notificationSettingsSupported) bindings.openNotificationSettings else null,
        onMoreParameterSelected = bindings.onMoreParameterSelected,
        extraSections = extraSections,
        bottomBar = null,
        menuItems = bindings.menuItems,
        onAiClick = bindings.onAskAi,
    )

private fun recurrenceRow(
    onIntent: (TaskDetailIntent.Domain) -> Unit,
    showSheet: (TaskEditorSheet) -> Unit,
): RowCallbacks<RecurrenceSpec?> =
    RowCallbacks(
        onChange = { onIntent(TaskDetailIntent.Domain.SetRecurrence(it)) },
        onClick = { showSheet(TaskEditorSheet.Recurrence) },
        onClear = { onIntent(TaskDetailIntent.Domain.SetRecurrence(null)) },
    )

private fun estimateRow(
    onIntent: (TaskDetailIntent.Domain) -> Unit,
    showSheet: (TaskEditorSheet) -> Unit,
): RowCallbacks<Int?> =
    RowCallbacks(
        onChange = { onIntent(TaskDetailIntent.Domain.SetEstimate(it)) },
        onClick = { showSheet(TaskEditorSheet.Estimate) },
        onClear = { onIntent(TaskDetailIntent.Domain.SetEstimate(null)) },
    )

private fun attachmentsRow(
    onAttachmentIntent: (AttachmentsIntent) -> Unit,
    taskId: TaskId,
    showSheet: (TaskEditorSheet) -> Unit,
    pickAttachment: () -> Unit,
): AttachmentsCallbacks =
    AttachmentsCallbacks(
        onOpen = { showSheet(TaskEditorSheet.Attachments) },
        onAddUrl = { url, title -> onAttachmentIntent(AttachmentsIntent.AddUrl(taskId, url, title)) },
        onAttachFile = pickAttachment,
        onDelete = { onAttachmentIntent(AttachmentsIntent.Delete(it)) },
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
    taskDetailMenuItems(
        isTrashed = isTrashed,
        shareLabel = stringResource(Res.string.share_action),
        archiveLabel = stringResource(Res.string.menu_archive),
        deleteLabel = stringResource(Res.string.menu_delete),
        restoreLabel = stringResource(Res.string.menu_restore),
        onIntent = onIntent,
    )

/**
 * The overflow menu of the task detail, as plain values.
 *
 * The labels are passed in rather than read here so that the list can be checked
 * without a composition: what the menu offers is a rule, and a rule that can only
 * be seen through a screen is a rule nobody checks.
 *
 * The share is offered for a task that is archived as well: a task in the trash is
 * still a task, and a person who wants to send it on does not have to restore it
 * first. The destructive rows are untouched.
 */
internal fun taskDetailMenuItems(
    isTrashed: Boolean,
    shareLabel: String,
    archiveLabel: String,
    deleteLabel: String,
    restoreLabel: String,
    onIntent: (TaskDetailIntent.Domain) -> Unit,
): ImmutableList<TaskEditorMenuItem> =
    if (isTrashed) {
        persistentListOf(
            TaskEditorMenuItem(
                label = shareLabel,
                onClick = { onIntent(TaskDetailIntent.Domain.Share) },
                testTag = com.singularity.todo.core.ui.TestTags.EditorOverflow.SHARE,
            ),
            TaskEditorMenuItem(
                label = restoreLabel,
                onClick = { onIntent(TaskDetailIntent.Domain.Unarchive) },
                testTag = com.singularity.todo.core.ui.TestTags.EditorOverflow.RESTORE,
            ),
        )
    } else {
        persistentListOf(
            TaskEditorMenuItem(
                label = shareLabel,
                onClick = { onIntent(TaskDetailIntent.Domain.Share) },
                testTag = com.singularity.todo.core.ui.TestTags.EditorOverflow.SHARE,
            ),
            TaskEditorMenuItem(
                label = archiveLabel,
                onClick = { onIntent(TaskDetailIntent.Domain.Archive) },
                testTag = com.singularity.todo.core.ui.TestTags.EditorOverflow.ARCHIVE,
            ),
            TaskEditorMenuItem(
                label = deleteLabel,
                onClick = { onIntent(TaskDetailIntent.Domain.Delete) },
                testTag = com.singularity.todo.core.ui.TestTags.EditorOverflow.DELETE,
            ),
        )
    }
