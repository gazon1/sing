package com.singularity.todo.core.backup

/*
 * The rows of a payload, by kind.
 *
 * A payload carries one list per kind, and three places read them: the
 * keep-existing filter narrows each kind on its own rules, the removals name
 * a row by its key, and the restore resolves the references of a row against
 * the rows the restore will write.
 *
 * Each of those places used to enumerate the kinds by hand, and a kind added
 * afterwards was not in the list — so a row of that kind was written over the
 * account's row instead of being kept, and its references were resolved
 * against nothing. The table here is one exhaustive `when` over the kinds, so
 * a kind added without a row here does not compile.
 */

/**
 * The rows of [kind] this payload carries.
 *
 * The rows come back as `Any`: one list per kind, and the kinds do not share
 * a row type. The reader that wants a row of its own type casts it, and the
 * cast is the price of one table instead of nineteen lists.
 */
internal fun BackupPayload.rowsOf(kind: BackupEntityKind): List<Any> =
    when (kind) {
        BackupEntityKind.TASKS -> tasks
        BackupEntityKind.NOTES -> notes
        BackupEntityKind.PROJECTS -> projects
        BackupEntityKind.TAGS -> tags
        BackupEntityKind.TAG_GROUPS -> tagGroups
        BackupEntityKind.PROJECT_TAG_GROUPS -> projectTagGroups
        BackupEntityKind.ATTACHMENTS -> attachments
        BackupEntityKind.ATTACHMENT_ANNOTATIONS -> attachmentAnnotations
        BackupEntityKind.TASK_TAGS -> taskTags
        BackupEntityKind.TASK_DEPENDENCIES -> taskDependencies
        BackupEntityKind.AGENDA_VIEWS -> agendaViews
        BackupEntityKind.TASK_REMINDERS -> taskReminders
        BackupEntityKind.PROJECT_REMINDERS -> projectReminders
        BackupEntityKind.CHECKLIST_ITEMS -> checklistItems
        BackupEntityKind.SAVED_SEARCHES -> savedSearches
        BackupEntityKind.TIME_ENTRIES -> timeEntries
        BackupEntityKind.PROFILES -> profiles
        BackupEntityKind.CHAT_CONVERSATIONS -> chatConversations
        BackupEntityKind.CHAT_MESSAGES -> chatMessages
    }

/**
 * This payload with the rows of [kind] replaced by [rows].
 *
 * The cast is the price of one table: the rows of a kind are one list, and
 * the kinds do not share a row type. The table is what keeps the kinds honest
 * — a kind added without a row here does not compile — and the cast is
 * confined to the branch that owns the row type.
 */
@Suppress("UNCHECKED_CAST")
internal fun BackupPayload.withRows(
    kind: BackupEntityKind,
    rows: List<Any>,
): BackupPayload =
    when (kind) {
        BackupEntityKind.TASKS -> {
            copy(tasks = rows as List<TaskDto>)
        }

        BackupEntityKind.NOTES -> {
            copy(notes = rows as List<NoteDto>)
        }

        BackupEntityKind.PROJECTS -> {
            copy(projects = rows as List<ProjectDto>)
        }

        BackupEntityKind.TAGS -> {
            copy(tags = rows as List<TagDto>)
        }

        BackupEntityKind.TAG_GROUPS -> {
            copy(tagGroups = rows as List<TagGroupDto>)
        }

        BackupEntityKind.PROJECT_TAG_GROUPS -> {
            copy(projectTagGroups = rows as List<ProjectTagGroupDto>)
        }

        BackupEntityKind.ATTACHMENTS -> {
            copy(attachments = rows as List<AttachmentDto>)
        }

        BackupEntityKind.ATTACHMENT_ANNOTATIONS -> {
            copy(attachmentAnnotations = rows as List<AttachmentAnnotationDto>)
        }

        BackupEntityKind.TASK_TAGS -> {
            copy(taskTags = rows as List<TaskTagDto>)
        }

        BackupEntityKind.TASK_DEPENDENCIES -> {
            copy(taskDependencies = rows as List<TaskDependencyDto>)
        }

        BackupEntityKind.AGENDA_VIEWS -> {
            copy(agendaViews = rows as List<AgendaViewDto>)
        }

        BackupEntityKind.TASK_REMINDERS -> {
            copy(taskReminders = rows as List<TaskReminderDto>)
        }

        BackupEntityKind.PROJECT_REMINDERS -> {
            copy(projectReminders = rows as List<ProjectReminderDto>)
        }

        BackupEntityKind.CHECKLIST_ITEMS -> {
            copy(checklistItems = rows as List<ChecklistItemDto>)
        }

        BackupEntityKind.SAVED_SEARCHES -> {
            copy(savedSearches = rows as List<SavedSearchDto>)
        }

        BackupEntityKind.TIME_ENTRIES -> {
            copy(timeEntries = rows as List<TimeEntryDto>)
        }

        BackupEntityKind.PROFILES -> {
            copy(profiles = rows as List<ProfileDto>)
        }

        BackupEntityKind.CHAT_CONVERSATIONS -> {
            copy(chatConversations = rows as List<ChatConversationDto>)
        }

        BackupEntityKind.CHAT_MESSAGES -> {
            copy(chatMessages = rows as List<ChatMessageDto>)
        }
    }

