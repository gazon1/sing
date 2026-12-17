package com.singularity.todo.core.backup

import com.singularity.todo.core.attachments.AttachmentEntity
import com.singularity.todo.core.attachments.annotation.AttachmentAnnotationEntity
import com.singularity.todo.core.database.AgendaViewEntity
import com.singularity.todo.core.database.ChecklistItemEntity
import com.singularity.todo.core.database.NoteEntity
import com.singularity.todo.core.database.ProfileEntity
import com.singularity.todo.core.database.ProjectEntity
import com.singularity.todo.core.database.ProjectInheritedTagGroupCrossRef
import com.singularity.todo.core.database.ProjectReminderEntity
import com.singularity.todo.core.database.SavedSearchEntity
import com.singularity.todo.core.database.TagEntity
import com.singularity.todo.core.database.TagGroupEntity
import com.singularity.todo.core.database.TaskDependencyCrossRef
import com.singularity.todo.core.database.TaskEntity
import com.singularity.todo.core.database.TaskReminderEntity
import com.singularity.todo.core.database.TaskTagCrossRef
import com.singularity.todo.feature.ai.chat.data.ChatConversationEntity
import com.singularity.todo.feature.ai.chat.data.ChatMessageEntity
import com.singularity.todo.feature.timetracking.data.TimeEntryEntity
import java.lang.reflect.Modifier

/**
 * One entity and the backup row that is supposed to mirror it.
 *
 * The two checks that read this table ask the same question from two sides: the
 * column guard asks whether the row **declares** every column of the entity, and
 * the round-trip check asks whether every one of those columns **survives** the
 * trip out and back. A table that named the entities but not the exclusions
 * would answer the first question vacuously, so the exclusions are written down
 * here, each with the reason it exists.
 *
 * @property entity the table the archive reads.
 * @property table the name that table has in the database.
 * @property row the backup row that mirrors it.
 * @property rowType the name the row is called in the format — what a failure
 *   names, so the failure says which row type is missing a column.
 * @property excluded the entity's own properties the row does not declare, and
 *   why each one is left out. The list is a written decision: a property that
 *   is not on it is expected in the row.
 * @property carries what the row carries of the entity, said out loud. A row
 *   type the payload does not carry whole has to say which fields it means; a
 *   row type it carries whole says that too, so that a type nobody thought about
 *   is a missing line rather than a silent skip.
 */
internal class BackupRowCoverage(
    val entity: Class<*>,
    val table: String,
    val row: Class<*>,
    val rowType: String,
    val excluded: Map<String, String>,
    val carries: String = "every column of the entity",
)

/** The sync columns belong to the sync engine, not to the account's data. */
internal const val SYNC_COLUMNS_REASON =
    "the sync columns are written by the sync engine, not by the account's data"

/** The owner is stamped by the restore; the archive does not carry it. */
internal const val OWNER_REASON =
    "the owner is stamped by the restore — the archive must not say whose row this is"

/**
 * Every entity that has a backup row, and the row that mirrors it.
 *
 * The list is complete on purpose: an entity that is added and not listed here
 * is an entity nothing checks, and a row type that is added and not listed is a
 * row type whose entity is checked against the wrong row. The guard says so when
 * it finds one.
 */
