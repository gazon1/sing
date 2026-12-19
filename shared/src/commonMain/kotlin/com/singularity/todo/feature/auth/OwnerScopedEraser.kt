package com.singularity.todo.feature.auth

import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.RoomUnitOfWork
import com.singularity.todo.core.database.UnitOfWork
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.log.Redaction

/**
 * Removes every local row belonging to one account, and nothing belonging to another.
 *
 * Used when an account is replaced, so that the next account does not see the previous
 * one's data — and, just as importantly, so that signing in does not silently destroy
 * what the outgoing account had not yet sent anywhere.
 *
 * ## Why this class exists rather than a dozen queries at the call site
 *
 * The deletes have an **order**, and the order is load-bearing rather than stylistic.
 * Four tables carry no `user_id` and are reached through their parent:
 * `task_tags` and `task_dependencies` and `checklist_items` through `tasks`,
 * `project_tag_groups` through `projects`. Deleting a parent first orphans its children,
 * and an orphaned row is neither the old account's (the parent it named is gone) nor the
 * new one's — it is unreachable data that a later sign-in can collide with.
 *
 * Keeping the order in one place means it cannot be got wrong by a caller that lists the
 * tables in a different order, which is the whole failure mode of "just delete the rows".
 *
 * The content and sync metadata are erased together. Rotating the owner's
 * incarnation in the same transaction rejects work captured before the erase.
 *
 * @param database the Room database. Every delete is scoped by the id list the
 * [OwnerRowIdResolver] produced — never by a LIKE pattern over `user_id`.
 * @param log records what was removed, by count, with the owner redacted.
 */