/**
 * The key the row of [kind] is looked up under.
 *
 * A row is "the same row" when it has the same key **within the same kind**,
 * and the key of a join row is the pair of ids it joins — the two halves,
 * joined the way the removals and the keep-existing filter join them.
 */
internal fun rowKeyOf(
    kind: BackupEntityKind,
    row: Any,
): String =
    when (kind) {
        BackupEntityKind.TASKS -> {
            (row as TaskDto).id
        }

        BackupEntityKind.NOTES -> {
            (row as NoteDto).id
        }

        BackupEntityKind.PROJECTS -> {
            (row as ProjectDto).id
        }

        BackupEntityKind.TAGS -> {
            (row as TagDto).id
        }

        BackupEntityKind.TAG_GROUPS -> {
            (row as TagGroupDto).id
        }

        BackupEntityKind.PROJECT_TAG_GROUPS -> {
            (row as ProjectTagGroupDto).projectId.link(row.tagGroupId)
        }

        BackupEntityKind.ATTACHMENTS -> {
            (row as AttachmentDto).id
        }

        BackupEntityKind.ATTACHMENT_ANNOTATIONS -> {
            (row as AttachmentAnnotationDto).id
        }

        BackupEntityKind.TASK_TAGS -> {
            (row as TaskTagDto).taskId.link(row.tagId)
        }

        BackupEntityKind.TASK_DEPENDENCIES -> {
            (row as TaskDependencyDto).taskId.link(row.dependsOnTaskId)
        }

        BackupEntityKind.AGENDA_VIEWS -> {
            (row as AgendaViewDto).id
        }

        BackupEntityKind.TASK_REMINDERS -> {
            (row as TaskReminderDto).id
        }

        BackupEntityKind.PROJECT_REMINDERS -> {
            (row as ProjectReminderDto).id
        }

        BackupEntityKind.CHECKLIST_ITEMS -> {
            (row as ChecklistItemDto).id
        }

        BackupEntityKind.SAVED_SEARCHES -> {
            (row as SavedSearchDto).id
        }

        BackupEntityKind.TIME_ENTRIES -> {
            (row as TimeEntryDto).id
        }

        BackupEntityKind.PROFILES -> {
            (row as ProfileDto).id
        }

        BackupEntityKind.CHAT_CONVERSATIONS -> {
            (row as ChatConversationDto).id
        }

        BackupEntityKind.CHAT_MESSAGES -> {
            (row as ChatMessageDto).id
        }
    }

/**
 * The rows of [kind] that are there when the chain has run.
 *
 * The set starts from the rows the account already holds — a restore is
 * additive everywhere but the removals, so a row the account has is there at
 * the end — and the chain's own rows are folded in, in the order the chain is
 * applied: a payload's rows are written first and its removals go after them,
 * so a row that is removed and written again further down the chain is there
 * at the end, and the answer keeps it.
 *
 * A restore that keeps the rows the account holds drops the removals whole —
 * it was asked to leave what is there alone — so nothing is taken out of the
 * answer there.
 */
internal fun survivingIds(
    payloads: List<BackupPayload>,
    kind: BackupEntityKind,
    removalsApply: Boolean,
    account: Map<BackupEntityKind, Set<String>>,
): Set<String> {
    val surviving = account[kind].orEmpty().toMutableSet()
    for (payload in payloads) {
        payload.rowsOf(kind).forEach { row -> surviving.add(rowKeyOf(kind, row)) }
        if (removalsApply) {
            payload.removals[kind].orEmpty().forEach { surviving.remove(it) }
        }
    }
    return surviving
}