internal val backupRowCoverages: List<BackupRowCoverage> =
    listOf(
        coverage(
            TaskEntity::class.java,
            "tasks",
            TaskDto::class.java,
            "TaskDto",
            "userId" to OWNER_REASON,
            "sync" to SYNC_COLUMNS_REASON,
        ),
        coverage(
            NoteEntity::class.java,
            "notes",
            NoteDto::class.java,
            "NoteDto",
            "userId" to OWNER_REASON,
            "sync" to SYNC_COLUMNS_REASON,
        ),
        coverage(
            ProjectEntity::class.java,
            "projects",
            ProjectDto::class.java,
            "ProjectDto",
            "userId" to OWNER_REASON,
            "sync" to SYNC_COLUMNS_REASON,
        ),
        coverage(
            TagEntity::class.java,
            "tags",
            TagDto::class.java,
            "TagDto",
            "userId" to OWNER_REASON,
            "sync" to SYNC_COLUMNS_REASON,
            "nameNormalized" to
                "the normalized name is derived from the name — the archive carries the name itself",
        ),
        coverage(
            TagGroupEntity::class.java,
            "tag_groups",
            TagGroupDto::class.java,
            "TagGroupDto",
            "userId" to OWNER_REASON,
            "sync" to SYNC_COLUMNS_REASON,
        ),
        linkCoverage(TaskTagCrossRef::class.java, "task_tags", TaskTagDto::class.java, "TaskTagDto"),
        linkCoverage(
            TaskDependencyCrossRef::class.java,
            "task_dependencies",
            TaskDependencyDto::class.java,
            "TaskDependencyDto",
        ),
        linkCoverage(
            ProjectInheritedTagGroupCrossRef::class.java,
            "project_tag_groups",
            ProjectTagGroupDto::class.java,
            "ProjectTagGroupDto",
        ),
        coverage(
            TaskReminderEntity::class.java,
            "task_reminders",
            TaskReminderDto::class.java,
            "TaskReminderDto",
            "userId" to OWNER_REASON,
        ),
        coverage(
            ProjectReminderEntity::class.java,
            "project_reminders",
            ProjectReminderDto::class.java,
            "ProjectReminderDto",
            "userId" to OWNER_REASON,
        ),
        coverage(
            ChecklistItemEntity::class.java,
            "checklist_items",
            ChecklistItemDto::class.java,
            "ChecklistItemDto",
        ),
        coverage(
            TimeEntryEntity::class.java,
            "time_entries",
            TimeEntryDto::class.java,
            "TimeEntryDto",
            "userId" to OWNER_REASON,
            "sync" to SYNC_COLUMNS_REASON,
        ),
        coverage(
            SavedSearchEntity::class.java,
            "saved_searches",
            SavedSearchDto::class.java,
            "SavedSearchDto",
            "userId" to OWNER_REASON,
        ),
        coverage(
            AgendaViewEntity::class.java,
            "agenda_views",
            AgendaViewDto::class.java,
            "AgendaViewDto",
            "userId" to OWNER_REASON,
        ),
        // The profile is the one row that carries its owner: the restore writes
        // the profiles back as they were, so the owner of a profile is part of
        // the profile and not a thing the restore stamps.
        coverage(ProfileEntity::class.java, "profiles", ProfileDto::class.java, "ProfileDto"),
        coverage(
            AttachmentEntity::class.java,
            "attachments",
            AttachmentDto::class.java,
            "AttachmentDto",
            "userId" to OWNER_REASON,
            "serverVersion" to SYNC_COLUMNS_REASON,
            "hlc" to SYNC_COLUMNS_REASON,
        ),
        coverage(
            AttachmentAnnotationEntity::class.java,
            "attachment_annotations",
            AttachmentAnnotationDto::class.java,
            "AttachmentAnnotationDto",
            "userId" to OWNER_REASON,
            "syncStatus" to SYNC_COLUMNS_REASON,
            "serverVersion" to SYNC_COLUMNS_REASON,
            "hlc" to SYNC_COLUMNS_REASON,
        ),
        coverage(
            ChatConversationEntity::class.java,
            "chat_conversations",
            ChatConversationDto::class.java,
            "ChatConversationDto",
            "userId" to OWNER_REASON,
        ),
        coverage(
            ChatMessageEntity::class.java,
            "chat_messages",
            ChatMessageDto::class.java,
            "ChatMessageDto",
            "userId" to OWNER_REASON,
        ),
    )

/** The coverage of one pair, with the exclusions written out. */
private fun coverage(
    entity: Class<*>,
    table: String,
    row: Class<*>,
    rowType: String,
    vararg excluded: Pair<String, String>,
) = BackupRowCoverage(entity, table, row, rowType, excluded.toMap())

/** The coverage of a link row, which carries the two ends and nothing else. */
private fun linkCoverage(
    entity: Class<*>,
    table: String,
    row: Class<*>,
    rowType: String,
) = BackupRowCoverage(
    entity = entity,
    table = table,
    row = row,
    rowType = rowType,
    excluded = emptyMap(),
    carries = "both ends of the link — the row has no fields of its own",
)

/**
 * The tables that deliberately have no backup row, and why.
 *
 * The list is here so that a table added without a row type is a decision
 * somebody wrote down, rather than a gap the column guard cannot see: the guard
 * compares the tables of the database against this list and the covered ones.
 */
