package com.singularity.todo.core.backup

import com.singularity.todo.core.attachments.AttachmentEntity
import com.singularity.todo.core.attachments.annotation.AttachmentAnnotationEntity
import com.singularity.todo.core.database.ChecklistItemEntity
import com.singularity.todo.core.database.NoteEntity
import com.singularity.todo.core.database.ProfileEntity
import com.singularity.todo.core.database.ProjectEntity
import com.singularity.todo.core.database.ProjectInheritedTagGroupCrossRef
import com.singularity.todo.core.database.ProjectReminderEntity
import com.singularity.todo.core.database.SavedSearchEntity
import com.singularity.todo.core.database.SyncColumns
import com.singularity.todo.core.database.TagEntity
import com.singularity.todo.core.database.TagGroupEntity
import com.singularity.todo.core.database.TaskDependencyCrossRef
import com.singularity.todo.core.database.TaskEntity
import com.singularity.todo.core.database.TaskReminderEntity
import com.singularity.todo.core.database.TaskTagCrossRef
import com.singularity.todo.feature.ai.chat.data.ChatConversationEntity
import com.singularity.todo.feature.ai.chat.data.ChatMessageEntity
import com.singularity.todo.feature.ai.chat.persistence.ChatMessageStatus
import com.singularity.todo.feature.ai.chat.persistence.PersistedChatRole
import com.singularity.todo.feature.notes.NoteKind
import com.singularity.todo.feature.tasks.domain.model.TaskKind
import com.singularity.todo.feature.tasks.domain.model.TaskPriority
import com.singularity.todo.feature.tasks.domain.model.TaskWorkflowState
import com.singularity.todo.feature.timetracking.data.TimeEntryEntity
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every field of every backup row survives the round trip.
 *
 * ## What this is about
 *
 * The backup rows are written by hand, and a field an entity carries but a row
 * does not is dropped by the export and noticed only if somebody remembers to
 * assert it. The task's parent link was lost exactly this way: the column
 * existed, the row had no field for it, and the suite stayed green until a
 * restore gave back a flat list of tasks.
 *
 * So every row type gets a round trip: the entity is built with every field set
 * to a value that is not its default, it goes out through the row and back, and
 * the fields are compared one by one. A field that does not come back is
 * reported **by name**.
 *
 * ## The comparison is reflective, so no field is forgotten
 *
 * The fields that are compared are the entity's own fields, read by reflection
 * — not a hand-written list of assertions. A field added to the entity is
 * therefore compared without anybody remembering to add it, which is the whole
 * point: the assertion that would catch it is the one that cannot be forgotten.
 *
 * The exclusions are the ones the coverage table declares, with their reasons
 * (see [BackupRowCoverage]): the sync columns, the owner the restore stamps,
 * and the name a tag's normalized form is derived from.
 *
 * ## The parent id is not subtracted
 *
 * The known gap — a task DTO with no field for the parent — is closed: the row
 * carries `parentTaskId`, and the check compares it like any other field. A check
 * that subtracted the one field it would otherwise catch would pass forever, so
 * nothing is subtracted here that is not written down as a decision.
 */
@Tag("fast")
class BackupRowRoundTripTest {
    /**
     * Every field of every row type comes back.
     */
    @Test
    fun everyFieldOfEveryRowTypeSurvivesTheRoundTrip() {
        val problems =
            roundTripCases().flatMap { case ->
                mismatchedFields(case.entity, case.restored, case.coverage.excluded.keys)
                    .map { field ->
                        "the row '${case.coverage.rowType}' lost the field '$field' on the way out " +
                            "or on the way back"
                    }
            }

        assertTrue(
            problems.isEmpty(),
            problems.joinToString("\n"),
        )
    }

    /**
     * The control: a field the mapping leaves out is reported, by name.
     *
     * A check that cannot go red is a check that says nothing, so the check is
     * run against a row that deliberately leaves a field out — the way the
     * mapping would if it forgot the field.
     */
    @Test
    fun aFieldTheMappingLeavesOutIsReported() {
        val entity = taskEntity()
        val broken = entity.toDto().copy(estimateMinutes = null).toEntity(OWNER)
        val coverage = coverageOf("TaskDto")

        val problems = mismatchedFields(entity, broken, coverage.excluded.keys)

        assertEquals(
            listOf("estimateMinutes"),
            problems,
            "the field the mapping left out is reported by name",
        )
    }

