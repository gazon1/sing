package com.singularity.todo.feature.tasks.presentation.screen

import com.singularity.todo.core.reminders.ReminderOffsetState
import com.singularity.todo.core.search.SearchMode
import com.singularity.todo.core.ui.DraftUiState
import com.singularity.todo.core.ui.rich.LinkKind
import com.singularity.todo.core.ui.rich.LinkResult
import com.singularity.todo.feature.checklist.ChecklistItemId
import com.singularity.todo.feature.projects.domain.model.Project
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.search.domain.port.InternalLinkRepository
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tasks.domain.model.TaskPriority
import com.singularity.todo.feature.tasks.domain.state.DraftAttachment
import com.singularity.todo.feature.tasks.domain.state.DraftChecklistItem
import com.singularity.todo.feature.tasks.domain.state.DueDateOption
import com.singularity.todo.feature.tasks.domain.state.TaskCreateIntent
import com.singularity.todo.feature.tasks.domain.state.TaskDraft
import com.singularity.todo.feature.tasks.domain.state.TaskEditorSheet
import com.singularity.todo.feature.tasks.presentation.components.detail.AttachmentsCallbacks
import com.singularity.todo.feature.tasks.presentation.components.detail.ChecklistCallbacks
import com.singularity.todo.feature.tasks.presentation.components.detail.DateRowCallbacks
import com.singularity.todo.feature.tasks.presentation.components.detail.ReminderRowCallbacks
import com.singularity.todo.feature.tasks.presentation.components.detail.RowCallbacks
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskEditorCallbacks
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskEditorModel
import com.singularity.todo.feature.tasks.presentation.components.detail.ToggleCallbacks
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableList
import kotlin.time.Instant

/**
 * Projects the task-create draft into the shared editor model.
 *
 * Pure mapping: no Compose, no ViewModel, no navigation. The screen owns
 * lifecycle and navigation; this owns only the field projection.
 */
internal fun taskCreateEditorModel(
    state: DraftUiState<TaskDraft>,
    selectedProject: Project?,
    now: Instant,
    /**
     * Whether a notification can be shown right now.
     *
     * The same fact the task detail reads: a reminder is a promise of a
     * notification, and where none can appear the promise cannot be kept. The
     * reminder sheet says so before the person picks an offset.
     */
    notificationsEnabled: Boolean = true,
): TaskEditorModel {
    val draft = state.draft
    val checklistItems = draft.checklist.toChecklistItems()
    val attachmentItems = draft.attachments.toAttachments(now)
    val primary = listOfNotNull((draft.dueDate as? DueDateOption.Custom)?.date)
    val dueDates = (primary + draft.extraDueDates).toImmutableList()
    return TaskEditorModel(
        taskId = null,
        priority = draft.priority,
        dueDate = (draft.dueDate as? DueDateOption.Custom)?.date,
        dueDates = dueDates,
        multiDateEnabled = true,
        dueTime = draft.dueTime,
        startDate = (draft.startDate as? DueDateOption.Custom)?.date,
        startTime = draft.startTime,
        project = draft.projectId?.let { ProjectId.fromString(it) },
        projectName = selectedProject?.name,
        projectColor = selectedProject?.color,
        tags = draft.tagIds.map { TagId.fromString(it) }.toImmutableList(),
        checklist = checklistItems.toImmutableList(),
        attachments = attachmentItems.toImmutableList(),
        recurrence = draft.recurrence,
        // The draft's reminder is the offset the person picked; it becomes the
        // task's reminder when the draft is saved.
        reminderState =
            draft.reminderOffset
                ?.let { ReminderOffsetState.Known(it) }
                ?: ReminderOffsetState.None,
        isPinned = draft.isPinned,
        notificationsEnabled = notificationsEnabled,
        estimateMinutes = draft.estimateMinutes,
        blockedBy = persistentSetOf(),
        relatedTasks = persistentListOf(),
    )
}

/**
 * Projects task-create actions into shared editor callbacks.
 *
 * The screen passes its own navigation/sheet handlers; this function wires draft
 * intents and keeps the create-mode omissions explicit (no completion toggle, no
 * attachment file picker before the task exists).
 */
