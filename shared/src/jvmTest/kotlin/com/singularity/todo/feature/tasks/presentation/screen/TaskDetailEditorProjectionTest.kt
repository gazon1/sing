package com.singularity.todo.feature.tasks.presentation.screen

import com.singularity.todo.core.attachments.Attachment
import com.singularity.todo.core.attachments.AttachmentId
import com.singularity.todo.core.attachments.AttachmentType
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.reminders.ReminderOffset
import com.singularity.todo.core.reminders.ReminderOffsetState
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.feature.attachments.AttachmentsIntent
import com.singularity.todo.feature.notes.Note
import com.singularity.todo.feature.notes.NoteId
import com.singularity.todo.feature.projects.domain.model.Project
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.reminders.Reminder
import com.singularity.todo.feature.reminders.ReminderId
import com.singularity.todo.feature.reminders.ReminderType
import com.singularity.todo.feature.search.domain.port.InternalLinkRepository
import com.singularity.todo.feature.tags.Tag
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tasks.domain.model.DependencyVerb
import com.singularity.todo.feature.tasks.domain.model.RecurrenceSpec
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskPriority
import com.singularity.todo.feature.tasks.domain.model.TaskWorkflowState
import com.singularity.todo.feature.tasks.domain.state.ScheduleChange
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import com.singularity.todo.feature.tasks.domain.state.TaskEditorSheet
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskEditorCallbacks
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskEditorMenuItem
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskOptionalProperty
import com.singularity.todo.feature.tasks.presentation.state.TaskDetailUi
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant
import org.junit.jupiter.api.Tag as JUnitTag

@JUnitTag("fast")
class TaskDetailEditorProjectionTest {
    private val now = Instant.parse("2026-05-29T12:00:00Z")
    private val taskId = TaskId("task-1")
    private val userId = UserId.anonymous

    private companion object {
        /** The labels the menu is built from; the words themselves are not the claim. */
        const val SHARE = "Share"
        const val ARCHIVE = "Archive"
        const val DELETE = "Delete"
        const val RESTORE = "Restore"
    }

    @Test
    fun `model projects detail fields and optional state`() {
        val project = project()
        val tag = tag()
        val reminder = reminder(offsetMinutes = 15)
        val attachment = attachment()
        val related = task(id = "related", title = "Related")
        val recurrence =
            RecurrenceSpec.Interval(
                base = RecurrenceSpec.RecurrenceBase.FROM_DUE,
                amount = 1,
                unit = DateTimeUnit.DAY,
            )
        val ui =
            detailUi(
                task =
                    task(
                        priority = TaskPriority.High,
                        dueDate = LocalDate(2026, 6, 1),
                        dueTime = LocalTime(9, 30),
                        startDate = LocalDate(2026, 5, 30),
                        startTime = LocalTime(8, 0),
                        projectId = project.id,
                        isPinned = true,
                        estimateMinutes = 45,
                        recurrence = recurrence,
                        workflowState = TaskWorkflowState.InProgress,
                        someday = true,
                        endDate = LocalDate(2026, 6, 2),
                    ),
                project = project,
                tags = persistentListOf(tag),
                reminders = persistentListOf(reminder),
                blockedBy = persistentSetOf(TaskId("dep-1")),
                followsUp = persistentSetOf(TaskId("dep-2")),
                relatedTasks = persistentListOf(related),
            )

        val model =
            taskDetailEditorModel(
                ui = ui,
                attachments = listOf(attachment),
                hasNotificationPermission = false,
                hiddenProperties = listOf(TaskOptionalProperty.WorkflowState),
            )

        assertEquals(taskId, model.taskId)
        assertEquals(TaskPriority.High, model.priority)
        assertEquals(LocalDate(2026, 6, 1), model.dueDate)
        assertEquals(LocalTime(9, 30), model.dueTime)
        assertEquals(LocalDate(2026, 5, 30), model.startDate)
        assertEquals(LocalTime(8, 0), model.startTime)
        assertEquals(project.id, model.project)
        assertEquals("Work", model.projectName)
        assertEquals(project.color, model.projectColor)
        assertEquals(listOf(tag.id), model.tags)
        assertEquals(recurrence, model.recurrence)
        assertTrue(model.isPinned)
        assertEquals(45, model.estimateMinutes)
        assertEquals(setOf(TaskId("dep-1")), model.blockedBy)
        assertEquals(setOf(TaskId("dep-2")), model.followsUp)
        assertEquals(TaskWorkflowState.InProgress, model.workflowState)
        assertEquals(listOf(related), model.relatedTasks)
        assertEquals(listOf(attachment), model.attachments)
        assertTrue(model.someday)
        assertEquals(LocalDate(2026, 6, 2), model.deadline)
        assertEquals(ReminderOffsetState.Known(ReminderOffset.FIFTEEN_MIN), model.reminderState)
        assertFalse(model.notificationsEnabled)
        assertEquals(listOf(TaskOptionalProperty.WorkflowState), model.moreParameters)
    }

