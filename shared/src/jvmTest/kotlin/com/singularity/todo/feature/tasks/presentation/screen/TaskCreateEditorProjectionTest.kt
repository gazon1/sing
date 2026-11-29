package com.singularity.todo.feature.tasks.presentation.screen

import com.singularity.todo.core.text.FieldOwnedText
import com.singularity.todo.core.ui.DraftUiState
import com.singularity.todo.feature.projects.domain.model.Project
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.tasks.domain.model.TaskPriority
import com.singularity.todo.feature.tasks.domain.state.DraftAttachment
import com.singularity.todo.feature.tasks.domain.state.DraftChecklistItem
import com.singularity.todo.feature.tasks.domain.state.DueDateOption
import com.singularity.todo.feature.tasks.domain.state.TaskCreateIntent
import com.singularity.todo.feature.tasks.domain.state.TaskDraft
import com.singularity.todo.feature.tasks.domain.state.TaskEditorSheet
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

@Tag("fast")
class TaskCreateEditorProjectionTest {
    private val now = Instant.parse("2026-05-29T12:00:00Z")

    @Test
    fun `model projects create draft fields and keeps create-only shape`() {
        val projectId = ProjectId("p1")
        val project =
            Project(
                id = projectId,
                name = "Work",
                color = 0xFF112233.toInt(),
                createdAt = now,
                updatedAt = now,
                userId = com.singularity.todo.core.ids.UserId.anonymous,
            )
        val draft =
            TaskDraft(
                title = FieldOwnedText.empty().seeded("Ship it"),
                priority = TaskPriority.High,
                dueDate = DueDateOption.Custom(LocalDate(2026, 6, 1), "1 Jun"),
                extraDueDates = listOf(LocalDate(2026, 6, 2)),
                dueTime = LocalTime(9, 30),
                projectId = projectId.value,
                tagIds = listOf("t1", "t2"),
                checklist = listOf(DraftChecklistItem(id = "c1", text = "check")),
                attachments = listOf(DraftAttachment(url = "https://x.test", title = "X")),
                isPinned = true,
                estimateMinutes = 45,
            )
        val state = DraftUiState(draft = draft)

        val model = taskCreateEditorModel(state = state, selectedProject = project, now = now)

        assertNull(model.taskId)
        assertTrue(model.multiDateEnabled)
        assertEquals(TaskPriority.High, model.priority)
        assertEquals(LocalDate(2026, 6, 1), model.dueDate)
        assertEquals(listOf(LocalDate(2026, 6, 1), LocalDate(2026, 6, 2)), model.dueDates)
        assertEquals(LocalTime(9, 30), model.dueTime)
        assertEquals(projectId, model.project)
        assertEquals("Work", model.projectName)
        assertEquals(0xFF112233.toInt(), model.projectColor)
        assertEquals(listOf("t1", "t2"), model.tags.map { it.value })
        assertEquals(1, model.checklist.size)
        assertEquals("check", model.checklist.single().title)
        assertEquals(1, model.attachments.size)
        assertEquals("https://x.test", model.attachments.single().url)
        assertTrue(model.isPinned)
        assertEquals(45, model.estimateMinutes)
    }

    @Test
    fun `callbacks forward create intents and expose create omissions`() {
        val intents = mutableListOf<TaskCreateIntent>()
        val sheets = mutableListOf<TaskEditorSheet>()
        var back = false

        val callbacks =
            taskCreateEditorCallbacks(
                onIntent = { intents += it },
                onBack = { back = true },
                onShowSheet = { sheets += it },
                searchInternalLinks = { emptyList() },
            )

        callbacks.onBack()
        callbacks.priority.onChange(TaskPriority.Low)
        callbacks.priority.onClick?.invoke()
        callbacks.priority.onClear?.invoke()
        callbacks.dueDate.onChangeDate(LocalDate(2026, 7, 1))
        callbacks.dueDate.onClear?.invoke()
        callbacks.tags?.onChange?.invoke(
            listOf(
                com.singularity.todo.feature.tags
                    .TagId("tag-1"),
            ),
        )
        callbacks.checklist?.onAdd?.invoke("item")
        callbacks.attachments?.onAddUrl?.invoke("https://a.test", "A")

        assertTrue(back)
        assertNull(callbacks.onCheckToggle)
        assertNull(callbacks.attachments?.onAttachFile)
        assertNull(callbacks.dependencies)
        assertTrue(intents.any { it is TaskCreateIntent.SetPriority && it.priority == TaskPriority.Low })
        assertTrue(intents.any { it == TaskCreateIntent.SetPriority(TaskPriority.None) })
        assertTrue(intents.any { it is TaskCreateIntent.SetDueDate && it.date == LocalDate(2026, 7, 1) })
        assertTrue(intents.any { it == TaskCreateIntent.DueDateCleared })
        assertTrue(
            intents.any {
                it is TaskCreateIntent.SetTags &&
                    it.tagIds ==
                    listOf(
                        com.singularity.todo.feature.tags
                            .TagId("tag-1"),
                    )
            },
        )
        assertTrue(intents.any { it is TaskCreateIntent.AddChecklistItem && it.text == "item" })
        assertTrue(
            intents.any {
                it is TaskCreateIntent.AddAttachmentUrl && it.url == "https://a.test" &&
                    it.title == "A"
            },
        )
        assertTrue(TaskEditorSheet.Priority in sheets)
        assertFalse(callbacks.bottomBar != null)
    }
}
