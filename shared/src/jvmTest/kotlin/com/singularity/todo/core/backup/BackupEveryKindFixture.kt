package com.singularity.todo.core.backup

/*
 * The payload that carries one row of every kind, and the account that holds them.
 *
 * The fixture is shared by the tests about the keep filter: what travels, what
 * is kept, and what the chain does with a row the account does not have.
 */

private const val NOW = 1_700_000_000_000L

/** A payload that carries one row of every kind the format knows. */
internal fun payloadWithOneRowOfEveryKind(): BackupPayload =
    BackupPayload(
        schemaVersion = BackupFormat.json_schema_version,
        tasks = listOf(TaskDto(id = "task-1", title = "A task", createdAt = NOW, updatedAt = NOW)),
        notes = listOf(NoteDto(id = "note-1", createdAt = NOW, updatedAt = NOW)),
        projects =
            listOf(
                ProjectDto(id = "project-1", name = "A project", color = 0, createdAt = NOW, updatedAt = NOW),
            ),
        tags = listOf(TagDto(id = "tag-1", name = "A tag", color = 0, createdAt = NOW, updatedAt = NOW)),
        attachments = theAttachment(),
        attachmentAnnotations = theAnnotation(),
        taskTags = listOf(TaskTagDto(taskId = "task-1", tagId = "tag-1")),
        taskDependencies = listOf(TaskDependencyDto(taskId = "task-1", dependsOnTaskId = "task-2")),
        agendaViews = theAgendaView(),
        taskReminders = theTaskReminder(),
        projectReminders = theProjectReminder(),
        checklistItems = theChecklistItem(),
        tagGroups =
            listOf(TagGroupDto(id = "group-1", name = "A group", color = 0, createdAt = NOW, updatedAt = NOW)),
        projectTagGroups = listOf(ProjectTagGroupDto(projectId = "project-1", tagGroupId = "group-1")),
        savedSearches = theSavedSearch(),
        timeEntries = theTimeEntry(),
        profiles = theProfile(),
        chatConversations = listOf(ChatConversationDto(id = "conversation-1", createdAt = NOW, updatedAt = NOW)),
        chatMessages = theChatMessage(),
    )

/** The attachment of the task. */
internal fun theAttachment() =
    listOf(
        AttachmentDto(
            id = "attachment-1",
            taskId = "task-1",
            type = "Image",
            createdAt = NOW,
            updatedAt = NOW,
        ),
    )

/** The annotation of the attachment. */
internal fun theAnnotation() =
    listOf(
        AttachmentAnnotationDto(
            id = "annotation-1",
            attachmentId = "attachment-1",
            rangeStart = 1,
            rangeEnd = 2,
            quote = "a quote",
            note = "a note",
            createdAt = NOW,
            updatedAt = NOW,
        ),
    )

/** The agenda view of the account. */
internal fun theAgendaView() =
    listOf(
        AgendaViewDto(
            id = "view-1",
            name = "A view",
            sectionsJson = "[]",
            createdAt = NOW,
            updatedAt = NOW,
        ),
    )

/** The reminder of the task. */
internal fun theTaskReminder() =
    listOf(
        TaskReminderDto(
            id = "reminder-1",
            taskId = "task-1",
            type = "gentle",
            offsetMinutes = 5,
            fireAt = NOW,
            createdAt = NOW,
            updatedAt = NOW,
        ),
    )

/** The reminder of the project. */
internal fun theProjectReminder() =
    listOf(
        ProjectReminderDto(
            id = "reminder-2",
            projectId = "project-1",
            fireAt = NOW,
            createdAt = NOW,
            updatedAt = NOW,
        ),
    )

/** The checklist item of the task. */
internal fun theChecklistItem() =
    listOf(
        ChecklistItemDto(
            id = "item-1",
            taskId = "task-1",
            title = "An item",
            createdAt = NOW,
            updatedAt = NOW,
        ),
    )

/** The saved search of the account. */
internal fun theSavedSearch() =
    listOf(
        SavedSearchDto(
            id = "search-1",
            name = "A search",
            queryString = "#work",
            createdAt = NOW,
            updatedAt = NOW,
        ),
    )

/** The time entry of the task. */
internal fun theTimeEntry() =
    listOf(
        TimeEntryDto(
            id = "entry-1",
            taskId = "task-1",
            startedAt = NOW,
            kind = "Work",
            source = "Timer",
            createdAt = NOW,
            updatedAt = NOW,
        ),
    )

/** The profile of the account. */
internal fun theProfile() =
    listOf(
        ProfileDto(
            id = "profile-1",
            name = "Work",
            emoji = "Work",
            colorIdx = 0,
            isDefault = false,
            createdAt = NOW,
            updatedAt = NOW,
        ),
    )

/** The chat message of the conversation. */
internal fun theChatMessage() =
    listOf(
        ChatMessageDto(
            id = "message-1",
            conversationId = "conversation-1",
            content = "a question",
            position = 0,
            createdAt = NOW,
            updatedAt = NOW,
        ),
    )

/** The account that holds every row of [payload]. */
internal fun accountHoldingEveryRow(payload: BackupPayload): BackupExistingRows =
    BackupExistingRows(
        ids =
            BackupEntityKind.entries.associateWith { kind ->
                payload.rowsOf(kind).mapTo(mutableSetOf()) { row -> rowKeyOf(kind, row) }
            },
        taskSeries = emptyMap(),
        chatPlaces = emptySet(),
    )
