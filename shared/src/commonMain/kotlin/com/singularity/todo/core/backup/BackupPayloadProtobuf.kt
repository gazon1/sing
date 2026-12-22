@file:Suppress("TooManyFunctions") // 43 functions: the mirror of the payload — one per row type, in both directions

package com.singularity.todo.core.backup

import com.singularity.todo.core.format.LocalTimeFormats
import kotlinx.datetime.LocalTime
import okio.Buffer
import okio.IOException

/**
 * The payload in Protobuf, and the two ways across.
 *
 * ## What this is
 *
 * The mirror of [BackupPayload] in the wire format: [encode] writes the rows
 * as the Protobuf payload, [decode] reads them back. The reader and the writer
 * are the same schema, so a payload written by one is read by the other with
 * nothing lost — that is the whole promise, and the test that holds it is the
 * round trip over every kind.
 *
 * ## What is not here
 *
 * The migration. The rows of a Protobuf payload are read as the rows of this
 * build's shape, and a payload of an older shape is handed on as it is — the
 * chain that takes it to this build's shape lives with the reader, which
 * walks the content of the payload and not the bytes it arrived in. What is
 * here is the reading of the rows, and a row shape this build does not know
 * is refused here, before the rows become rows.
 *
 * ## The presence of a field
 *
 * Every scalar of the schema has presence, and the mirror keeps it: a row's
 * null is an absent field, and a row's default is a field that is there and
 * says the default. A field that is not there is read as the row type's own
 * default, which is where the default comes from — the row type declares it,
 * and the reader does not keep a second copy of it.
 */
internal object BackupPayloadProtobuf {
    /** The payload, as bytes. */
    fun encode(payload: BackupPayload): ByteArray =
        BackupPayloadProto.ADAPTER.encode(payload.toProto().copy(payload_kind = "full"))

    /**
     * The payload, from bytes.
     *
     * The bytes are read by a reader that refuses a field this build does not
     * know: the wire library would drop such a field and read the rest of the
     * payload as if it had never been there, and the row that carries it would
     * come back without it — a loss nobody is told about. The refusal happens
     * here, before the payload is turned into rows and long before a row is
     * written.
     */
    fun decode(
        bytes: ByteArray,
        expectedVersion: Int = BackupFormat.protobuf_schema_version,
    ): BackupPayload {
        val proto = decodeProto(bytes)
        checkWireVersion(proto, expectedVersion)
        checkRowShape(proto)
        val expectedKind = if (expectedVersion == BackupFormat.LEGACY_PROTOBUF_SCHEMA_VERSION) null else "full"
        if (proto.payload_kind != expectedKind || proto.delta_cursor != null) {
            throw BackupPayloadError.MalformedPayload("the payload is not a full snapshot")
        }
        return proto.toPayload()
    }

    fun encodeDelta(delta: BackupDelta): ByteArray {
        require(delta.schemaVersion == delta.payload.schemaVersion)
        return BackupPayloadProto.ADAPTER.encode(
            delta.payload.toProto().copy(payload_kind = "delta", delta_cursor = delta.cursor),
        )
    }

    fun decodeDelta(
        bytes: ByteArray,
        expectedVersion: Int = BackupFormat.protobuf_schema_version,
    ): BackupDelta {
        val proto = decodeProto(bytes)
        checkWireVersion(proto, expectedVersion)
        checkRowShape(proto)
        if (proto.payload_kind != "delta" || proto.delta_cursor == null) {
            throw BackupPayloadError.MalformedPayload("the payload is not a delta")
        }
        return BackupDelta(proto.schema_version.orFail("schemaVersion"), proto.delta_cursor, proto.toPayload())
    }

    /**
     * The bytes as the payload.
     *
     * Bytes that are not the payload are refused as a payload that does not
     * hold together, and not as whatever the wire library happened to throw:
     * the reader of an archive has one answer to give about a damaged
     * payload, and it is the same answer whatever damaged it.
     */
    private fun decodeProto(bytes: ByteArray): BackupPayloadProto =
        try {
            BackupPayloadProto.ADAPTER.decode(BackupProtobufStrictReader(Buffer().write(bytes)))
        } catch (failure: IOException) {
            throw BackupPayloadError.MalformedPayload("the payload is not a Protobuf payload", failure)
        }