internal val tablesWithoutABackupRow: Map<String, String> =
    mapOf(
        "tasks_fts" to
            "a full-text index over the tasks, which are backed up on their own",
        "notes_fts" to
            "a full-text index over the notes, which are backed up on their own",
        "projects_fts" to
            "a full-text index over the projects, which are backed up on their own",
        "tags_fts" to
            "a full-text index over the tags, which are backed up on their own",
        "llm_usage" to
            "the local record of what the AI cost — a running total, not the account's data",
        "attachment_cleanup" to
            "the queue of files the cleanup job owns — a job's scratch, not the account's data",
        "profile_cleanup_obligation" to
            "the journal of the work a profile wipe owes — a cleanup job's own scratch, " +
            "not the account's data",
        "profile_lifecycle_outbox" to
            "the queue of profile changes waiting to be sent — the device's own unsent " +
            "intent, not the account's content",
        "profile_lifecycle_state" to
            "the cursor of the account-wide profile feed — the device's own progress, " +
            "not the account's content",
        "profile_tombstone" to
            "the local record of the profiles that are gone for good — a restored tombstone " +
            "would bring back a deleted profile, so they arrive from the server's feed",
        "sync_outbox" to
            "the queue of changes waiting to be sent to the server — the sync machinery, not the data itself",
        "sync_dead_letter" to
            "the queue of changes the server refused — a failure log of the sync, not the data itself",
        "sync_state" to
            "the sync engine's own state — its cursor, not the account's data",
        "sync_shadow" to
            "the shadow the sync keeps of a row it has already sent — the sync's own bookkeeping",
        "remote_configs" to
            "the configuration the server hands out — the server's data, not the account's",
        "remote_config_cache" to
            "the cached copy of the server's configuration — the server's data, not the account's",
        "calendar_sync_task_map" to
            "the mapping between a calendar event and a task — the calendar link, restored from the calendar",
        "calendar_sync_state" to
            "the calendar sync's own state — its cursor, not the account's data",
        "google_event_shadow" to
            "the shadow of an event the calendar holds — the calendar's copy, not the account's",
        "calendar_import_event" to
            "an event imported from a calendar — the calendar's copy, restored from the calendar",
        "ai_proposal" to
            "a proposal the AI made that the user has not accepted yet — a draft, not the account's data",
        "ai_proposal_item" to
            "a row of a proposal the AI made that the user has not accepted yet — a draft, not the account's data",
    )

// ── the reflection the two checks share ──────────────────────────────────────

/** The properties an entity declares. */
internal fun Class<*>.entityProperties(): Set<String> =
    declaredFields
        .filter { !it.isSynthetic && !Modifier.isStatic(it.modifiers) }
        .map { it.name }
        .toSet()

/** The properties a backup row declares. */
internal fun Class<*>.rowFields(): Set<String> =
    declaredFields
        .filter { !it.isSynthetic && !Modifier.isStatic(it.modifiers) }
        .map { it.name }
        .toSet()

/**
 * The columns of [coverage]'s entity that its row does not declare.
 *
 * The answer is a list of sentences, each naming the entity, the column and the
 * row type — the three things a reader needs to know where to look. The column
 * names come from the exported schema of the database, so they are the names the
 * database knows them by.
 */
internal fun missingColumns(
    coverage: BackupRowCoverage,
    columns: Map<String, String>,
): List<String> {
    val declared = coverage.row.rowFields()
    return coverage.entity
        .entityProperties()
        .filter { it !in coverage.excluded }
        .filter { it !in declared }
        .map { property ->
            val column = columns[property] ?: property
            "the entity '${coverage.entity.simpleName}' has the column '$column', " +
                "and the backup row '${coverage.rowType}' declares no field for it"
        }
}

/**
 * The fields of [original] that [restored] does not carry.
 *
 * The fields are the entity's own, read by reflection, so a field added to the
 * entity is compared without anybody having to remember to add it to a list of
 * assertions. The excluded ones are the ones the coverage table declares.
 *
 * The answer is a list of field names, and the failure that uses it names the
 * field that did not come back.
 */
internal fun mismatchedFields(
    original: Any,
    restored: Any,
    excluded: Set<String>,
): List<String> =
    original.javaClass.declaredFields
        .filter { !it.isSynthetic && !Modifier.isStatic(it.modifiers) }
        .filter { it.name !in excluded }
        .filter { field ->
            field.isAccessible = true
            field.get(original) != field.get(restored)
        }.map { it.name }