    /**
     * The control for the control: the check says nothing when nothing is lost.
     */
    @Test
    fun aRowThatLosesNothingIsReportedAsLosingNothing() {
        val entity = taskEntity()
        val restored = entity.toDto().toEntity(OWNER)
        val coverage = coverageOf("TaskDto")

        assertEquals(
            emptyList(),
            mismatchedFields(entity, restored, coverage.excluded.keys),
        )
    }

    /**
     * Every row type says what it carries of its entity.
     *
     * A row the payload does not carry whole has to say which fields it means;
     * a row it carries whole says that too. A type nobody thought about is then
     * a missing line in the table rather than a silent skip.
     */
    @Test
    fun everyRowTypeSaysWhatItCarriesOfItsEntity() {
        val problems = backupRowCoverages.filter { it.carries.isBlank() }

        assertTrue(
            problems.isEmpty(),
            "these row types do not say what they carry: " +
                problems.joinToString(", ") { it.rowType },
        )
    }
}

// ── the round trips ───────────────────────────────────────────────────────────

/** One row type's round trip: the entity, and what came back. */
private class RoundTripCase(val coverage: BackupRowCoverage, val entity: Any, val restored: Any)

private const val OWNER = "user-1"
private const val NOW = 1_700_000_000_000L

/** The coverage of the row type called [rowType]. */
private fun coverageOf(rowType: String): BackupRowCoverage = backupRowCoverages.first { it.rowType == rowType }

/** Every row type's round trip. */
private fun roundTripCases(): List<RoundTripCase> =
    theRowsThatCarryTheWork() +
        theLinkRows() +
        theRowsThatHangOffARow() +
        theRowsThatStandOnTheirOwn() +
        theAttachmentRows() +
        theChatRows()

/** The rows of the work itself: the task, the note, the project, the tag, the group. */
private fun theRowsThatCarryTheWork(): List<RoundTripCase> =
    listOf(
        caseOf("TaskDto", taskEntity(), taskEntity().toDto().toEntity(OWNER)),
        caseOf("NoteDto", noteEntity(), noteEntity().toDto().toEntity(OWNER)),
        caseOf("ProjectDto", projectEntity(), projectEntity().toDto().toEntity(OWNER)),
        caseOf("TagDto", tagEntity(), tagEntity().toDto().toEntity(OWNER)),
        caseOf("TagGroupDto", tagGroupEntity(), tagGroupEntity().toDto().toEntity(OWNER)),
    )

/** The rows that join two rows: a tag on a task, a dependency, a group on a project. */
private fun theLinkRows(): List<RoundTripCase> =
    listOf(
        caseOf(
            "TaskTagDto",
            TaskTagCrossRef(taskId = "task-1", tagId = "tag-1"),
            TaskTagCrossRef(taskId = "task-1", tagId = "tag-1").toDto().toEntity(),
        ),
        caseOf(
            "TaskDependencyDto",
            TaskDependencyCrossRef(taskId = "task-1", dependsOnTaskId = "task-2", verb = "FOLLOWS_UP"),
            TaskDependencyCrossRef(taskId = "task-1", dependsOnTaskId = "task-2", verb = "FOLLOWS_UP")
                .toDto()
                .toEntity(),
        ),
        caseOf(
            "ProjectTagGroupDto",
            ProjectInheritedTagGroupCrossRef(projectId = "project-1", tagGroupId = "group-1"),
            ProjectInheritedTagGroupCrossRef(projectId = "project-1", tagGroupId = "group-1")
                .toDto()
                .toEntity(),
        ),
    )

/** The rows that hang off a row: the reminders, the checklist item, the time entry. */
private fun theRowsThatHangOffARow(): List<RoundTripCase> =
    listOf(
        caseOf(
            "TaskReminderDto",
            taskReminderEntity(),
            taskReminderEntity().toDto().toEntity(OWNER),
        ),
        caseOf(
            "ProjectReminderDto",
            projectReminderEntity(),
            projectReminderEntity().toDto().toEntity(OWNER),
        ),
        caseOf(
            "ChecklistItemDto",
            checklistItemEntity(),
            checklistItemEntity().toDto().toEntity(),
        ),
        caseOf(
            "TimeEntryDto",
            timeEntryEntity(),
            timeEntryEntity().toDto().toEntity(OWNER),
        ),
    )

/** The rows that stand on their own: the saved search, the agenda view, the profile. */
private fun theRowsThatStandOnTheirOwn(): List<RoundTripCase> =
    listOf(
        caseOf(
            "SavedSearchDto",
            savedSearchEntity(),
            savedSearchEntity().toDto().toEntity(OWNER),
        ),
        caseOf(
            "AgendaViewDto",
            agendaViewEntity(),
            agendaViewEntity().toDto().toEntity(OWNER),
        ),
        caseOf(
            "ProfileDto",
            profileEntity(),
            profileEntity().toDto().toEntity(),
        ),
    )