    /**
     * The version of the wire format the payload is written in.
     *
     * The payload says which version of the wire format it is written in,
     * and a version this build does not read is refused — not read as if it
     * were the current one.
     */
    private fun checkWireVersion(
        proto: BackupPayloadProto,
        expectedVersion: Int,
    ) {
        val version = proto.payload_schema_version.orFail("payloadSchemaVersion")
        if (version !in BackupFormat.LEGACY_PROTOBUF_SCHEMA_VERSION..BackupFormat.protobuf_schema_version) {
            throw BackupPayloadError.UnsupportedPayloadSchemaVersion(
                version,
                BackupFormat.protobuf_schema_version,
            )
        }
        if (version != expectedVersion) {
            throw BackupPayloadError.MalformedPayload("the payload schema version differs from its manifest")
        }
    }

    /**
     * The shape of the rows the payload carries.
     *
     * The shape of the rows travels with the payload, and it says how old the
     * rows are. A payload of an older shape is a payload of an older build,
     * and it is read as the rows this build reads — the fields the old build
     * did not have come back as their defaults — and the reader migrates it,
     * the same way it migrates an older JSON payload. Refusing it here would
     * refuse the archive instead of reading it, and the archive is readable.
     *
     * A shape this build does not know is a different thing: a payload of a
     * shape from the future says rows this build cannot name, and it is
     * refused — as is a shape below the floor of the reader, which is not an
     * older build's payload but a payload nobody can read.
     */
    private fun checkRowShape(proto: BackupPayloadProto) {
        val shape =
            proto.schema_version
                ?: throw BackupPayloadError.MalformedPayload("the payload does not say the shape of its rows")
        checkShapeIsReadable(shape)
    }

    /** The shape of the rows is one this build can read. */
    private fun checkShapeIsReadable(shape: Int) {
        if (shape > BackupFormat.json_schema_version) {
            throw BackupPayloadError.UnsupportedSchemaVersion(
                shape,
                BackupFormat.json_schema_version,
            )
        }
        if (shape < BackupFormat.MIN_SUPPORTED_SCHEMA_VERSION) {
            throw BackupPayloadError.SchemaTooOld(
                shape,
                BackupFormat.MIN_SUPPORTED_SCHEMA_VERSION,
            )
        }
    }
}

// ─── The payload ───────────────────────────────────────────────────────────────

private fun BackupPayload.toProto(): BackupPayloadProto =
    BackupPayloadProto(
        schema_version = schemaVersion,
        payload_schema_version = BackupFormat.protobuf_schema_version,
        tasks = tasks.map { it.toProto() },
        notes = notes.map { it.toProto() },
        projects = projects.map { it.toProto() },
        tags = tags.map { it.toProto() },
        attachments = attachments.map { it.toProto() },
        attachment_annotations = attachmentAnnotations.map { it.toProto() },
        task_tags = taskTags.map { it.toProto() },
        task_dependencies = taskDependencies.map { it.toProto() },
        agenda_views = agendaViews.map { it.toProto() },
        task_reminders = taskReminders.map { it.toProto() },
        project_reminders = projectReminders.map { it.toProto() },
        checklist_items = checklistItems.map { it.toProto() },
        tag_groups = tagGroups.map { it.toProto() },
        project_tag_groups = projectTagGroups.map { it.toProto() },
        saved_searches = savedSearches.map { it.toProto() },
        time_entries = timeEntries.map { it.toProto() },
        profiles = profiles.map { it.toProto() },
        chat_conversations = chatConversations.map { it.toProto() },
        chat_messages = chatMessages.map { it.toProto() },
        // Removals are sets of keys, grouped by kind. Their iteration order is not part of the format.
        removals =
            removals.entries.sortedBy { it.key.name }.map { (kind, ids) ->
                RemovalProto(
                    kind = kind.name,
                    ids = ids.distinct().sorted(),
                )
            },
    )

private fun BackupPayloadProto.toPayload(): BackupPayload =
    BackupPayload(
        schemaVersion = schema_version.orFail("schemaVersion"),
        tasks = tasks.map { it.toDto() },
        notes = notes.map { it.toDto() },
        projects = projects.map { it.toDto() },
        tags = tags.map { it.toDto() },
        attachments = attachments.map { it.toDto() },
        attachmentAnnotations = attachment_annotations.map { it.toDto() },
        taskTags = task_tags.map { it.toDto() },
        taskDependencies = task_dependencies.map { it.toDto() },
        agendaViews = agenda_views.map { it.toDto() },
        taskReminders = task_reminders.map { it.toDto() },
        projectReminders = project_reminders.map { it.toDto() },
        checklistItems = checklist_items.map { it.toDto() },
        tagGroups = tag_groups.map { it.toDto() },
        projectTagGroups = project_tag_groups.map { it.toDto() },
        savedSearches = saved_searches.map { it.toDto() },
        timeEntries = time_entries.map { it.toDto() },
        profiles = profiles.map { it.toDto() },
        chatConversations = chat_conversations.map { it.toDto() },
        chatMessages = chat_messages.map { it.toDto() },
        removals = removals.toRemovals(),
    )

