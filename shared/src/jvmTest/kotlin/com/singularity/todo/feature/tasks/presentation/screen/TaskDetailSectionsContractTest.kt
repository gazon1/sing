package com.singularity.todo.feature.tasks.presentation.screen

import com.singularity.todo.core.attachments.Attachment
import com.singularity.todo.core.attachments.AttachmentId
import com.singularity.todo.core.attachments.AttachmentType
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.checklist.ChecklistItem
import com.singularity.todo.feature.checklist.ChecklistItemId
import com.singularity.todo.feature.notes.Note
import com.singularity.todo.feature.notes.NoteId
import com.singularity.todo.feature.tags.Tag
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tasks.domain.model.DependencyVerb
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.presentation.components.detail.RelatedTaskItemUi
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskOptionalProperty
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.LogbookEntry
import com.singularity.todo.feature.timetracking.domain.model.TaskTimeSlotState
import kotlinx.collections.immutable.persistentListOf
import org.junit.jupiter.api.Tag as JUnitTag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

@JUnitTag("fast")
class TaskDetailSectionsContractTest {
    @Test
    fun `sections model keeps only rendered values`() {
        val taskId = TaskId("task-1")
        val now = Instant.parse("2026-05-29T12:00:00Z")
        val model =
            TaskDetailSectionsModel(
                taskId = taskId,
                relations =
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
                    ),
                visibleProperties = setOf(TaskOptionalProperty.Attachments),
                expandedProperties = setOf(TaskOptionalProperty.Attachments),
                tags =
                    persistentListOf(
                        Tag(
                            id = TagId("tag-1"),
                            name = "tag",
                            color = 0,
                            createdAt = Instant.DISTANT_PAST,
                            updatedAt = Instant.DISTANT_PAST,
                            userId = UserId.anonymous,
                        ),
                    ),
                recurrence = null,
                dueDate = null,
                checklist =
                    persistentListOf(
                        ChecklistItem(
                            id = ChecklistItemId.fromString("c1"),
                            taskId = taskId.value,
                            title = "Item",
                        ),
                    ),
                subtasks =
                    persistentListOf(
                        Task(
                            id = TaskId("sub-1"),
                            userId = UserId.anonymous,
                            title = "Sub",
                            createdAt = Instant.DISTANT_PAST,
                            updatedAt = Instant.DISTANT_PAST,
                        ),
                    ),
                attachments =
                    persistentListOf(
                        Attachment(
                            id = AttachmentId("a1"),
                            taskId = taskId,
                            userId = UserId.anonymous,
                            type = AttachmentType.Url,
                            url = "https://example.test",
                            title = "Example",
                            createdAt = Instant.DISTANT_PAST,
                            updatedAt = Instant.DISTANT_PAST,
                        ),
                    ),
                linkedNotes =
                    persistentListOf(
                        Note(
                            id = NoteId("n1"),
                            userId = UserId.anonymous,
                            title = "N",
                            createdAt = Instant.DISTANT_PAST,
                            updatedAt = Instant.DISTANT_PAST,
                        ),
                    ),
                linkedTasks =
                    persistentListOf(
                        Task(
                            id = TaskId("t2"),
                            userId = UserId.anonymous,
                            title = "T2",
                            createdAt = Instant.DISTANT_PAST,
                            updatedAt = Instant.DISTANT_PAST,
                        ),
                    ),
                seriesMembers =
                    persistentListOf(
                        Task(
                            id = taskId,
                            userId = UserId.anonymous,
                            title = "T1",
                            createdAt = Instant.DISTANT_PAST,
                            updatedAt = Instant.DISTANT_PAST,
                        ),
                    ),
                timeSlotState = TaskTimeSlotState.Idle,
                logbookEntries = persistentListOf<LogbookEntry>(),
                now = now,
            )

        assertEquals(taskId, model.taskId)
        assertEquals(1, model.relations.items.size)
        assertEquals(1, model.checklist.size)
        assertEquals(1, model.attachments.size)
        assertTrue(TaskOptionalProperty.Attachments in model.visibleProperties)
    }

    @Test
    fun `sections actions forward through narrow callbacks`() {
        val calls = mutableListOf<String>()
        val actions =
            TaskDetailSectionsActions(
                onShowRelationsSheet = { calls += "relations" },
                onSetDependencyRelations = { calls += "deps:${it.size}" },
                onOpenTask = { calls += "openTask:${it.value}" },
                onRemoveTag = { calls += "removeTag:${it.value}" },
                onToggleChecklistItem = { calls += "toggleCheck:${it.id.value}" },
                onDeleteChecklistItem = { calls += "deleteCheck:${it.value}" },
                onAddChecklistItem = { calls += "addCheck:$it" },
                onMoveChecklistItem = { id, _ -> calls += "moveCheck:${id.value}" },
                onToggleSubtask = { calls += "toggleSub:${it.id.value}" },
                onDeleteSubtask = { calls += "deleteSub:${it.id.value}" },
                onAddSubtask = { calls += "addSub:$it" },
                onMoveSubtask = { task, _ -> calls += "moveSub:${task.id.value}" },
                onShowAttachmentsSheet = { calls += "attachments" },
                onDeleteAttachment = { calls += "deleteAtt:${it.value}" },
                onOpenAttachment = { calls += "openAtt:${it.value}" },
                onOpenNote = { calls += "openNote:${it.value}" },
                onCreateNoteForTask = { calls += "createNote:${it.value}" },
                onApplyToAllOccurrences = { calls += "applyAll" },
                onDetachFromSeries = { calls += "detach" },
                onDeleteSeries = { calls += "deleteSeries" },
                onStartTimeTracking = { calls += "start" },
                onStopTimeTracking = { calls += "stop" },
                onShowTimeEntrySheet = { calls += "timeSheet" },
                onToggleSection = { calls += "toggle:${it.name}" },
            )

        actions.onShowRelationsSheet()
        actions.onSetDependencyRelations(mapOf(TaskId("t1") to DependencyVerb.BLOCKS))
        actions.onOpenTask(TaskId("t2"))
        actions.onAddChecklistItem("x")
        actions.onDeleteAttachment(AttachmentId("a1"))
        actions.onToggleSection(TaskOptionalProperty.Logbook)

        assertEquals(
            listOf(
                "relations",
                "deps:1",
                "openTask:t2",
                "addCheck:x",
                "deleteAtt:a1",
                "toggle:Logbook",
            ),
            calls,
        )
    }
}
