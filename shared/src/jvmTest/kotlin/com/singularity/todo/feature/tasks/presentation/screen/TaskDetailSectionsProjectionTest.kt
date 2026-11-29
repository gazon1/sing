package com.singularity.todo.feature.tasks.presentation.screen

import androidx.navigation3.runtime.NavBackStack
import com.singularity.todo.core.attachments.Attachment
import com.singularity.todo.core.attachments.AttachmentId
import com.singularity.todo.core.attachments.AttachmentType
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.attachments.AttachmentsIntent
import com.singularity.todo.feature.checklist.ChecklistItem
import com.singularity.todo.feature.checklist.ChecklistItemId
import com.singularity.todo.feature.nav.TasksRoute
import com.singularity.todo.feature.notes.Note
import com.singularity.todo.feature.notes.NoteId
import com.singularity.todo.feature.tags.Tag
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tasks.domain.model.DependencyVerb
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import com.singularity.todo.feature.tasks.domain.state.TaskEditorSheet
import com.singularity.todo.feature.tasks.presentation.components.detail.RelatedTaskItemUi
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskOptionalProperty
import com.singularity.todo.feature.tasks.presentation.nav.TasksNavigator
import com.singularity.todo.feature.tasks.presentation.state.TaskDetailUi
import com.singularity.todo.feature.timetracking.domain.model.TaskTimeSlotState
import kotlinx.collections.immutable.persistentListOf
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import org.junit.jupiter.api.Tag as JUnitTag

/**
 * The projections the task-detail sections read from.
 *
 * The sections do not see the coordinator, the attachments ViewModel or the
 * navigator: they see a model and a set of actions. These tests hold the two
 * ends of that seam — the loaded task on one side, the owners on the other.
 */
@JUnitTag("fast")
class TaskDetailSectionsProjectionTest {
    private val now = Instant.parse("2026-05-29T12:00:00Z")
    private val taskId = TaskId("task-1")
    private val userId = UserId.anonymous

    @Test
    fun `model carries the values the sections render`() {
        val tag = tag()
        val checklistItem = checklistItem()
        val subtask = task(id = "sub-1", title = "Sub")
        val attachment = attachment()
        val linkedNote = note("n1", "Note")
        val linkedTask = task(id = "t2", title = "Linked")
        val seriesMember = task(id = "t3", title = "Series")
        val relations =
            TaskDetailRelations(
                items =
                    persistentListOf(
                        RelatedTaskItemUi(
                            id = TaskId("dep-1"),
                            title = "Dep",
                            verb = DependencyVerb.BLOCKS,
                            projectName = "P",
                            canOpen = true,
                        ),
                    ),
                current = mapOf(TaskId("dep-1") to DependencyVerb.BLOCKS),
            )
        val ui =
            TaskDetailUi(
                task = task(dueDate = LocalDate(2026, 6, 1)),
                tags = persistentListOf(tag),
                checklist = persistentListOf(checklistItem),
                subtasks = persistentListOf(subtask),
                linkedNotes = persistentListOf(linkedNote),
                linkedTasks = persistentListOf(linkedTask),
                seriesMembers = persistentListOf(seriesMember),
                timeSlotState = TaskTimeSlotState.Idle,
            )

        val model =
            taskDetailSectionsModel(
                ui = ui,
                relations = relations,
                visibleProperties = setOf(TaskOptionalProperty.Attachments),
                expandedProperties = setOf(TaskOptionalProperty.Logbook),
                attachments = listOf(attachment),
                now = now,
            )

        assertEquals(taskId, model.taskId)
        assertEquals(relations, model.relations)
        assertEquals(setOf(TaskOptionalProperty.Attachments), model.visibleProperties)
        assertEquals(setOf(TaskOptionalProperty.Logbook), model.expandedProperties)
        assertEquals(listOf(tag), model.tags)
        assertEquals(ui.task.recurrence, model.recurrence)
        assertEquals(LocalDate(2026, 6, 1), model.dueDate)
        assertEquals(listOf(checklistItem), model.checklist)
        assertEquals(listOf(subtask), model.subtasks)
        assertEquals(listOf(attachment), model.attachments)
        assertEquals(listOf(linkedNote), model.linkedNotes)
        assertEquals(listOf(linkedTask), model.linkedTasks)
        assertEquals(listOf(seriesMember), model.seriesMembers)
        assertEquals(TaskTimeSlotState.Idle, model.timeSlotState)
        assertTrue(model.logbookEntries.isEmpty())
        assertEquals(now, model.now)
    }