/**
 * The removals of the payload, by kind.
 *
 * The kind is the name of the row's kind — the same name the JSON payload
 * writes as the key of its removal map. A kind this build does not know is a
 * removal it cannot apply, so the archive is refused rather than restored
 * without it.
 */
private fun List<RemovalProto>.toRemovals(): Map<BackupEntityKind, List<String>> =
    groupBy { it.kind.orFail("removal kind") }
        .mapValues { (_, removals) -> removals.flatMap { it.ids } }
        .mapKeys { (kind, _) ->
            BackupEntityKind.entries.firstOrNull { it.name == kind }
                ?: throw BackupPayloadError.MalformedPayload(
                    "the payload names a kind this build does not know: '$kind'",
                )
        }

// ─── The rows ──────────────────────────────────────────────────────────────────

private fun TaskDto.toProto(): TaskProto =
    TaskProto(
        id = id,
        title = title,
        description = description,
        description_html = descriptionHtml,
        priority = priority,
        kind = kind,
        project_id = projectId,
        parent_task_id = parentTaskId,
        sort_order = sortOrder,
        due_date = dueDate,
        due_time = dueTime?.let(LocalTimeFormats::format),
        start_date = startDate,
        start_time = startTime?.let(LocalTimeFormats::format),
        end_date = endDate,
        end_time = endTime?.let(LocalTimeFormats::format),
        accent_color = accentColor,
        emoji = emoji,
        completed_at = completedAt,
        someday = someday,
        archived_at = archivedAt,
        is_pinned = isPinned,
        estimate_minutes = estimateMinutes,
        recurrence_rule = recurrenceRule,
        series_id = seriesId,
        workflow_state = workflowState,
        outgoing_links = outgoingLinks,
        ai_suppressed_tag_ids = aiSuppressedTagIds.distinct().sorted(),
        created_at = createdAt,
        updated_at = updatedAt,
    )

private fun TaskProto.toDto(): TaskDto =
    TaskDto(
        id = id.orFail("id"),
        title = title.orFail("title"),
        description = description,
        descriptionHtml = description_html,
        priority = priority ?: TASK_DEFAULTS.priority,
        kind = kind ?: TASK_DEFAULTS.kind,
        projectId = project_id,
        parentTaskId = parent_task_id,
        sortOrder = sort_order ?: TASK_DEFAULTS.sortOrder,
        dueDate = due_date,
        dueTime = due_time.toLocalTime(),
        startDate = start_date,
        startTime = start_time.toLocalTime(),
        endDate = end_date,
        endTime = end_time.toLocalTime(),
        accentColor = accent_color,
        emoji = emoji,
        completedAt = completed_at,
        someday = someday ?: TASK_DEFAULTS.someday,
        archivedAt = archived_at,
        isPinned = is_pinned ?: TASK_DEFAULTS.isPinned,
        estimateMinutes = estimate_minutes,
        recurrenceRule = recurrence_rule,
        seriesId = series_id,
        workflowState = workflow_state ?: TASK_DEFAULTS.workflowState,
        outgoingLinks = outgoing_links,
        aiSuppressedTagIds = ai_suppressed_tag_ids,
        createdAt = created_at.orFail("createdAt"),
        updatedAt = updated_at.orFail("updatedAt"),
    )

private fun NoteDto.toProto(): NoteProto =
    NoteProto(
        id = id,
        title = title,
        body_markdown = bodyMarkdown,
        body_html = bodyHtml,
        is_folder = isFolder,
        kind = kind,
        parent_note_id = parentNoteId,
        is_pinned = isPinned,
        pinned_at = pinnedAt,
        color = color,
        sort_order = sortOrder,
        word_count = wordCount,
        char_count = charCount,
        outgoing_links = outgoingLinks,
        task_id = taskId,
        project_id = projectId,
        created_at = createdAt,
        updated_at = updatedAt,
        deleted_at = deletedAt,
        archived_at = archivedAt,
    )