/** The rows of the files: the attachment and its annotation. */
private fun theAttachmentRows(): List<RoundTripCase> =
    listOf(
        caseOf("AttachmentDto", attachmentEntity(), attachmentEntity().toDto().toEntity(OWNER)),
        caseOf(
            "AttachmentAnnotationDto",
            annotationEntity(),
            annotationEntity().toDto().toEntity(OWNER),
        ),
    )

/** The rows of the built-in chat: the conversation and the message in it. */
private fun theChatRows(): List<RoundTripCase> =
    listOf(
        caseOf(
            "ChatConversationDto",
            chatConversationEntity(),
            chatConversationEntity().toDto().toEntity(OWNER),
        ),
        caseOf(
            "ChatMessageDto",
            chatMessageEntity(),
            chatMessageEntity().toDto().toEntity(OWNER),
        ),
    )

/** The case of one row type. */
private fun caseOf(
    rowType: String,
    entity: Any,
    restored: Any,
) = RoundTripCase(coverageOf(rowType), entity, restored)

// ── the entities, with every field set away from its default ─────────────────

/** The saved search, with every field set away from its default. */
private fun savedSearchEntity() =
    SavedSearchEntity(
        id = "search-1",
        userId = OWNER,
        name = "A search",
        queryString = "#work",
        createdAt = NOW,
        updatedAt = NOW,
    )

/** The agenda view, with every field set away from its default. */
private fun agendaViewEntity() =
    com.singularity.todo.core.database.AgendaViewEntity(
        id = "view-1",
        userId = OWNER,
        name = "A view",
        sectionsJson = "[\"today\"]",
        createdAt = NOW,
        updatedAt = NOW,
    )

/** The profile, with every field set away from its default. */
private fun profileEntity() =
    ProfileEntity(
        id = "profile-1",
        name = "Work",
        emoji = "\uD83E\uDDBC",
        colorIdx = 2,
        isDefault = true,
        createdAt = NOW,
        updatedAt = NOW,
        userId = OWNER,
    )

/** The chat conversation, with every field set away from its default. */
private fun chatConversationEntity() =
    ChatConversationEntity(
        id = "conversation-1",
        userId = OWNER,
        createdAt = NOW,
        updatedAt = NOW,
    )

private fun taskEntity() =
    TaskEntity(
        id = "task-1",
        title = "A task",
        description = "a description",
        descriptionHtml = "<p>a description</p>",
        priority = TaskPriority.Urgent,
        kind = TaskKind.Note,
        projectId = "project-1",
        parentTaskId = "task-parent",
        sortOrder = 3,
        dueDate = "2026-01-15",
        dueTime = "14:00:00",
        startDate = "2026-01-14",
        startTime = "08:30:00",
        endDate = "2026-01-16",
        endTime = "18:45:00",
        accentColor = 0xFF112233,
        emoji = "🎯",
        estimateMinutes = 30,
        completedAt = NOW,
        someday = true,
        archivedAt = NOW,
        isPinned = true,
        recurrenceRule = "FREQ=DAILY;COUNT=3",
        seriesId = "series-1",
        workflowState = TaskWorkflowState.InProgress.name,
        outgoingLinks = "[\"note-1\"]",
        aiSuppressedTagIds = "[\"tag-2\"]",
        createdAt = NOW,
        updatedAt = NOW,
        userId = OWNER,
        sync =
            SyncColumns(
                serverVersion = 5L,
                syncStatus = "SYNCED",
                syncError = "an error",
                lastSyncedAt = NOW,
                deviceId = "device-1",
                hlc = "hlc-1",
            ),
    )

private fun noteEntity() =
    NoteEntity(
        id = "note-1",
        userId = OWNER,
        title = "A note",
        bodyMarkdown = "# Hello",
        bodyHtml = "<h1>Hello</h1>",
        isFolder = true,
        kind = NoteKind.Daily,
        parentNoteId = "note-parent",
        isPinned = true,
        pinnedAt = NOW,
        color = 0xFF00FF00.toInt(),
        sortOrder = 5,
        wordCount = 42,
        charCount = 200,
        outgoingLinks = "[\"note-2\"]",
        taskId = "task-1",
        projectId = "project-1",
        createdAt = NOW,
        updatedAt = NOW,
        deletedAt = NOW,
        archivedAt = NOW,
        sync = SyncColumns(serverVersion = 3L, syncStatus = "SYNCED", hlc = "hlc-2"),
    )