    @Test
    fun `model keeps unknown reminder and permission state`() {
        val ui = detailUi(reminders = persistentListOf(reminder(offsetMinutes = 7)))

        val model =
            taskDetailEditorModel(
                ui = ui,
                attachments = emptyList(),
                hasNotificationPermission = true,
                hiddenProperties = emptyList(),
            )

        assertEquals(ReminderOffsetState.Unknown(7), model.reminderState)
        assertTrue(model.notificationsEnabled)
        assertTrue(model.moreParameters.isEmpty())
    }

    @Test
    fun `internal link search returns notes then tasks`() =
        runTest {
            val repo =
                FakeInternalLinkRepository(
                    notes = listOf(note("n1", "Note A")),
                    tasks = listOf(task(id = "t1", title = "Task A")),
                )

            val results = searchTaskDetailInternalLinks(repo, "a")

            assertEquals(listOf("n1", "t1"), results.map { it.id })
            assertEquals(listOf("Note A", "Task A"), results.map { it.title })
        }

    @Test
    fun `callbacks wire schedule reminder and attachment actions`() {
        val intents = mutableListOf<TaskDetailIntent.Domain>()
        val attachmentIntents = mutableListOf<AttachmentsIntent>()
        val sheets = mutableListOf<TaskEditorSheet>()
        var pickAttachmentCalls = 0
        val callbacks =
            taskDetailEditorCallbacks(
                bindings =
                    TaskDetailEditorBindings(
                        taskId = taskId,
                        onIntent = { intents += it },
                        onAttachmentIntent = { attachmentIntents += it },
                        showSheet = { sheets += it },
                        pickAttachment = { pickAttachmentCalls++ },
                        internalLinkRepo = FakeInternalLinkRepository(emptyList(), emptyList()),
                        hasNotificationPermission = true,
                        requestNotificationPermission = { error("should not request permission") },
                        notificationSettingsSupported = false,
                        openNotificationSettings = { error("settings unsupported") },
                        visibleProperties = emptySet(),
                        onMoreParameterSelected = {},
                        onAskAi = {},
                        menuItems = persistentListOf(),
                    ),
                bannerSections = null,
                extraSections = null,
                onBack = {},
            )

        callbacks.dueDate.onChangeDate(LocalDate(2026, 6, 1))
        callbacks.dueDate.onChangeTime(LocalTime(9, 30))
        callbacks.dueDate.onClick?.invoke()
        callbacks.dueDate.onClear?.invoke()
        callbacks.reminder?.onSet?.invoke(ReminderOffset.FIFTEEN_MIN)
        callbacks.reminder?.onClear?.invoke()
        callbacks.reminder?.onClick?.invoke()
        callbacks.deadline?.onClick?.invoke()
        callbacks.deadline?.onClear?.invoke()
        callbacks.attachments?.onOpen?.invoke()
        callbacks.attachments?.onAddUrl?.invoke("https://example.test", "Example")
        callbacks.attachments?.onAttachFile?.invoke()
        callbacks.attachments?.onDelete?.invoke(AttachmentId("a1"))

        val expectedIntents: List<TaskDetailIntent.Domain> =
            listOf(
                TaskDetailIntent.Domain.SetSchedule(
                    dueDate = ScheduleChange.Value(LocalDate(2026, 6, 1)),
                ),
                TaskDetailIntent.Domain.SetSchedule(
                    dueTime = ScheduleChange.Value(LocalTime(9, 30)),
                ),
                TaskDetailIntent.Domain.SetSchedule(
                    dueDate = ScheduleChange.Value<LocalDate?>(null),
                ),
                TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN),
                TaskDetailIntent.Domain.DeleteReminder,
                TaskDetailIntent.Domain.SetSchedule(
                    deadline = ScheduleChange.Value<LocalDate?>(null),
                ),
            )
        assertEquals(expectedIntents, intents)
        assertEquals(
            listOf(
                AttachmentsIntent.AddUrl(taskId, "https://example.test", "Example"),
                AttachmentsIntent.Delete(AttachmentId("a1")),
            ),
            attachmentIntents,
        )
        assertEquals(
            listOf(
                TaskEditorSheet.Date,
                TaskEditorSheet.Reminder,
                TaskEditorSheet.Deadline,
                TaskEditorSheet.Attachments,
            ),
            sheets,
        )
        assertEquals(1, pickAttachmentCalls)
    }

    @Test
    fun `callbacks wire the rows of the editor`() {
        val recorder = Recorder()
        val callbacks = recorder.callbacks(visibleProperties = setOf(TaskOptionalProperty.WorkflowState))

        callbacks.startDate?.onChangeDate?.invoke(LocalDate(2026, 6, 2))
        callbacks.startDate?.onChangeTime?.invoke(LocalTime(8, 0))
        callbacks.startDate?.onClick?.invoke()
        callbacks.startDate?.onClear?.invoke()
        callbacks.project?.onChange?.invoke(ProjectId("p1"))
        callbacks.project?.onClick?.invoke()
        callbacks.project?.onClear?.invoke()
        callbacks.tags?.onChange?.invoke(listOf(TagId("tag-1")))
        callbacks.tags?.onClick?.invoke()
        callbacks.tags?.onClear?.invoke()
        callbacks.recurrence?.onClick?.invoke()
        callbacks.recurrence?.onClear?.invoke()
        callbacks.estimate?.onChange?.invoke(30)
        callbacks.estimate?.onClick?.invoke()
        callbacks.estimate?.onClear?.invoke()
        callbacks.pin?.onToggle?.invoke()
        callbacks.dependencies?.onChange?.invoke(mapOf(TaskId("dep-1") to DependencyVerb.BLOCKS))
        callbacks.priority.onChange(TaskPriority.High)
        callbacks.priority.onClick?.invoke()
        callbacks.priority.onClear?.invoke()
        callbacks.workflowState?.onChange?.invoke(TaskWorkflowState.InProgress)
        callbacks.workflowState?.onClick?.invoke()

        assertEquals(
            listOf(
                TaskEditorSheet.StartDate,
                TaskEditorSheet.Project,
                TaskEditorSheet.Tags,
                TaskEditorSheet.Recurrence,
                TaskEditorSheet.Estimate,
                TaskEditorSheet.Priority,
                TaskEditorSheet.WorkflowState,
            ),
            recorder.sheets,
        )
        assertTrue(TaskDetailIntent.Domain.SetStartDate(LocalDate(2026, 6, 2)) in recorder.intents)
        assertTrue(TaskDetailIntent.Domain.SetStartTime(LocalTime(8, 0)) in recorder.intents)
        assertTrue(TaskDetailIntent.Domain.SetStartDate(null) in recorder.intents)
        assertTrue(TaskDetailIntent.Domain.SetProject(ProjectId("p1")) in recorder.intents)
        assertTrue(TaskDetailIntent.Domain.SetProject(null) in recorder.intents)
        assertTrue(TaskDetailIntent.Domain.SetTags(listOf(TagId("tag-1"))) in recorder.intents)
        assertTrue(TaskDetailIntent.Domain.SetTags(emptyList()) in recorder.intents)
        assertTrue(TaskDetailIntent.Domain.SetRecurrence(null) in recorder.intents)
        assertTrue(TaskDetailIntent.Domain.SetEstimate(30) in recorder.intents)
        assertTrue(TaskDetailIntent.Domain.SetEstimate(null) in recorder.intents)
        assertTrue(TaskDetailIntent.Domain.TogglePinned in recorder.intents)
        assertTrue(
            TaskDetailIntent.Domain.SetDependencyRelations(
                mapOf(TaskId("dep-1") to DependencyVerb.BLOCKS),
            ) in recorder.intents,
        )
        assertTrue(TaskDetailIntent.Domain.SetPriority(TaskPriority.High) in recorder.intents)
        assertTrue(TaskDetailIntent.Domain.SetPriority(TaskPriority.None) in recorder.intents)
        assertTrue(TaskDetailIntent.Domain.SetWorkflowState(TaskWorkflowState.InProgress) in recorder.intents)
    }

    @Test
    fun `callbacks wire navigation permissions and menu actions`() {
        val recorder = Recorder()
        val callbacks = recorder.callbacks()

        callbacks.onBack()
        callbacks.onCheckToggle?.invoke()
        callbacks.onRequestNotificationPermission?.invoke()
        callbacks.onOpenNotificationSettings?.invoke()
        callbacks.onMoreParameterSelected?.invoke(TaskOptionalProperty.Logbook)
        callbacks.onAiClick?.invoke()
        callbacks.menuItems.single().onClick()

        assertEquals(1, recorder.backCalls)
        assertEquals(1, recorder.askAiCalls)
        assertEquals(1, recorder.requestPermissionCalls)
        assertEquals(1, recorder.openSettingsCalls)
        assertEquals(listOf(TaskOptionalProperty.Logbook), recorder.selectedProperties)
        assertTrue(callbacks.extraSections != null)
        assertTrue(TaskDetailIntent.Domain.ToggleComplete in recorder.intents)
        assertTrue(TaskDetailIntent.Domain.Archive in recorder.intents)
    }

    /**
     * The wires the callbacks are bound to, and what they recorded.
     */
    @Test
    fun `the overflow menu offers the share for a task and for an archived one`() {
        // The task detail is a place a task is shared from, and the row has to be
        // there for a task that is in the trash as well — a person who wants to
        // send it on does not restore it first.
        val intents = mutableListOf<TaskDetailIntent.Domain>()
        val live =
            taskDetailMenuItems(
                isTrashed = false,
                shareLabel = SHARE,
                archiveLabel = ARCHIVE,
                deleteLabel = DELETE,
                restoreLabel = RESTORE,
            ) { intents += it }
        val archived =
            taskDetailMenuItems(
                isTrashed = true,
                shareLabel = SHARE,
                archiveLabel = ARCHIVE,
                deleteLabel = DELETE,
                restoreLabel = RESTORE,
            ) { intents += it }

        assertTrue(
            live.any { it.testTag == TestTags.EditorOverflow.SHARE },
            "the live task's menu offers the share: ${live.map { it.testTag }}",
        )
        assertTrue(
            archived.any { it.testTag == TestTags.EditorOverflow.SHARE },
            "the archived task's menu offers the share: ${archived.map { it.testTag }}",
        )
        // The destructive rows are untouched by the share.
        assertTrue(live.any { it.testTag == TestTags.EditorOverflow.ARCHIVE })
        assertTrue(live.any { it.testTag == TestTags.EditorOverflow.DELETE })
        assertTrue(archived.any { it.testTag == TestTags.EditorOverflow.RESTORE })

        live.first { it.testTag == TestTags.EditorOverflow.SHARE }.onClick()
        assertEquals(listOf<TaskDetailIntent.Domain>(TaskDetailIntent.Domain.Share), intents)
    }

    private inner class Recorder {
        val intents = mutableListOf<TaskDetailIntent.Domain>()
        val sheets = mutableListOf<TaskEditorSheet>()
        val selectedProperties = mutableListOf<TaskOptionalProperty>()
        var backCalls = 0
        var askAiCalls = 0
        var requestPermissionCalls = 0
        var openSettingsCalls = 0

        fun callbacks(visibleProperties: Set<TaskOptionalProperty> = emptySet()): TaskEditorCallbacks =
            taskDetailEditorCallbacks(
                bindings =
                    TaskDetailEditorBindings(
                        taskId = taskId,
                        onIntent = { intents += it },
                        onAttachmentIntent = {},
                        showSheet = { sheets += it },
                        pickAttachment = {},
                        internalLinkRepo = FakeInternalLinkRepository(emptyList(), emptyList()),
                        hasNotificationPermission = false,
                        requestNotificationPermission = { requestPermissionCalls++ },
                        notificationSettingsSupported = true,
                        openNotificationSettings = { openSettingsCalls++ },
                        visibleProperties = visibleProperties,
                        onMoreParameterSelected = { selectedProperties += it },
                        onAskAi = { askAiCalls++ },
                        menuItems =
                            persistentListOf(
                                TaskEditorMenuItem(
                                    label = "archive",
                                    onClick = { intents += TaskDetailIntent.Domain.Archive },
                                ),
                            ),
                    ),
                bannerSections = null,
                extraSections = {},
                onBack = { backCalls++ },
            )
    }

    private fun detailUi(
        task: Task = task(),
        project: Project? = null,
        tags: ImmutableList<Tag> = persistentListOf(),
        reminders: ImmutableList<Reminder> = persistentListOf(),
        blockedBy: ImmutableSet<TaskId> = persistentSetOf(),
        followsUp: ImmutableSet<TaskId> = persistentSetOf(),
        relatedTasks: ImmutableList<Task> = persistentListOf(),
    ): TaskDetailUi =
        TaskDetailUi(
            task = task,
            project = project,
            tags = tags,
            reminders = reminders,
            blockedBy = blockedBy,
            followsUp = followsUp,
            relatedTasks = relatedTasks,
        )

    private fun project(): Project =
        Project(
            id = ProjectId("p1"),
            name = "Work",
            color = 0xFF112233.toInt(),
            createdAt = now,
            updatedAt = now,
            userId = userId,
        )

    private fun tag(): Tag =
        Tag(
            id = TagId("tag-1"),
            name = "tag",
            color = 0,
            createdAt = now,
            updatedAt = now,
            userId = userId,
        )

    private fun note(
        id: String,
        title: String,
    ): Note =
        Note(
            id = NoteId(id),
            userId = userId,
            title = title,
            createdAt = now,
            updatedAt = now,
        )

    private fun reminder(offsetMinutes: Int): Reminder =
        Reminder(
            id = ReminderId("r1"),
            taskId = taskId,
            userId = userId,
            type = ReminderType.Gentle,
            offsetMinutes = offsetMinutes,
            fireAt = now.toEpochMilliseconds(),
            recurringPattern = null,
        )

    private fun attachment(): Attachment =
        Attachment(
            id = AttachmentId("a1"),
            taskId = taskId,
            userId = userId,
            type = AttachmentType.Url,
            url = "https://example.test",
            title = "Example",
            createdAt = now,
            updatedAt = now,
        )

    private fun task(
        id: String = taskId.value,
        title: String = "Task",
        priority: TaskPriority = TaskPriority.None,
        dueDate: LocalDate? = null,
        dueTime: LocalTime? = null,
        startDate: LocalDate? = null,
        startTime: LocalTime? = null,
        projectId: ProjectId? = null,
        isPinned: Boolean = false,
        estimateMinutes: Int? = null,
        recurrence: RecurrenceSpec? = null,
        workflowState: TaskWorkflowState = TaskWorkflowState.Open,
        someday: Boolean = false,
        endDate: LocalDate? = null,
    ): Task =
        Task(
            id = TaskId(id),
            userId = userId,
            title = title,
            priority = priority,
            dueDate = dueDate,
            dueTime = dueTime,
            startDate = startDate,
            startTime = startTime,
            projectId = projectId,
            isPinned = isPinned,
            estimateMinutes = estimateMinutes,
            recurrence = recurrence,
            workflowState = workflowState,
            someday = someday,
            endDate = endDate,
            createdAt = now,
            updatedAt = now,
        )

    private class FakeInternalLinkRepository(private val notes: List<Note>, private val tasks: List<Task>) :
        InternalLinkRepository {
        override suspend fun searchNotes(
            query: String,
            mode: com.singularity.todo.core.search.SearchMode,
        ): List<Note> = notes

        override suspend fun searchTasks(
            query: String,
            mode: com.singularity.todo.core.search.SearchMode,
        ): List<Task> = tasks

        override suspend fun getBacklinkNotes(noteId: String): List<Note> = emptyList()

        override suspend fun getBacklinkTasks(taskId: String): List<Task> = emptyList()

        override suspend fun getNotesLinkingToTask(taskId: String): List<Note> = emptyList()
    }
}