private fun NoteProto.toDto(): NoteDto =
    NoteDto(
        id = id.orFail("id"),
        title = title ?: NOTE_DEFAULTS.title,
        bodyMarkdown = body_markdown,
        bodyHtml = body_html,
        isFolder = is_folder ?: NOTE_DEFAULTS.isFolder,
        kind = kind ?: NOTE_DEFAULTS.kind,
        parentNoteId = parent_note_id,
        isPinned = is_pinned ?: NOTE_DEFAULTS.isPinned,
        pinnedAt = pinned_at,
        color = color,
        sortOrder = sort_order ?: NOTE_DEFAULTS.sortOrder,
        wordCount = word_count ?: NOTE_DEFAULTS.wordCount,
        charCount = char_count ?: NOTE_DEFAULTS.charCount,
        outgoingLinks = outgoing_links,
        taskId = task_id,
        projectId = project_id,
        createdAt = created_at.orFail("createdAt"),
        updatedAt = updated_at.orFail("updatedAt"),
        deletedAt = deleted_at,
        archivedAt = archived_at,
    )

private fun ProjectDto.toProto(): ProjectProto =
    ProjectProto(
        id = id,
        name = name,
        color = color,
        icon = icon,
        description = description,
        created_at = createdAt,
        updated_at = updatedAt,
        is_default = isDefault,
        due_date = dueDate,
        team = team,
        is_deleted = isDeleted,
        deleted_at = deletedAt,
        parent_id = parentId,
        sort_order = sortOrder,
        idempotency_key = idempotencyKey,
        external_id = externalId,
        closed_at = closedAt,
    )

private fun ProjectProto.toDto(): ProjectDto =
    ProjectDto(
        id = id.orFail("id"),
        name = name.orFail("name"),
        color = color ?: PROJECT_DEFAULTS.color,
        icon = icon,
        description = description,
        createdAt = created_at.orFail("createdAt"),
        updatedAt = updated_at.orFail("updatedAt"),
        isDefault = is_default ?: PROJECT_DEFAULTS.isDefault,
        dueDate = due_date,
        team = team,
        isDeleted = is_deleted ?: PROJECT_DEFAULTS.isDeleted,
        deletedAt = deleted_at,
        parentId = parent_id,
        sortOrder = sort_order ?: PROJECT_DEFAULTS.sortOrder,
        idempotencyKey = idempotency_key,
        externalId = external_id,
        closedAt = closed_at,
    )

private fun TagDto.toProto(): TagProto =
    TagProto(
        id = id,
        name = name,
        color = color,
        created_at = createdAt,
        updated_at = updatedAt,
        group_id = groupId,
        sort_order = sortOrder,
        deleted_at = deletedAt,
    )

private fun TagProto.toDto(): TagDto =
    TagDto(
        id = id.orFail("id"),
        name = name.orFail("name"),
        color = color ?: TAG_DEFAULTS.color,
        createdAt = created_at.orFail("createdAt"),
        updatedAt = updated_at.orFail("updatedAt"),
        groupId = group_id,
        sortOrder = sort_order ?: TAG_DEFAULTS.sortOrder,
        deletedAt = deleted_at,
    )

private fun AttachmentDto.toProto(): AttachmentProto =
    AttachmentProto(
        id = id,
        task_id = taskId,
        type = type,
        url = url,
        title = title,
        local_path = localPath,
        remote_url = remoteUrl,
        file_size_bytes = fileSizeBytes,
        mime_type = mimeType,
        checksum = checksum,
        sync_status = syncStatus,
        created_at = createdAt,
        updated_at = updatedAt,
        deleted_at = deletedAt,
    )

private fun AttachmentProto.toDto(): AttachmentDto =
    AttachmentDto(
        id = id.orFail("id"),
        taskId = task_id.orFail("taskId"),
        type = type.orFail("type"),
        url = url,
        title = title ?: ATTACHMENT_DEFAULTS.title,
        localPath = local_path,
        remoteUrl = remote_url,
        fileSizeBytes = file_size_bytes ?: ATTACHMENT_DEFAULTS.fileSizeBytes,
        mimeType = mime_type,
        checksum = checksum,
        syncStatus = sync_status ?: ATTACHMENT_DEFAULTS.syncStatus,
        createdAt = created_at.orFail("createdAt"),
        updatedAt = updated_at.orFail("updatedAt"),
        deletedAt = deleted_at,
    )