    @Test
    fun `actions forward to the intents the editor owns`() {
        val intents = mutableListOf<TaskDetailIntent.Domain>()
        val attachmentIntents = mutableListOf<AttachmentsIntent>()
        val sheets = mutableListOf<TaskEditorSheet>()
        val toggled = mutableListOf<TaskOptionalProperty>()
        var timeSheetShown = false
        val navigator = RecordingNavigator()

        val actions =
            taskDetailSectionsActions(
                onIntent = { intents += it },
                onAttachmentIntent = { attachmentIntents += it },
                showSheet = { sheets += it },
                navigator = navigator,
                onShowTimeEntrySheet = { timeSheetShown = true },
                onToggleSection = { toggled += it },
            )

        actions.onShowRelationsSheet()
        actions.onSetDependencyRelations(mapOf(TaskId("dep-1") to DependencyVerb.BLOCKS))
        actions.onRemoveTag(TagId("tag-1"))
        actions.onToggleChecklistItem(checklistItem())
        actions.onDeleteChecklistItem(ChecklistItemId.fromString("c1"))
        actions.onAddChecklistItem("Item")
        actions.onToggleSubtask(task(id = "sub-1"))
        actions.onDeleteSubtask(task(id = "sub-1"))
        actions.onAddSubtask("Sub")
        actions.onApplyToAllOccurrences()
        actions.onDetachFromSeries()
        actions.onDeleteSeries()
        actions.onStartTimeTracking()
        actions.onStopTimeTracking()
        actions.onShowAttachmentsSheet()
        actions.onDeleteAttachment(AttachmentId("a1"))
        actions.onShowTimeEntrySheet()
        actions.onToggleSection(TaskOptionalProperty.Logbook)

        assertEquals(
            listOf(
                TaskEditorSheet.Dependencies,
                TaskEditorSheet.Attachments,
            ),
            sheets,
        )
        assertEquals(
            listOf(
                TaskDetailIntent.Domain.SetDependencyRelations(mapOf(TaskId("dep-1") to DependencyVerb.BLOCKS)),
                TaskDetailIntent.Domain.RemoveTag(TagId("tag-1")),
                TaskDetailIntent.Domain.ToggleChecklistItem(checklistItem()),
                TaskDetailIntent.Domain.DeleteChecklistItem(ChecklistItemId.fromString("c1")),
                TaskDetailIntent.Domain.AddChecklistItem("Item"),
                TaskDetailIntent.Domain.ToggleSubtask(task(id = "sub-1")),
                TaskDetailIntent.Domain.DeleteSubtask(task(id = "sub-1")),
                TaskDetailIntent.Domain.AddSubtask("Sub"),
                TaskDetailIntent.Domain.ApplyToAllOccurrences,
                TaskDetailIntent.Domain.DetachFromSeries,
                TaskDetailIntent.Domain.DeleteSeries,
                TaskDetailIntent.Domain.Start,
                TaskDetailIntent.Domain.Stop,
            ),
            intents,
        )
        assertEquals(
            listOf<AttachmentsIntent>(AttachmentsIntent.Delete(AttachmentId("a1"))),
            attachmentIntents,
        )
        assertTrue(timeSheetShown)
        assertEquals(listOf(TaskOptionalProperty.Logbook), toggled)
    }

    @Test
    fun `actions reach the navigation the sections need`() {
        val navigator = RecordingNavigator()

        val actions =
            taskDetailSectionsActions(
                onIntent = {},
                onAttachmentIntent = {},
                showSheet = {},
                navigator = navigator,
                onShowTimeEntrySheet = {},
                onToggleSection = {},
            )

        actions.onOpenTask(TaskId("t2"))
        actions.onOpenNote(NoteId("n1"))
        actions.onOpenAttachment(AttachmentId("a1"))
        actions.onCreateNoteForTask(TaskId("task-1"))

        assertEquals(listOf(TaskId("t2")), navigator.openedDetails)
        assertEquals(listOf(NoteId("n1")), navigator.openedNotes)
        assertEquals(listOf(AttachmentId("a1")), navigator.openedAttachments)
        assertEquals(listOf(TaskId("task-1")), navigator.createdNotes)
    }

    private fun task(
        id: String = taskId.value,
        title: String = "Task",
        dueDate: LocalDate? = null,
    ): Task =
        Task(
            id = TaskId(id),
            userId = userId,
            title = title,
            dueDate = dueDate,
            createdAt = now,
            updatedAt = now,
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

    private fun checklistItem(): ChecklistItem =
        ChecklistItem(
            id = ChecklistItemId.fromString("c1"),
            taskId = taskId.value,
            title = "Item",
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

    /**
     * A navigator that records where the sections asked to go.
     */
    private class RecordingNavigator :
        TasksNavigator(
            backStack = NavBackStack(TasksRoute.Create(), TasksRoute.Create()),
            onExitGraph = {},
        ) {
        val openedDetails = mutableListOf<TaskId>()
        val openedNotes = mutableListOf<NoteId>()
        val openedAttachments = mutableListOf<AttachmentId>()
        val createdNotes = mutableListOf<TaskId>()

        override fun openDetail(id: TaskId) {
            openedDetails += id
        }

        override fun openNote(noteId: NoteId) {
            openedNotes += noteId
        }

        override fun openAttachment(attachmentId: AttachmentId) {
            openedAttachments += attachmentId
        }

        override fun openCreateNote(taskId: TaskId) {
            createdNotes += taskId
        }
    }
}