internal fun taskCreateEditorCallbacks(
    onIntent: (TaskCreateIntent) -> Unit,
    onBack: () -> Unit,
    onShowSheet: (TaskEditorSheet) -> Unit,
    searchInternalLinks: suspend (String) -> List<LinkResult>,
): TaskEditorCallbacks =
    TaskEditorCallbacks(
        onBack = onBack,
        onCheckToggle = null,
        searchInternalLinks = searchInternalLinks,
        priority =
            RowCallbacks(
                onChange = { onIntent(TaskCreateIntent.SetPriority(it)) },
                onClick = { onShowSheet(TaskEditorSheet.Priority) },
                onClear = { onIntent(TaskCreateIntent.SetPriority(TaskPriority.None)) },
            ),
        dueDate =
            DateRowCallbacks(
                onChangeDate = { onIntent(TaskCreateIntent.SetDueDate(it)) },
                onChangeTime = { onIntent(TaskCreateIntent.SetDueTime(it)) },
                onClick = { onShowSheet(TaskEditorSheet.Date) },
                onClear = { onIntent(TaskCreateIntent.DueDateCleared) },
                onChangeDates = { dates -> onIntent(TaskCreateIntent.SetDueDates(dates)) },
            ),
        startDate =
            DateRowCallbacks(
                onChangeDate = { onIntent(TaskCreateIntent.SetStartDate(it)) },
                onChangeTime = { onIntent(TaskCreateIntent.SetStartTime(it)) },
                onClick = { onShowSheet(TaskEditorSheet.StartDate) },
                onClear = { onIntent(TaskCreateIntent.SetStartDate(null)) },
            ),
        project =
            RowCallbacks(
                onChange = { onIntent(TaskCreateIntent.SetProject(it)) },
                onClick = { onShowSheet(TaskEditorSheet.Project) },
                onClear = { onIntent(TaskCreateIntent.SetProject(null)) },
            ),
        tags =
            RowCallbacks(
                onChange = { ids -> onIntent(TaskCreateIntent.SetTags(ids)) },
                onClick = { onShowSheet(TaskEditorSheet.Tags) },
                onClear = { onIntent(TaskCreateIntent.SetTags(emptyList())) },
            ),
        recurrence =
            RowCallbacks(
                onChange = { onIntent(TaskCreateIntent.SetRecurrence(it)) },
                onClick = { onShowSheet(TaskEditorSheet.Recurrence) },
                onClear = { onIntent(TaskCreateIntent.SetRecurrence(null)) },
            ),
        // The reminder is a fact of the draft, and the sheet is the surface that
        // edits it — the same one the task detail opens.
        reminder =
            ReminderRowCallbacks(
                onSet = { offset -> onIntent(TaskCreateIntent.SetReminder(offset)) },
                onClear = { onIntent(TaskCreateIntent.ClearReminder) },
                onClick = { onShowSheet(TaskEditorSheet.Reminder) },
            ),
        pin = ToggleCallbacks(onToggle = { onIntent(TaskCreateIntent.PinToggled) }),
        estimate =
            RowCallbacks(
                onChange = { minutes -> onIntent(TaskCreateIntent.SetEstimate(minutes)) },
                onClick = { onShowSheet(TaskEditorSheet.Estimate) },
                onClear = { onIntent(TaskCreateIntent.SetEstimate(null)) },
            ),
        onTimeEntryAdd = null,
        onTimeEntrySave = null,
        checklist =
            ChecklistCallbacks(
                onOpen = { onShowSheet(TaskEditorSheet.Checklist) },
                onAdd = { text -> onIntent(TaskCreateIntent.AddChecklistItem(text)) },
                onToggle = { id -> onIntent(TaskCreateIntent.ToggleChecklistItem(id.value)) },
                onDelete = { id -> onIntent(TaskCreateIntent.RemoveChecklistItem(id.value)) },
            ),
        attachments =
            AttachmentsCallbacks(
                onOpen = { onShowSheet(TaskEditorSheet.Attachments) },
                onAddUrl = { url, title -> onIntent(TaskCreateIntent.AddAttachmentUrl(url, title)) },
                onAttachFile = null,
                onDelete = { id -> onIntent(TaskCreateIntent.RemoveAttachmentUrl(id.value)) },
            ),
        dependencies = null,
        menuItems = persistentListOf(),
    )

internal suspend fun searchTaskCreateInternalLinks(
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

internal fun List<DraftChecklistItem>.toChecklistItems(): List<com.singularity.todo.feature.checklist.ChecklistItem> =
    map { draft ->
        com.singularity.todo.feature.checklist.ChecklistItem(
            id = ChecklistItemId.fromString(draft.id),
            taskId = "",
            title = draft.text,
            isCompleted = draft.isChecked,
        )
    }

internal fun List<DraftAttachment>.toAttachments(now: Instant): List<com.singularity.todo.core.attachments.Attachment> =
    map { draft ->
        com.singularity.todo.core.attachments.Attachment(
            id =
                com.singularity.todo.core.attachments
                    .AttachmentId(draft.url),
            taskId =
                com.singularity.todo.feature.tasks.domain.model
                    .TaskId(""),
            userId = com.singularity.todo.core.ids.UserId.anonymous,
            type = com.singularity.todo.core.attachments.AttachmentType.Url,
            url = draft.url,
            title = draft.title ?: "",
            createdAt = now,
            updatedAt = now,
        )
    }