private fun AttachmentAnnotationDto.toProto(): AttachmentAnnotationProto =
    AttachmentAnnotationProto(
        id = id,
        attachment_id = attachmentId,
        range_start = rangeStart,
        range_end = rangeEnd,
        quote = quote,
        note = note,
        created_at = createdAt,
        updated_at = updatedAt,
        deleted_at = deletedAt,
    )

private fun AttachmentAnnotationProto.toDto(): AttachmentAnnotationDto =
    AttachmentAnnotationDto(
        id = id.orFail("id"),
        attachmentId = attachment_id.orFail("attachmentId"),
        rangeStart = range_start ?: ANNOTATION_DEFAULTS.rangeStart,
        rangeEnd = range_end ?: ANNOTATION_DEFAULTS.rangeEnd,
        quote = quote ?: ANNOTATION_DEFAULTS.quote,
        note = note ?: ANNOTATION_DEFAULTS.note,
        createdAt = created_at.orFail("createdAt"),
        updatedAt = updated_at.orFail("updatedAt"),
        deletedAt = deleted_at,
    )

private fun TaskTagDto.toProto(): TaskTagProto =
    TaskTagProto(
        task_id = taskId,
        tag_id = tagId,
    )

private fun TaskTagProto.toDto(): TaskTagDto =
    TaskTagDto(
        taskId = task_id.orFail("taskId"),
        tagId = tag_id.orFail("tagId"),
    )

private fun TaskDependencyDto.toProto(): TaskDependencyProto =
    TaskDependencyProto(
        task_id = taskId,
        depends_on_task_id = dependsOnTaskId,
        verb = verb,
    )

private fun TaskDependencyProto.toDto(): TaskDependencyDto =
    TaskDependencyDto(
        taskId = task_id.orFail("taskId"),
        dependsOnTaskId = depends_on_task_id.orFail("dependsOnTaskId"),
        verb = verb ?: DEPENDENCY_DEFAULTS.verb,
    )

private fun AgendaViewDto.toProto(): AgendaViewProto =
    AgendaViewProto(
        id = id,
        name = name,
        sections_json = sectionsJson,
        created_at = createdAt,
        updated_at = updatedAt,
    )

private fun AgendaViewProto.toDto(): AgendaViewDto =
    AgendaViewDto(
        id = id.orFail("id"),
        name = name.orFail("name"),
        sectionsJson = sections_json.orFail("sectionsJson"),
        createdAt = created_at.orFail("createdAt"),
        updatedAt = updated_at.orFail("updatedAt"),
    )

private fun TaskReminderDto.toProto(): TaskReminderProto =
    TaskReminderProto(
        id = id,
        task_id = taskId,
        type = type,
        offset_minutes = offsetMinutes,
        fire_at = fireAt,
        recurring_pattern = recurringPattern,
        view_id = viewId,
        last_fired_at = lastFiredAt,
        created_at = createdAt,
        updated_at = updatedAt,
    )

private fun TaskReminderProto.toDto(): TaskReminderDto =
    TaskReminderDto(
        id = id.orFail("id"),
        taskId = task_id.orFail("taskId"),
        type = type.orFail("type"),
        offsetMinutes = offset_minutes ?: REMINDER_DEFAULTS.offsetMinutes,
        fireAt = fire_at.orFail("fireAt"),
        recurringPattern = recurring_pattern,
        viewId = view_id,
        lastFiredAt = last_fired_at,
        createdAt = created_at.orFail("createdAt"),
        updatedAt = updated_at.orFail("updatedAt"),
    )

private fun ProjectReminderDto.toProto(): ProjectReminderProto =
    ProjectReminderProto(
        id = id,
        project_id = projectId,
        fire_at = fireAt,
        last_fired_at = lastFiredAt,
        created_at = createdAt,
        updated_at = updatedAt,
    )

private fun ProjectReminderProto.toDto(): ProjectReminderDto =
    ProjectReminderDto(
        id = id.orFail("id"),
        projectId = project_id.orFail("projectId"),
        fireAt = fire_at.orFail("fireAt"),
        lastFiredAt = last_fired_at,
        createdAt = created_at.orFail("createdAt"),
        updatedAt = updated_at.orFail("updatedAt"),
    )

