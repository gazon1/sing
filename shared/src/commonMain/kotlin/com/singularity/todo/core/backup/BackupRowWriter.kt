package com.singularity.todo.core.backup

/*
 * What the writer of a kind of row does when it writes that row again.
 *
 * The filter that keeps the rows the account holds has to know this: a row
 * that an earlier payload of the chain wrote may travel again only when the
 * writer of its kind puts the archive's row where the row it finds stands.
 */

/**
 * Whether the writer of [kind] puts the archive's row where the row it finds
 * stands — that is, whether writing the same row twice leaves the second
 * version of it behind.
 *
 * ## The table
 *
 * The answer is read off the writer, not off the name of the method: a method
 * called `upsert` that was not an upsert would be a lie, and so would a method
 * called `insert` that was one. The column says what the writer is, taken from
 * the DAO's own annotation and its SQL.
 *
 * | kind | the writer | what a second write does |
 * |---|---|---|
 * | `TASKS` | `TaskDao.upsert` — `@Upsert` | the row is replaced |
 * | `NOTES` | `NoteDao.upsert` — `@Upsert` | the row is replaced |
 * | `PROJECTS` | `ProjectDao.upsert` — `@Upsert` | the row is replaced |
 * | `TAGS` | `TagDao.upsert` — `@Upsert` | the row is replaced |
 * | `TAG_GROUPS` | `TagGroupDao.upsert` — `@Upsert` | the row is replaced |
 * | `PROFILES` | `ProfileDao.upsert` — `@Upsert` | the row is replaced |
 * | `PROJECT_TAG_GROUPS` | `ProjectInheritedTagGroupDao.insert` — `@Insert(onConflict = REPLACE)` | the row is replaced |
 * | `AGENDA_VIEWS` | `AgendaViewDao.upsert` — `@Upsert` | the row is replaced |
 * | `SAVED_SEARCHES` | `SavedSearchDao.upsert` — `@Upsert` | the row is replaced |
 * | `ATTACHMENTS` | `AttachmentDao.upsert` — `@Upsert` | the row is replaced |
 * | `ATTACHMENT_ANNOTATIONS` | `AttachmentAnnotationDao.upsert` — `@Upsert` | the row is replaced |
 * | `TASK_TAGS` | `TaskDao.upsertTagCrossRef` — `@Upsert` | the row is replaced |
 * | `TASK_DEPENDENCIES` | `TaskDao.upsertDependency` — `@Upsert` | the row is replaced |
 * | `TASK_REMINDERS` | `ReminderDao.upsert` — `@Upsert` | the row is replaced |
 * | `PROJECT_REMINDERS` | `ProjectReminderDao.upsert` — `@Upsert` | the row is replaced |
 * | `CHECKLIST_ITEMS` | `ChecklistDao.upsert` — `@Upsert` | the row is replaced |
 * | `TIME_ENTRIES` | `TimeEntryDao.upsert` — `@Upsert` | the row is replaced |
 * | `CHAT_CONVERSATIONS` | `ChatConversationDao.updateForUser`, then `insertIfAbsent` | the row of this profile is updated |
 *
 * The chat messages are not in the table: their rule is a rule of their own —
 * a message stands at a place in its conversation, and the place is what makes
 * it a row (see `keepChatMessages`).
 *
 * ## The kinds that are not in the table
 *
 * A kind that is not in the table keeps the protection: the row an earlier
 * payload of the chain wrote is not written again. That is the safe answer
 * for a writer nobody has read — a plain `@Insert` collides on the primary
 * key and the row is dropped — and a kind added later lands there until
 * somebody reads its writer and puts it in the table.
 */
internal fun writerReplacesRow(kind: BackupEntityKind): Boolean = kind in REPLACING_WRITERS

/**
 * The kinds whose writer replaces the row it finds.
 *
 * The set is the table above, in code: a kind is here because its writer
 * replaces the row it finds, and the table above is where that is said in
 * words.
 */
private val REPLACING_WRITERS: Set<BackupEntityKind> =
    setOf(
        BackupEntityKind.TASKS,
        BackupEntityKind.NOTES,
        BackupEntityKind.PROJECTS,
        BackupEntityKind.TAGS,
        BackupEntityKind.TAG_GROUPS,
        BackupEntityKind.PROFILES,
        BackupEntityKind.PROJECT_TAG_GROUPS,
        BackupEntityKind.AGENDA_VIEWS,
        BackupEntityKind.SAVED_SEARCHES,
        BackupEntityKind.ATTACHMENTS,
        BackupEntityKind.ATTACHMENT_ANNOTATIONS,
        BackupEntityKind.TASK_TAGS,
        BackupEntityKind.TASK_DEPENDENCIES,
        BackupEntityKind.TASK_REMINDERS,
        BackupEntityKind.PROJECT_REMINDERS,
        BackupEntityKind.CHECKLIST_ITEMS,
        BackupEntityKind.TIME_ENTRIES,
        BackupEntityKind.CHAT_CONVERSATIONS,
    )