class OwnerScopedEraser(
    private val database: AppDatabase,
    private val log: (String) -> Unit = {},
    private val unitOfWork: UnitOfWork = RoomUnitOfWork(database),
) {
    /**
     * Deletes every row that [resolved] says belongs to [OwnerRowIds.ownerId].
     *
     * Takes the resolved ids rather than an owner, so the caller cannot erase a scope it
     * has not resolved first — and so a test can assert on the resolution without a
     * database write being anywhere in reach.
     *
     * @return the number of rows removed per table, for logging and for a test that needs
     * to distinguish "removed nothing" from "removed the wrong nothing".
     */
    suspend fun erase(resolved: OwnerRowIds): EraseCounts =
        unitOfWork.write {
            require(resolved.scopedUserIds.isNotEmpty()) {
                "refusing to erase an owner with no resolved scope; resolve first"
            }
            val scopes = OwnerRowIdResolver(database).resolve(UserId(resolved.ownerId)).scopedUserIds

            val erase = database.ownerEraseDao()

            // ── Children first ──────────────────────────────────────────────────────
            // Each reaches its own parent; `project_tag_groups` is scoped through
            // `projects`, not `tasks`, and an EXISTS against the wrong parent deletes
            // nothing while reporting success.
            //
            // The parent ids are read BEFORE any row is deleted: once a task is gone there
            // is no query that can find the children that named it.
            val scope = database.ownerScopeDao()
            val taskIds = scope.listTaskIdsForOwner(scopes)
            val projectIds = scope.listProjectIdsForOwner(scopes)

            val tagRefs = if (taskIds.isEmpty()) 0 else erase.deleteTagRefs(taskIds, scopes)
            val dependencies = if (taskIds.isEmpty()) 0 else erase.deleteDependencies(taskIds, scopes)
            val checklists = if (taskIds.isEmpty()) 0 else erase.deleteChecklistItems(taskIds, scopes)
            val inherited =
                if (projectIds.isEmpty()) {
                    0
                } else {
                    erase.deleteInheritedTagGroups(projectIds, scopes)
                }

            // ── Parents ─────────────────────────────────────────────────────────────
            // These carry their own `user_id`, so the scope list alone selects them; the
            // id list above is only there to scope a child lookup.
            val notes = erase.deleteNotes(scopes)
            val projects = erase.deleteProjects(scopes)
            val tags = erase.deleteTags(scopes)
            val taskReminders = erase.deleteTaskReminders(scopes)
            val projectReminders = erase.deleteProjectReminders(scopes)
            val tagGroups = erase.deleteTagGroups(scopes)
            // Hard delete: time entries are append-only accounting facts — a correction is
            // a new entry, not a restoration of the old one. Using soft-delete here would
            // leave the row in the database under the old owner after the erase, which is
            // the opposite of what the operation promises.
            val timeEntries = erase.deleteTimeEntries(scopes)
            val agendaViews = erase.deleteAgendaViews(scopes)
            val chatMessages = erase.deleteChatMessages(scopes)
            val chatConversations = erase.deleteChatConversations(scopes)
            val tasks = erase.deleteTasks(scopes)

            // ── Sync state ──────────────────────────────────────────────────────────
            // The queue last: if it went first, a failure during the deletes would leave
            // patches whose rows no longer exist, and the server would be told about a
            // document the device has forgotten.
            val outbox = database.syncOutboxDao().deleteForOwner(resolved.ownerId)
            // The shelf's two kinds are counted apart before it is emptied: the erase
            // takes both of them, and the report says which was which.
            val deadLetterInbound = database.syncDeadLetterDao().countInboundForOwner(resolved.ownerId)
            val deadLetter = database.syncDeadLetterDao().deleteForOwner(resolved.ownerId)
            val shadow = database.syncShadowDao().deleteForOwner(resolved.ownerId)
            database.syncStateDao().deleteForOwner(resolved.ownerId)
            database.syncStateDao().rotateOwnerIncarnation(resolved.ownerId)

            val counts =
                EraseCounts(
                    tasks = tasks,
                    notes = notes,
                    projects = projects,
                    tags = tags,
                    tagRefs = tagRefs,
                    dependencies = dependencies,
                    checklists = checklists,
                    inheritedTagGroups = inherited,
                    taskReminders = taskReminders,
                    projectReminders = projectReminders,
                    tagGroups = tagGroups,
                    timeEntries = timeEntries,
                    agendaViews = agendaViews,
                    chatConversations = chatConversations,
                    chatMessages = chatMessages,
                    outbox = outbox,
                    deadLetter = deadLetter,
                    deadLetterInbound = deadLetterInbound,
                    shadows = shadow,
                )
            log(
                "Erased local data for owner=${Redaction.redactEmail(resolved.ownerId)}: " +
                    "tasks=${counts.tasks} notes=${counts.notes} projects=${counts.projects} " +
                    "tags=${counts.tags} children=${counts.childRows}",
            )
            counts
        }

    /**
     * Counts the rows that [resolved] says belong to [OwnerRowIds.ownerId], without deleting any.
     *
     * Identical structure to [erase] — same reads, same ordering — so the counts are accurate
     * even for tables where the count depends on a parent id that must be read first.
     *
     * @return what [erase] would remove, with all delete- calls replaced by count- calls.
     */
    suspend fun preview(resolved: OwnerRowIds): EraseCounts {
        val scopes = resolved.scopedUserIds
        require(scopes.isNotEmpty()) {
            "refusing to preview an owner with no resolved scope; resolve first"
        }

        val scope = database.ownerScopeDao()
        val taskIds = scope.listTaskIdsForOwner(scopes)
        val projectIds = scope.listProjectIdsForOwner(scopes)

        val preview = database.ownerEraseDao()
        val tagRefs = if (taskIds.isEmpty()) 0 else preview.countTagRefs(taskIds, scopes)
        val dependencies = if (taskIds.isEmpty()) 0 else preview.countDependencies(taskIds, scopes)
        val checklists = if (taskIds.isEmpty()) 0 else preview.countChecklistItems(taskIds, scopes)
        val inherited =
            if (projectIds.isEmpty()) {
                0
            } else {
                preview.countInheritedTagGroups(projectIds, scopes)
            }

        val notes = preview.countNotes(scopes)
        val projects = preview.countProjects(scopes)
        val tags = preview.countTags(scopes)
        val taskReminders = preview.countTaskReminders(scopes)
        val projectReminders = preview.countProjectReminders(scopes)
        val tagGroups = preview.countTagGroups(scopes)
        val timeEntries = preview.countTimeEntries(scopes)
        val agendaViews = preview.countAgendaViews(scopes)
        val chatMessages = preview.countChatMessages(scopes)
        val chatConversations = preview.countChatConversations(scopes)
        val tasks = preview.countTasks(scopes)

        val outbox = database.syncOutboxDao().countForOwner(resolved.ownerId)
        val shelf = database.syncDeadLetterDao()
        val deadLetter = shelf.countForOwner(resolved.ownerId)
        val deadLetterInbound = shelf.countInboundForOwner(resolved.ownerId)
        val shadow = database.syncShadowDao().countForOwner(resolved.ownerId)

        return EraseCounts(
            tasks = tasks,
            notes = notes,
            projects = projects,
            tags = tags,
            tagRefs = tagRefs,
            dependencies = dependencies,
            checklists = checklists,
            inheritedTagGroups = inherited,
            taskReminders = taskReminders,
            projectReminders = projectReminders,
            tagGroups = tagGroups,
            timeEntries = timeEntries,
            agendaViews = agendaViews,
            chatConversations = chatConversations,
            chatMessages = chatMessages,
            outbox = outbox,
            deadLetter = deadLetter,
            deadLetterInbound = deadLetterInbound,
            shadows = shadow,
        )
    }
}