private fun ChecklistItemDto.toProto(): ChecklistItemProto =
    ChecklistItemProto(
        id = id,
        task_id = taskId,
        title = title,
        is_completed = isCompleted,
        sort_order = sortOrder,
        created_at = createdAt,
        updated_at = updatedAt,
        checked_by = checkedBy,
        checked_at = checkedAt,
        row_version = rowVersion,
    )

private fun ChecklistItemProto.toDto(): ChecklistItemDto =
    ChecklistItemDto(
        id = id.orFail("id"),
        taskId = task_id.orFail("taskId"),
        title = title.orFail("title"),
        isCompleted = is_completed ?: CHECKLIST_DEFAULTS.isCompleted,
        sortOrder = sort_order ?: CHECKLIST_DEFAULTS.sortOrder,
        createdAt = created_at.orFail("createdAt"),
        updatedAt = updated_at.orFail("updatedAt"),
        checkedBy = checked_by,
        checkedAt = checked_at,
        rowVersion = row_version ?: CHECKLIST_DEFAULTS.rowVersion,
    )

private fun TagGroupDto.toProto(): TagGroupProto =
    TagGroupProto(
        id = id,
        name = name,
        color = color,
        created_at = createdAt,
        updated_at = updatedAt,
        deleted_at = deletedAt,
    )

private fun TagGroupProto.toDto(): TagGroupDto =
    TagGroupDto(
        id = id.orFail("id"),
        name = name.orFail("name"),
        color = color ?: TAG_GROUP_DEFAULTS.color,
        createdAt = created_at.orFail("createdAt"),
        updatedAt = updated_at.orFail("updatedAt"),
        deletedAt = deleted_at,
    )

private fun ProjectTagGroupDto.toProto(): ProjectTagGroupProto =
    ProjectTagGroupProto(
        project_id = projectId,
        tag_group_id = tagGroupId,
    )

private fun ProjectTagGroupProto.toDto(): ProjectTagGroupDto =
    ProjectTagGroupDto(
        projectId = project_id.orFail("projectId"),
        tagGroupId = tag_group_id.orFail("tagGroupId"),
    )

private fun SavedSearchDto.toProto(): SavedSearchProto =
    SavedSearchProto(
        id = id,
        name = name,
        query_string = queryString,
        created_at = createdAt,
        updated_at = updatedAt,
    )

private fun SavedSearchProto.toDto(): SavedSearchDto =
    SavedSearchDto(
        id = id.orFail("id"),
        name = name.orFail("name"),
        queryString = query_string.orFail("queryString"),
        createdAt = created_at.orFail("createdAt"),
        updatedAt = updated_at.orFail("updatedAt"),
    )

private fun TimeEntryDto.toProto(): TimeEntryProto =
    TimeEntryProto(
        id = id,
        task_id = taskId,
        started_at = startedAt,
        ended_at = endedAt,
        kind = kind,
        source = source,
        note = note,
        created_at = createdAt,
        updated_at = updatedAt,
        deleted_at = deletedAt,
    )

private fun TimeEntryProto.toDto(): TimeEntryDto =
    TimeEntryDto(
        id = id.orFail("id"),
        taskId = task_id.orFail("taskId"),
        startedAt = started_at.orFail("startedAt"),
        endedAt = ended_at,
        kind = kind.orFail("kind"),
        source = source.orFail("source"),
        note = note,
        createdAt = created_at.orFail("createdAt"),
        updatedAt = updated_at.orFail("updatedAt"),
        deletedAt = deleted_at,
    )

private fun ProfileDto.toProto(): ProfileProto =
    ProfileProto(
        id = id,
        name = name,
        emoji = emoji,
        color_idx = colorIdx,
        is_default = isDefault,
        created_at = createdAt,
        updated_at = updatedAt,
        user_id = userId,
    )

private fun ProfileProto.toDto(): ProfileDto =
    ProfileDto(
        id = id.orFail("id"),
        name = name.orFail("name"),
        emoji = emoji.orFail("emoji"),
        colorIdx = color_idx ?: PROFILE_DEFAULTS.colorIdx,
        isDefault = is_default ?: PROFILE_DEFAULTS.isDefault,
        createdAt = created_at.orFail("createdAt"),
        updatedAt = updated_at.orFail("updatedAt"),
        userId = user_id,
    )

private fun ChatConversationDto.toProto(): ChatConversationProto =
    ChatConversationProto(
        id = id,
        created_at = createdAt,
        updated_at = updatedAt,
    )

