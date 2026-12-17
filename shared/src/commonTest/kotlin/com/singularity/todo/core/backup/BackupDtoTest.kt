package com.singularity.todo.core.backup

import com.singularity.todo.core.database.NoteEntity
import com.singularity.todo.core.database.ProjectEntity
import com.singularity.todo.core.database.SyncColumns
import com.singularity.todo.core.database.TaskDependencyCrossRef
import com.singularity.todo.core.database.TaskEntity
import com.singularity.todo.core.serialization.StableJson
import com.singularity.todo.feature.tasks.domain.model.TaskKind
import com.singularity.todo.feature.tasks.domain.model.TaskPriority
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@Tag("fast")
class BackupDtoTest {
    @Test
    fun taskDtoToEntityRoundtripPreservesFields() {
        val now = System.currentTimeMillis()
        val entity =
            TaskEntity(
                id = "task-1",
                title = "Test Task",
                description = "Description",
                descriptionHtml = "<p>Description</p>",
                priority = TaskPriority.High,
                kind = TaskKind.Task,
                projectId = "proj-1",
                parentTaskId = "task-parent",
                dueDate = "2025-01-15",
                dueTime = "14:00",
                startDate = null,
                startTime = null,
                endDate = null,
                endTime = null,
                accentColor = null,
                emoji = null,
                completedAt = null,
                someday = false,
                archivedAt = null,
                isPinned = true,
                createdAt = now,
                updatedAt = now,
                userId = "user-1",
                sync =
                    SyncColumns(
                        serverVersion = 5L,
                        syncStatus = "SYNCED",
                        syncError = "err",
                        lastSyncedAt = now,
                        deviceId = "device",
                        hlc = "hlc-val",
                    ),
            )

        val dto = entity.toDto()
        assertEquals("task-1", dto.id)
        assertEquals("Test Task", dto.title)
        assertEquals("Description", dto.description)
        assertEquals("<p>Description</p>", dto.descriptionHtml)
        // The payload speaks the format's own names, not the constants' names:
        // a backup is read by a build whose constants may have been renamed.
        assertEquals("high", dto.priority)
        assertEquals("task", dto.kind)

        // Sync-only fields should be absent from DTO
        // The dto should have no serverVersion, syncStatus, hlc fields

        val restored = dto.toEntity("user-1")
        assertEquals(entity.id, restored.id)
        assertEquals(entity.title, restored.title)
        assertEquals(entity.userId, restored.userId)
        assertEquals("Description", restored.description)
        assertEquals("<p>Description</p>", restored.descriptionHtml)
        // Sync metadata defaults
        assertEquals(0L, restored.sync.serverVersion)
        assertEquals("LOCAL_ONLY", restored.sync.syncStatus)
        assertNull(restored.sync.syncError)

        // Fields that used to be dropped by the backup round-trip
        assertEquals(
            "task-parent",
            restored.parentTaskId,
            "a sub-task must come back under the same parent it was exported with",
        )
        assertEquals(entity.estimateMinutes, restored.estimateMinutes)
        assertEquals(entity.recurrenceRule, restored.recurrenceRule)
        assertEquals(entity.outgoingLinks, restored.outgoingLinks)
        assertEquals(entity.aiSuppressedTagIds, restored.aiSuppressedTagIds)
    }

    @Test
    fun aTaskDtoCarriesItsParentThroughThePayloadEncoding() {
        val dto =
            TaskDto(
                id = "child",
                title = "A sub-task",
                parentTaskId = "parent",
                createdAt = 1L,
                updatedAt = 2L,
            )

        val decoded =
            StableJson.decodeFromString(
                TaskDto.serializer(),
                StableJson.encodeToString(TaskDto.serializer(), dto),
            )

        assertEquals(
            "parent",
            decoded.parentTaskId,
            "the parent link must be in the payload the archive writes, not only on the DTO",
        )
    }

    @Test
    fun aParentTheRestoreWillNotWriteIsCleared() {
        val child =
            TaskDto(
                id = "child",
                title = "A sub-task",
                parentTaskId = "parent",
                createdAt = 1L,
                updatedAt = 2L,
            )

        assertEquals(
            "parent",
            child.withResolvedReferences(BackupWriteTargets(tasks = setOf("parent", "child"))).parentTaskId,
            "a parent the restore writes keeps the link",
        )
        assertNull(
            child.withResolvedReferences(BackupWriteTargets(tasks = setOf("child"))).parentTaskId,
            "a parent outside the restore would leave the task as the child of a row nothing writes",
        )
    }

