package com.singularity.todo.feature.auth

import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.RoomUnitOfWork
import com.singularity.todo.core.database.UnitOfWork
import com.singularity.todo.core.log.Redaction

/**
 * Moves every local row from one owner to another, and nothing belonging to a third.
 *
 * The counterpart to [OwnerScopedEraser]: where that answers "which rows would vanish",
 * this answers "which rows change hands", which is what an offline user choosing to
 * attach an account needs.
 *
 * ## Why the outbox moves too, and why that is the load-bearing part
 *
 * The data rows are the obvious half. The queued patches are the half that decides
 * whether the operation achieves anything at all. A task created offline was queued
 * under the local owner even though the push was cancelled — the write pipeline queues
 * regardless of whether a session may send it — so after a transfer that moved only the
 * data the account would hold the task locally and the server would never hear about
 * it. Nothing would report an error: the push simply finds nothing for that owner.
 *
 * ## Why profiles move last
 *
 * A profile row is what resolves an owner to a set of scopes. Flipping `profiles.user_id`
 * first would make a half-moved set visible to the new owner — some of the user's tasks
 * present, the rest missing, with no indication which. Left until last, the new owner
 * resolves nothing until the move is complete, so a failure part-way leaves the rows
 * where they were rather than showing up as a partially imported account.
 *
 * ## Why the whole transfer is one transaction
 *
 * The statements are separate, and a transfer is many statements: one per table per
 * scope pair, then the sync tables, then the ownership. Run without a transaction, a
 * failure in the middle of them leaves the rows split across two owners — the tasks
 * under the account and the profiles under the local owner, say — and the local session
 * that is restored afterwards sees neither: the rows are there, but they are filed
 * under an owner that no longer resolves them.
 *
 * A retry does not repair that state either: the resolver only finds what is still
 * filed under the old owner, so the half that already moved is never moved again.
 *
 * So the whole operation runs inside one [UnitOfWork]. A failure — or a cancellation —
 * before the commit leaves the database exactly as it was, and the caller's promise to
 * the user ("your data stays with you") becomes true rather than aspirational. This is
 * the same seam [OwnerScopedEraser] uses.
 *
 * @param database the Room database. Every update is an exact `(from, to)` equality
 * match on `user_id` — never a pattern.
 * @param log records what moved, by count, with both owners redacted.
 * @param unitOfWork the transaction the transfer runs in. Injectable so a test can
 * bind a real one over a real database; production uses [RoomUnitOfWork].
 */