private fun projectEntity() =
    ProjectEntity(
        id = "project-1",
        userId = OWNER,
        name = "A project",
        color = 0xFF5500,
        icon = "📁",
        description = "a description",
        createdAt = NOW,
        updatedAt = NOW,
        isDefault = true,
        dueDate = "2026-02-01",
        team = "a team",
        isDeleted = true,
        deletedAt = NOW,
        closedAt = NOW,
        parentId = "project-parent",
        sortOrder = 2,
        idempotencyKey = "key-1",
        externalId = "external-1",
        sync = SyncColumns(serverVersion = 9L, syncStatus = "SYNCED"),
    )

private fun tagEntity() =
    TagEntity(
        id = "tag-1",
        userId = OWNER,
        name = "A Tag",
        nameNormalized = "a tag",
        color = 0xFF00AAFF.toInt(),
        createdAt = NOW,
        updatedAt = NOW,
        groupId = "group-1",
        sortOrder = 4,
        deletedAt = NOW,
        sync = SyncColumns(serverVersion = 2L, syncStatus = "SYNCED"),
    )

private fun tagGroupEntity() =
    TagGroupEntity(
        id = "group-1",
        userId = OWNER,
        name = "A group",
        color = 0xFF123456.toInt(),
        createdAt = NOW,
        updatedAt = NOW,
        deletedAt = NOW,
        sync = SyncColumns(serverVersion = 1L, syncStatus = "SYNCED"),
    )

private fun taskReminderEntity() =
    TaskReminderEntity(
        id = "reminder-1",
        taskId = "task-1",
        userId = OWNER,
        type = "annoying",
        offsetMinutes = -10,
        fireAt = NOW,
        recurringPattern = "FREQ=WEEKLY",
        viewId = "view-1",
        lastFiredAt = NOW,
        createdAt = NOW,
        updatedAt = NOW,
    )

private fun projectReminderEntity() =
    ProjectReminderEntity(
        id = "reminder-2",
        projectId = "project-1",
        userId = OWNER,
        fireAt = NOW,
        lastFiredAt = NOW,
        createdAt = NOW,
        updatedAt = NOW,
    )

private fun checklistItemEntity() =
    ChecklistItemEntity(
        id = "item-1",
        taskId = "task-1",
        title = "An item",
        isCompleted = true,
        sortOrder = 3,
        createdAt = NOW,
        updatedAt = NOW,
        checkedBy = OWNER,
        checkedAt = NOW,
        rowVersion = 7,
    )

private fun timeEntryEntity() =
    TimeEntryEntity(
        id = "entry-1",
        taskId = "task-1",
        userId = OWNER,
        startedAt = NOW,
        endedAt = NOW + 1000,
        kind = "Work",
        source = "Timer",
        note = "a note",
        createdAt = NOW,
        updatedAt = NOW,
        deletedAt = NOW,
        sync = SyncColumns(serverVersion = 4L, syncStatus = "SYNCED"),
    )

private fun attachmentEntity() =
    AttachmentEntity(
        id = "attachment-1",
        taskId = "task-1",
        userId = OWNER,
        type = "Image",
        url = "https://example.test/a.png",
        title = "A picture",
        localPath = "/tmp/a.png",
        remoteUrl = "https://example.test/remote/a.png",
        fileSizeBytes = 12,
        mimeType = "image/png",
        checksum = "abc123",
        syncStatus = "Pending",
        createdAt = NOW,
        updatedAt = NOW,
        deletedAt = NOW,
        serverVersion = 6L,
        hlc = "hlc-3",
    )

private fun annotationEntity() =
    AttachmentAnnotationEntity(
        id = "annotation-1",
        attachmentId = "attachment-1",
        userId = OWNER,
        rangeStart = 1,
        rangeEnd = 5,
        quote = "a quote",
        note = "a note",
        syncStatus = "Pending",
        createdAt = NOW,
        updatedAt = NOW,
        deletedAt = NOW,
        serverVersion = 8L,
        hlc = "hlc-4",
    )

private fun chatMessageEntity() =
    ChatMessageEntity(
        id = "message-1",
        conversationId = "conversation-1",
        userId = OWNER,
        role = PersistedChatRole.User.name,
        content = "a question",
        status = ChatMessageStatus.Completed.name,
        position = 3,
        createdAt = NOW,
        updatedAt = NOW,
    )