    @Test
    fun noteDtoToEntityRoundtripPreservesFields() {
        val now = System.currentTimeMillis()
        val entity =
            NoteEntity(
                id = "note-1",
                userId = "user-1",
                title = "Note Title",
                bodyMarkdown = "# Hello",
                bodyHtml = "<h1>Hello</h1>",
                isFolder = false,
                parentNoteId = null,
                isPinned = true,
                pinnedAt = now,
                color = 0xFF0000,
                sortOrder = 5,
                wordCount = 42,
                charCount = 200,
                outgoingLinks = "[]",
                taskId = "task-linked",
                createdAt = now,
                updatedAt = now,
                deletedAt = null,
                archivedAt = null,
                sync = SyncColumns(),
            )

        val dto = entity.toDto()
        val restored = dto.toEntity("user-1")

        assertEquals(entity.id, restored.id)
        assertEquals(entity.title, restored.title)
        assertEquals(entity.bodyMarkdown, restored.bodyMarkdown)
        assertEquals("user-1", restored.userId)

        // Fields that used to be dropped by the backup round-trip
        assertEquals(entity.isPinned, restored.isPinned)
        assertEquals(entity.pinnedAt, restored.pinnedAt)
        assertEquals(entity.color, restored.color)
        assertEquals(entity.sortOrder, restored.sortOrder)
        assertEquals(entity.wordCount, restored.wordCount)
        assertEquals(entity.charCount, restored.charCount)
        assertEquals(entity.taskId, restored.taskId)
        assertEquals(
            Json.decodeFromString(ListSerializer(String.serializer()), entity.outgoingLinks),
            Json.decodeFromString(ListSerializer(String.serializer()), restored.outgoingLinks),
        )
    }

    @Test
    fun projectDtoToEntityRoundtripPreservesFields() {
        val now = System.currentTimeMillis()
        val entity =
            ProjectEntity(
                id = "proj-1",
                userId = "user-1",
                name = "My Project",
                color = 0xFF5500,
                icon = "📁",
                description = "A project",
                createdAt = now,
                updatedAt = now,
                isDefault = false,
                dueDate = null,
                team = null,
                isDeleted = false,
                deletedAt = null,
                parentId = null,
                sortOrder = 0,
                idempotencyKey = null,
                externalId = null,
                sync = SyncColumns(),
            )

        val dto = entity.toDto()
        val restored = dto.toEntity("user-1")

        assertEquals(entity.id, restored.id)
        assertEquals(entity.name, restored.name)
        assertEquals(entity.color, restored.color)
    }

    @Test
    fun projectDtoRoundtripPreservesTheClosedTimestamp() {
        val now = System.currentTimeMillis()
        val entity =
            ProjectEntity(
                id = "proj-closed",
                userId = "user-1",
                name = "Finished project",
                color = 0xFF5500,
                icon = null,
                description = null,
                createdAt = now,
                updatedAt = now,
                isDefault = false,
                dueDate = null,
                team = null,
                isDeleted = false,
                deletedAt = null,
                closedAt = now,
                parentId = null,
                sortOrder = 0,
                idempotencyKey = null,
                externalId = null,
                sync = SyncColumns(),
            )

        val restored = entity.toDto().toEntity("user-1")

        assertEquals(
            entity.closedAt,
            restored.closedAt,
            "a closed project must come back from a backup still closed",
        )
    }

    @Test
    fun anOpenProjectHasNoClosedTimestamp() {
        val now = System.currentTimeMillis()
        val entity =
            ProjectEntity(
                id = "proj-open",
                userId = "user-1",
                name = "Open project",
                color = 0xFF5500,
                icon = null,
                description = null,
                createdAt = now,
                updatedAt = now,
                isDefault = false,
                dueDate = null,
                team = null,
                isDeleted = false,
                deletedAt = null,
                closedAt = null,
                parentId = null,
                sortOrder = 0,
                idempotencyKey = null,
                externalId = null,
                sync = SyncColumns(),
            )

        assertNull(entity.toDto().toEntity("user-1").closedAt)
    }

    @Test
    fun aDependencyEdgeKeepsItsVerb() {
        val edge =
            TaskDependencyCrossRef(
                taskId = "task-1",
                dependsOnTaskId = "task-2",
                verb = "FOLLOWS_UP",
            )

        val restored = edge.toDto().toEntity()

        assertEquals("FOLLOWS_UP", restored.verb, "an edge that follows up is not a block")
    }

    @Test
    fun anEdgeWithoutAVerbIsABlock() {
        // What a backup written before the verb existed decodes to: the edge had
        // no meaning recorded, and the only meaning it can have had is a block.
        val decoded =
            Json.decodeFromString(
                TaskDependencyDto.serializer(),
                """{"taskId":"task-1","dependsOnTaskId":"task-2"}""",
            )

        assertEquals("BLOCKS", decoded.verb)
        assertEquals("BLOCKS", decoded.toEntity().verb)
    }

    @Test
    fun aTaskPayloadWithoutARichDescriptionRestoresItsPlainTextLiterally() {
        // A payload written before the rich description existed has no field for
        // it. The text was typed by the user, so markup characters in it are text,
        // not markup, and the restore must keep them that way.
        val decoded =
            StableJson.decodeFromString(
                TaskDto.serializer(),
                """{"id":"task-legacy","title":"Legacy","description":"<b>not bold</b> & 2 < 3",""" +
                    """"createdAt":1,"updatedAt":1}""",
            )

        assertNull(decoded.descriptionHtml)
        val entity = decoded.toEntity("user-1")
        assertEquals("<b>not bold</b> & 2 < 3", entity.description)
        assertNull(entity.descriptionHtml)
    }
}