class OwnerScopedReassigner(
    private val database: AppDatabase,
    private val log: (String) -> Unit = {},
    private val unitOfWork: UnitOfWork = RoomUnitOfWork(database),
) {
    /**
     * Re-files every scope in [mapping] onto its counterpart.
     *
     * Takes the mapping rather than two owners, so a caller cannot invent a pairing that
     * the resolver did not compose.
     *
     * @return rows moved per table, so a caller can tell "moved nothing" from "moved the
     * wrong nothing" — both look identical from the outside and only one is right.
     */
    suspend fun reassign(mapping: OwnerIdMapping): ReassignCounts {
        require(!mapping.isEmpty) { "refusing to reassign an owner with no resolved scope; resolve first" }

        // One transaction around every statement of the transfer: a failure half way
        // through has to leave the database as it was, not half moved.
        val counts = unitOfWork.write { moveRows(mapping) }

        // Logged after the commit, so the line cannot claim a transfer that a rollback
        // undid.
        log(
            "Moved local data ${Redaction.redactEmail(mapping.fromOwnerId)} → " +
                "${Redaction.redactEmail(mapping.toOwnerId)}: $counts",
        )
        return counts
    }

    /**
     * The statements of the transfer, in the order they have to run in.
     *
     * Runs inside the caller's transaction; the counts it returns are the rows that
     * actually moved.
     */
    private suspend fun moveRows(mapping: OwnerIdMapping): ReassignCounts {
        val dao = database.ownerReassignDao()

        // ── Data rows, one scope pair at a time ──────────────────────────────────
        //
        // Accumulated across pairs rather than overwritten: the default profile's
        // scope and each other profile's are separate statements, and the count is
        // the whole total, not the last pair's share.
        var tasks = 0
        var notes = 0
        var projects = 0
        var tags = 0
        var tagGroups = 0
        var taskReminders = 0
        var projectReminders = 0
        var timeEntries = 0
        var agendaViews = 0
        var chatConversations = 0
        var chatMessages = 0

        for ((from, to) in mapping.pairs) {
            tasks += dao.reassignTasks(from, to)
            notes += dao.reassignNotes(from, to)
            projects += dao.reassignProjects(from, to)
            tags += dao.reassignTags(from, to)
            tagGroups += dao.reassignTagGroups(from, to)
            taskReminders += dao.reassignTaskReminders(from, to)
            projectReminders += dao.reassignProjectReminders(from, to)
            timeEntries += dao.reassignTimeEntries(from, to)
            agendaViews += dao.reassignAgendaViews(from, to)
            chatConversations += dao.reassignChatConversations(from, to)
            chatMessages += dao.reassignChatMessages(from, to)
        }

        // ── Sync state, keyed by the bare owner ─────────────────────────────────
        val outbox = dao.reassignOutbox(mapping.fromOwnerId, mapping.toOwnerId)
        val deadLetter = dao.reassignDeadLetter(mapping.fromOwnerId, mapping.toOwnerId)
        val shadows = dao.reassignShadows(mapping.fromOwnerId, mapping.toOwnerId)
        // A cursor belongs to the server log of its owner. The account's existing
        // cursor and settings remain authoritative when its local data is claimed.
        if (mapping.fromOwnerId != mapping.toOwnerId) {
            database.syncStateDao().deleteForOwner(mapping.fromOwnerId)
        }

        // ── Ownership, last ─────────────────────────────────────────────────────
        // Claim ownerless profiles so the account's export has an owner to scope by.
        val profiles =
            dao.reassignProfiles(mapping.fromOwnerId, mapping.toOwnerId) +
                database.profileDao().claimUnowned(mapping.toOwnerId)
        val counts =
            ReassignCounts(
                tasks = tasks,
                notes = notes,
                projects = projects,
                tags = tags,
                taskReminders = taskReminders,
                projectReminders = projectReminders,
                tagGroups = tagGroups,
                timeEntries = timeEntries,
                agendaViews = agendaViews,
                chatConversations = chatConversations,
                chatMessages = chatMessages,
                profiles = profiles,
                outbox = outbox,
                deadLetter = deadLetter,
                shadows = shadows,
            )
        return counts
    }
}

/**
 * Rows moved per table by one [OwnerScopedReassigner.reassign].
 *
 * Same shape of answer as [EraseCounts] and for the same reason: "there was nothing to
 * move" and "it moved the wrong set" are indistinguishable from the outside.
 *
 * Implements [OwnerOperationCounts] so that the 12 shared counters are declared in
 * one place; the `profiles` counter and [isEmpty] formula are reassign-specific.
 */
data class ReassignCounts(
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
    // ── Reassign-specific ───────────────────────────────────────────────────
    val profiles: Int = 0,
) : OwnerOperationCounts {
    /** Whether anything at all changed hands. */
    override val isEmpty: Boolean
        get() =
            tasks + notes + projects + tags + tagGroups +
                taskReminders + projectReminders + timeEntries + agendaViews +
                chatConversations + chatMessages +
                profiles + outbox + deadLetter + shadows == 0

    override fun toString(): String =
        buildString {
            append("{")
            append("tasks=").append(tasks)
            append(", notes=").append(notes)
            append(", projects=").append(projects)
            append(", tags=").append(tags)
            append(", timeEntries=").append(timeEntries)
            append(", agendaViews=").append(agendaViews)
            append(", profiles=").append(profiles)
            append(", sync=").append(syncTotal)
            append("}")
        }
}

/**
 * What an owner holds, in the two units a person can reason about.
 *
 * Task and note counts only: the other tables are reached through them and counting
 * them separately would put a number on the screen that means nothing to the person
 * reading it.
 */
data class LocalDataSummary(val tasks: Int, val notes: Int) {
    /** Whether there is anything at stake in the choice. */
    val isEmpty: Boolean get() = tasks == 0 && notes == 0

    /** "3 tasks, 1 note" / "1 task" / "nothing yet" — one wording per singular and plural. */
    val describe: String
        get() =
            when {
                isEmpty -> "Nothing yet"
                notes == 0 -> "$tasks ${tasks.plural("task", "tasks")}"
                tasks == 0 -> "$notes ${notes.plural("note", "notes")}"
                else -> "$tasks ${tasks.plural("task", "tasks")} and $notes ${notes.plural("note", "notes")}"
            }
}

/** "1 task" but "3 tasks" — the only place in this feature that guesses a noun's number. */
private fun Int.plural(
    one: String,
    many: String,
): String = if (this == 1) one else many
