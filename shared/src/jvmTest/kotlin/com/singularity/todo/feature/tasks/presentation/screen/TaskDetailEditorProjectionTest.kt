package com.singularity.todo.feature.tasks.presentation.screen

import com.singularity.todo.core.attachments.Attachment
import com.singularity.todo.core.attachments.AttachmentId
import com.singularity.todo.core.attachments.AttachmentType
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.reminders.ReminderOffset
import com.singularity.todo.core.reminders.ReminderOffsetState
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
import com.singularity.todo.feature.tasks.domain.model.RecurrenceSpec
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskPriority
import com.singularity.todo.feature.tasks.domain.model.TaskWorkflowState
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskOptionalProperty
import com.singularity.todo.feature.tasks.presentation.state.TaskDetailUi
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import org.junit.jupiter.api.Tag as JUnitTag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

@JUnitTag("fast")
class TaskDetailEditorProjectionTest {
    private val now = Instant.parse("2026-05-29T12:00:00Z")
    private val taskId = TaskId("task-1")
    private val userId = UserId.anonymous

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
    fun `link preview url uses primary url in title`() {
        assertEquals(
            "https://example.test/path",
            taskDetailLinkPreviewUrl("See https://example.test/path now"),
        )
        assertNull(taskDetailLinkPreviewUrl("No links here"))
    }

    @Test
    fun `internal link search returns notes then tasks`() = runBlocking {
        val repo =
            FakeInternalLinkRepository(
                notes = listOf(note("n1", "Note A")),
                tasks = listOf(task(id = "t1", title = "Task A")),
            )

        val results = searchTaskDetailInternalLinks(repo, "a")

        assertEquals(listOf("n1", "t1"), results.map { it.id })
        assertEquals(listOf("Note A", "Task A"), results.map { it.title })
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

    private fun note(id: String, title: String): Note =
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

    private class FakeInternalLinkRepository(
        private val notes: List<Note>,
        private val tasks: List<Task>,
    ) : InternalLinkRepository {
        override suspend fun searchNotes(query: String, mode: com.singularity.todo.core.search.SearchMode): List<Note> = notes

        override suspend fun searchTasks(query: String, mode: com.singularity.todo.core.search.SearchMode): List<Task> = tasks

        override suspend fun getBacklinkNotes(noteId: String): List<Note> = emptyList()

        override suspend fun getBacklinkTasks(taskId: String): List<Task> = emptyList()

        override suspend fun getNotesLinkingToTask(taskId: String): List<Note> = emptyList()
    }
}