private fun ChatConversationProto.toDto(): ChatConversationDto =
    ChatConversationDto(
        id = id.orFail("id"),
        createdAt = created_at.orFail("createdAt"),
        updatedAt = updated_at.orFail("updatedAt"),
    )

private fun ChatMessageDto.toProto(): ChatMessageProto =
    ChatMessageProto(
        id = id,
        conversation_id = conversationId,
        role = role,
        content = content,
        status = status,
        position = position,
        created_at = createdAt,
        updated_at = updatedAt,
    )

private fun ChatMessageProto.toDto(): ChatMessageDto =
    ChatMessageDto(
        id = id.orFail("id"),
        conversationId = conversation_id.orFail("conversationId"),
        role = role ?: MESSAGE_DEFAULTS.role,
        content = content.orFail("content"),
        status = status ?: MESSAGE_DEFAULTS.status,
        position = position ?: MESSAGE_DEFAULTS.position,
        createdAt = created_at.orFail("createdAt"),
        updatedAt = updated_at.orFail("updatedAt"),
    )

// ─── The defaults ──────────────────────────────────────────────────────────────
//
// The reader needs the default of a field that is not there, and the row type
// is where the default is declared: these are the row types themselves, built
// with nothing but their required fields. A reader that kept its own copy of
// a default would be a second place where the default could drift.

private val TASK_DEFAULTS = TaskDto(id = "", title = "", createdAt = 0L, updatedAt = 0L)
private val NOTE_DEFAULTS = NoteDto(id = "", createdAt = 0L, updatedAt = 0L)
private val PROJECT_DEFAULTS = ProjectDto(id = "", name = "", color = 0, createdAt = 0L, updatedAt = 0L)
private val TAG_DEFAULTS = TagDto(id = "", name = "", color = 0, createdAt = 0L, updatedAt = 0L)
private val ATTACHMENT_DEFAULTS = AttachmentDto(id = "", taskId = "", type = "", createdAt = 0L, updatedAt = 0L)
private val ANNOTATION_DEFAULTS =
    AttachmentAnnotationDto(
        id = "",
        attachmentId = "",
        rangeStart = 0,
        rangeEnd = 0,
        quote = "",
        note = "",
        createdAt = 0L,
        updatedAt = 0L,
    )
private val DEPENDENCY_DEFAULTS = TaskDependencyDto(taskId = "", dependsOnTaskId = "")
private val REMINDER_DEFAULTS =
    TaskReminderDto(
        id = "",
        taskId = "",
        type = "",
        offsetMinutes = 0,
        fireAt = 0L,
        createdAt = 0L,
        updatedAt = 0L,
    )
private val CHECKLIST_DEFAULTS = ChecklistItemDto(id = "", taskId = "", title = "", createdAt = 0L, updatedAt = 0L)
private val TAG_GROUP_DEFAULTS = TagGroupDto(id = "", name = "", color = 0, createdAt = 0L, updatedAt = 0L)
private val PROFILE_DEFAULTS =
    ProfileDto(
        id = "",
        name = "",
        emoji = "",
        colorIdx = 0,
        isDefault = false,
        createdAt = 0L,
        updatedAt = 0L,
    )
private val MESSAGE_DEFAULTS =
    ChatMessageDto(
        id = "",
        conversationId = "",
        content = "",
        position = 0,
        createdAt = 0L,
        updatedAt = 0L,
    )

// ─── The small helpers ─────────────────────────────────────────────────────────

/**
 * A field the row cannot do without.
 *
 * The JSON payload fails to decode when such a field is missing, so the
 * Protobuf payload refuses it too: an archive that is missing the identity of
 * a row is an archive that is not an archive, and half of it is not better
 * than none of it.
 */
private fun <T : Any> T?.orFail(field: String): T =
    this ?: throw BackupPayloadError.MalformedPayload("the payload is missing required field '$field'")

/**
 * A time of the day, in the format the payload carries it in.
 *
 * The format is HH:mm:ss — the same spelling the JSON payload and the
 * database use, so the three agree on one string.
 */
private fun String?.toLocalTime(): LocalTime? =
    this?.let {
        try {
            LocalTimeFormats.parse(it)
        } catch (e: IllegalArgumentException) {
            throw BackupPayloadError.MalformedPayload("the payload carries a time that is not a time: '$it'", e)
        }
    }