/**
 * Rows removed per table by one [OwnerScopedEraser.erase].
 *
 * Carried rather than returned as `Unit` so a caller — or a test — can tell "there was
 * nothing to remove" from "the delete matched a different set than expected". Both look
 * identical from the outside otherwise, and only one of them is correct.
 *
 * Implements [OwnerOperationCounts] so that the 12 shared counters are declared in
 * one place; the 5 child-row counters and 2 computed properties are erase-specific.
 */
data class EraseCounts(
    // ── 14 shared counters (OwnerOperationCounts) ────────────────────────────
    override val tasks: Int = 0,
    override val notes: Int = 0,
    override val projects: Int = 0,
    override val tags: Int = 0,
    override val tagGroups: Int = 0,
    override val taskReminders: Int = 0,
    override val projectReminders: Int = 0,
    override val timeEntries: Int = 0,
    override val agendaViews: Int = 0,
    override val chatConversations: Int = 0,
    override val chatMessages: Int = 0,
    override val outbox: Int = 0,
    override val deadLetter: Int = 0,
    override val shadows: Int = 0,
    // ── Erase-specific ─────────────────────────────────────────────────────
    // The shelved rows that are *remote changes this device could not read*: the
    // shelf holds two kinds of row, this device's own patches that the server would
    // not take and inbound events whose payload arrived and could not be decoded. A
    // number that says "12 shelved patches" is a lie when three of them are the
    // second kind — they are not patches, they cannot be retried, and they are
    // evidence of a change the server holds and this device does not. The erase
    // removes both kinds; this says which of them there were.
    val deadLetterInbound: Int = 0,
    val tagRefs: Int = 0,
    val dependencies: Int = 0,
    val checklists: Int = 0,
    val inheritedTagGroups: Int = 0,
) : OwnerOperationCounts {
    /** Every row removed that hangs off a parent by id rather than carrying its own owner. */
    val childRows: Int get() = tagRefs + dependencies + checklists + inheritedTagGroups

    /**
     * The shelved rows that are this device's own patches — the ones that could be
     * put back on the outbox.
     */
    val deadLetterOutbound: Int get() = deadLetter - deadLetterInbound

    /** Whether anything at all was removed. */
    override val isEmpty: Boolean
        get() =
            tasks + notes + projects + tags + childRows +
                taskReminders + projectReminders + tagGroups + timeEntries + agendaViews +
                chatConversations + chatMessages +
                outbox + deadLetter + shadows == 0

    override fun toString(): String =
        buildString {
            append("{")
            append("tasks=").append(tasks)
            append(", notes=").append(notes)
            append(", projects=").append(projects)
            append(", tags=").append(tags)
            append(", childRows=").append(childRows)
            append(", sync=").append(syncTotal)
            append("}")
        }
}
