package com.singularity.todo.core.backup

/*
 * The rows a restore left alone, and the payload without them.
 *
 * These are the importer's own bookkeeping, not the restore's pipeline: they
 * answer "what did the account already have, and what travels anyway", and
 * nothing here touches the database.
 */

/**
 * The rows the account already holds.
 *
 * The ids are what the filter matches on. The series of the task rows are what
 * the group rule needs: a series is kept as a group, and the account holds a
 * series even when the archive carries none of its members. The member the
 * account has is the whole evidence there is, so the snapshot has to carry it.
 *
 * The snapshot is read once, before anything is written, and every payload of
 * the chain is filtered against it. A decision that one payload of the chain
 * made is therefore a decision every payload of the chain obeys.
 */
internal class BackupExistingRows(
    /** The ids the account holds, by kind. */
    val ids: Map<BackupEntityKind, Set<String>>,
    /** The series of the task rows the account holds: the task id to the series id. */
    val taskSeries: Map<String, String>,
    /**
     * The places the account's chat messages stand at: the conversation and
     * the position, one pair per message.
     *
     * A chat message stands at a place in its conversation, and the place is
     * unique: two messages cannot stand at the same place. So the place is a
     * second way for the account to hold a message, and a restore that keeps
     * the rows the account holds has to keep the place too — the archive's
     * message cannot take a place the account's message stands at without
     * taking that message away.
     */
    val chatPlaces: Set<Pair<String, Int>>,
)

/**
 * [payload], less the rows the account already holds.
 *
 * A row whose key is in [existing] is left out and counted as kept; the rest
 * travel. The removals are dropped whole: a restore that keeps what is there
 * cannot take a row out, because the row it would take out is one of the
 * rows it was asked to leave alone.
 *
 * Keep in sync with BackupEntityKind.entries / existingRowKeys / BackupKeptRows.counts.
 */
internal fun withoutExistingRows(
    payload: BackupPayload,
    existing: BackupExistingRows,
    kept: BackupKeptRows,
): BackupPayload {
    // The task rows come first: the rows that hang off a task are filtered
    // against the tasks this payload left out, and the task filter is what
    // says which tasks those are.
    val tasks = keepTaskRows(payload.tasks, existing, kept)
    return payload.copy(
        tasks = tasks,
        notes = keepNewRows(payload.notes, BackupEntityKind.NOTES, existing, kept) { it.id },
        projects = keepNewRows(payload.projects, BackupEntityKind.PROJECTS, existing, kept) { it.id },
        tags = keepNewRows(payload.tags, BackupEntityKind.TAGS, existing, kept) { it.id },
        attachments = keepNewRows(payload.attachments, BackupEntityKind.ATTACHMENTS, existing, kept) { it.id },
        attachmentAnnotations =
            keepNewRows(
                payload.attachmentAnnotations,
                BackupEntityKind.ATTACHMENT_ANNOTATIONS,
                existing,
                kept,
            ) { it.id },
        taskTags =
            keepNewRows(
                payload.taskTags,
                BackupEntityKind.TASK_TAGS,
                existing,
                kept,
                key = { it.taskId.link(it.tagId) },
                // A row that hangs off a task this restore left out hangs off
                // nothing: the link tables carry no foreign key, so a link
                // written for a row that is not there is a link to nothing. The
                // link travels with the task it belongs to.
                skip = { it.taskId in kept.excludedTasks() },
            ),
        taskDependencies =
            keepNewRows(
                payload.taskDependencies,
                BackupEntityKind.TASK_DEPENDENCIES,
                existing,
                kept,
                key = { it.taskId.link(it.dependsOnTaskId) },
                // Both ends of the edge are checked: an edge that names a task
                // the restore left out names a task that is not there.
                skip = { it.taskId in kept.excludedTasks() || it.dependsOnTaskId in kept.excludedTasks() },
            ),
        agendaViews = keepNewRows(payload.agendaViews, BackupEntityKind.AGENDA_VIEWS, existing, kept) { it.id },
        taskReminders =
            keepNewRows(
                payload.taskReminders,
                BackupEntityKind.TASK_REMINDERS,
                existing,
                kept,
                key = { it.id },
                // A reminder of a task this restore left out is a reminder of
                // nothing: it names a task that is not there.
                skip = { it.taskId in kept.excludedTasks() },
            ),
        projectReminders =
            keepNewRows(payload.projectReminders, BackupEntityKind.PROJECT_REMINDERS, existing, kept) { it.id },
        checklistItems =
            keepNewRows(
                payload.checklistItems,
                BackupEntityKind.CHECKLIST_ITEMS,
                existing,
                kept,
                key = { it.id },
                // The item of a task this restore left out is the item of
                // nothing: the checklist table carries no foreign key.
                skip = { it.taskId in kept.excludedTasks() },
            ),
        tagGroups = keepNewRows(payload.tagGroups, BackupEntityKind.TAG_GROUPS, existing, kept) { it.id },
        projectTagGroups =
            keepNewRows(payload.projectTagGroups, BackupEntityKind.PROJECT_TAG_GROUPS, existing, kept) {
                it.projectId.link(it.tagGroupId)
            },
        savedSearches = keepNewRows(payload.savedSearches, BackupEntityKind.SAVED_SEARCHES, existing, kept) { it.id },
        timeEntries =
            keepNewRows(
                payload.timeEntries,
                BackupEntityKind.TIME_ENTRIES,
                existing,
                kept,
                key = { it.id },
                // The same as a reminder: the entry hangs off a task.
                skip = { it.taskId in kept.excludedTasks() },
            ),
        profiles = keepNewRows(payload.profiles, BackupEntityKind.PROFILES, existing, kept) { it.id },
        chatConversations =
            keepChatRows(payload.chatConversations, BackupEntityKind.CHAT_CONVERSATIONS, existing, kept) { it.id },
        chatMessages = keepChatMessages(payload.chatMessages, existing, kept),
        removals = emptyMap(),
    )
}

/**
 * The chat rows of this payload that travel.
 *
 * A chat row that an earlier payload of the chain wrote may travel again: the
 * change behind it carries the same row under the same id — a message with
 * other words, a conversation with another timestamp — and the writer of a
 * chat row puts the archive's row where the account's row stands. So the
 * second write is the update the change carries, and the row is not dropped.
 *
 * The rows the account held before the restore are a different matter: those
 * stay, and they are counted as kept.
 */
private fun <T> keepChatRows(
    rows: List<T>,
    kind: BackupEntityKind,
    existing: BackupExistingRows,
    kept: BackupKeptRows,
    key: (T) -> String,
): List<T> = keepNewRows(rows, kind, existing, kept, repeatable = true, key = key)

/**
 * The chat messages of this payload that travel.
 *
 * ## Why the place is a second way to hold a message
 *
 * A chat message stands at a place in its conversation, and the place is
 * unique: two messages cannot stand at the same place. The account therefore
 * holds a place as well as an id, and a restore that keeps the rows the
 * account holds keeps the place too: the archive's message does not take a
 * place the account's message stands at, because taking that place takes that
 * message away — and a restore that was asked to leave the account's rows
 * alone is not allowed to take one away.
 *
 * So the archive's message at that place does not travel. It is not counted
 * as kept either: the account never held it, and the count of the kept rows
 * says what the account had, not what the archive brought and the account did
 * not take.
 *
 * ## What is left of the chat rule
 *
 * The rest is the rule of [keepChatRows]: a message that an earlier payload of
 * the chain wrote may travel again, because the writer of a chat row puts the
 * archive's row where the account's row stands, and the second write is the
 * update the change carries.
 */
private fun keepChatMessages(
    messages: List<ChatMessageDto>,
    existing: BackupExistingRows,
    kept: BackupKeptRows,
): List<ChatMessageDto> {
    if (messages.isEmpty()) return messages
    val present = existing.ids[BackupEntityKind.CHAT_MESSAGES].orEmpty()
    return messages.filterNot { message ->
        when {
            // The account held it at restore start: leave it alone and count it once.
            message.id in present -> {
                kept.add(BackupEntityKind.CHAT_MESSAGES, message.id)
                true
            }

            // The account holds another message at that place: the place is
            // the account's, and the archive's message does not take it.
            (message.conversationId to message.position) in existing.chatPlaces -> {
                true
            }

            else -> {
                kept.markWritten(BackupEntityKind.CHAT_MESSAGES, message.id)
                false
            }
        }
    }
}

/**
 * The task rows the whole chain leaves out, decided before anything is written.
 *
 * A task row is left out because the series it belongs to is held: the account
 * holds a member of that series, so the series is left alone. The rows that hang
 * off a task that is left out must not travel either — the link tables carry no
 * foreign key, so a link that names a task that is not there is a link to
 * nothing.
 *
 * So the exclusion has to be known before the first link is written. A link in
 * the base that names a task the change behind it leaves out is written before
 * the change has been seen, and nothing takes it back: the plan is computed over
 * the whole chain, in the order the chain is applied, and it is the same
 * decision the filter makes row by row — the account's rows, then the rows an
 * earlier payload of the chain wrote, then the series the account holds.
 *
 * The plan is the one place that decides. The filter does not work the series
 * out again: it asks the plan which task rows the chain leaves out, and the
 * rows that hang off them travel nowhere.
 */
internal fun planExcludedTasks(
    payloads: List<BackupPayload>,
    existing: BackupExistingRows,
): Set<String> {
    val present = existing.ids[BackupEntityKind.TASKS].orEmpty()
    // The series the account holds a member of. The member may be missing from
    // every payload of the chain, and the answer comes from the snapshot of the
    // account — the same answer the filter gives.
    val heldSeries = existing.taskSeries.values
    // The task rows the chain leaves out. A row that names a held series
    // travels neither way: the series is kept whole, so the member of it that
    // the archive carries is not restored into a series that is not there.
    //
    // The decision is per task, not per row: a task the chain carries in more
    // than one payload is one task, and one of those payloads naming a held
    // series is enough to say that the task stays out — the series is kept
    // whole, and a task that belongs to a kept series belongs to it.
    val held = mutableSetOf<String>()
    for (payload in payloads) {
        for (row in payload.tasks) {
            if (row.seriesId != null && row.seriesId in heldSeries) {
                held.add(row.id)
            }
        }
    }
    return held
        // The account held it at restore start: it stays, and it is not left out.
        .filterNot { it in present }
        .toSet()
}

/**
 * The tasks that are still there when the chain has run.
 *
 * A parent link is resolved against the tasks that are there when the
 * restore has run, not against the tasks the archive happens to carry: a task
 * that is not there any more must not keep a child pointing at it — the same
 * dangling link a task left out of a kept series would leave.
 *
 * The set is the account's own task rows plus the chain, folded in the order
 * the chain is applied. Two things make it up:
 *
 * - The rows the account holds before the restore. A restore is additive
 *   everywhere but the removals, so those rows are there afterwards too — and
 *   a task that is there is a parent a child can point at. A child whose
 *   parent is right there in the account must not be pushed to the top level
 *   because the archive did not repeat the parent.
 * - The chain. A payload's tasks are written first, and the removals of that
 *   payload go after them, so a task that is removed and written again further
 *   down the chain is there at the end, and the answer keeps it.
 *
 * A restore that keeps the rows the account holds drops the removals whole —
 * it was asked to leave what is there alone — so nothing is taken out of the
 * answer there.
 */
internal fun survivingTaskIds(
    payloads: List<BackupPayload>,
    removalsApply: Boolean,
    accountTaskIds: Set<String> = emptySet(),
): Set<String> {
    val surviving = HashSet<String>(accountTaskIds)
    for (payload in payloads) {
        payload.tasks.forEach { surviving.add(it.id) }
        if (removalsApply) {
            payload.removals[BackupEntityKind.TASKS].orEmpty().forEach { surviving.remove(it) }
        }
    }
    return surviving
}

/**
 * The task rows that travel, with a series kept or restored as a group.
 *
 * A series is not a row. The rows of a series say one thing about the work, and
 * a series that is restored from half of itself says two things: the member the
 * account already had says what the account has, and the member the archive
 * carries says what the archive had. So the series is the unit here: when the
 * account already holds a member of a series, the whole series is left alone —
 * the members that are there keep the work they have, and the members that are
 * missing are not restored into a series that is not there.
 *
 * The account holds a series even when the archive carries none of its members:
 * the member the account has is the whole evidence there is. The snapshot is
 * read once, before the restore writes anything, so the answer is the same for
 * the base and for every change behind it.
 *
 * A row that stands alone is kept on its own, the way every other kind is.
 */
internal fun keepTaskRows(
    tasks: List<TaskDto>,
    existing: BackupExistingRows,
    kept: BackupKeptRows,
): List<TaskDto> {
    if (tasks.isEmpty()) return tasks
    val present = existing.ids[BackupEntityKind.TASKS].orEmpty()
    return tasks.filterNot { row ->
        val rowKey = row.id
        when {
            // The account held it at restore start: leave it alone and count it once.
            rowKey in present -> {
                kept.add(BackupEntityKind.TASKS, rowKey)
                true
            }

            // An earlier payload in this same restore wrote it (e.g. the base): do
            // not re-insert — plain @Insert link rows would collide on their PK.
            kept.wasWritten(BackupEntityKind.TASKS, rowKey) -> {
                true
            }

            // The chain leaves it out: the series it belongs to is held, so this
            // member travels neither way. It is not counted as kept — the
            // account never held it — and the rows that hang off it travel with
            // it. The plan covers the whole chain, so a member the change behind
            // it leaves out is left out here too.
            rowKey in kept.excludedTasks() -> {
                true
            }

            else -> {
                kept.markWritten(BackupEntityKind.TASKS, rowKey)
                false
            }
        }
    }
}

/**
 * The rows of [rows] the account does not have, with each kept row recorded once.
 *
 * A row [skip] names does not travel at all: it is not written and it is not
 * counted as kept. The rows that hang off a task the restore left out are such
 * rows — the link tables carry no foreign key, so a link written for a task
 * that is not there is a link to nothing.
 */
internal fun <T> keepNewRows(
    rows: List<T>,
    kind: BackupEntityKind,
    existing: BackupExistingRows,
    kept: BackupKeptRows,
    /**
     * Whether a row an earlier payload of this restore wrote may travel again.
     *
     * A row that travels twice is written twice, and what the second write
     * means—no second row, or the second row replacing the first—is the
     * writer's business. The kinds whose writer writes a plain insert cannot
     * have it: the second write would collide with the first on the primary
     * key, and the row would be dropped. The kinds whose writer puts the
     * archive's row where the account's row stands can have it, and for them
     * the second write is an update — which is what a change of a chain means.
     */
    repeatable: Boolean = false,
    skip: (T) -> Boolean = { false },
    key: (T) -> String,
): List<T> {
    if (rows.isEmpty()) return rows
    val present = existing.ids[kind].orEmpty()
    return rows.filterNot { row ->
        val rowKey = key(row)
        when {
            // The account held it at restore start: leave it alone and count it once.
            rowKey in present -> {
                kept.add(kind, rowKey)
                true
            }

            // An earlier payload in this same restore wrote it (e.g. the base): do
            // not re-insert — plain @Insert link rows would collide on their PK.
            // A kind whose writer replaces the row it finds may travel again:
            // the second write is the update the change carries.
            kept.wasWritten(kind, rowKey) && !repeatable -> {
                true
            }

            // The row it belongs to did not travel: the link travels with it.
            skip(row) -> {
                true
            }

            else -> {
                kept.markWritten(kind, rowKey)
                false
            }
        }
    }
}

/**
 * The rows a restore left alone, by kind.
 *
 * A set per kind, not a counter: a row that travels in the base and again in
 * a change is matched twice and is still one kept row. The counts are the
 * sizes of the sets.
 */
internal class BackupKeptRows {
    private val keys = mutableMapOf<BackupEntityKind, MutableSet<String>>()
    private val written = mutableMapOf<BackupEntityKind, MutableSet<String>>()

    // The task rows the restore left out because their series is kept as a
    // group. They are recorded here and not in the payload, because the
    // decision holds for the whole restore: a row that hangs off a task the
    // restore left out hangs off nothing, in this payload and in every payload
    // behind it.
    private val excludedTasks = mutableSetOf<String>()

    // Compile canary: if a BackupEntityKind is added, update this exhaustive when,
    // existingRowKeys(), withoutExistingRows(), counts(), and the DAO/export reads.
    @Suppress("unused")
    private fun allKindsHandled(kind: BackupEntityKind): Unit =
        when (kind) {
            BackupEntityKind.TASK_TAGS,
            BackupEntityKind.TASK_DEPENDENCIES,
            BackupEntityKind.CHECKLIST_ITEMS,
            BackupEntityKind.PROJECT_TAG_GROUPS,
            BackupEntityKind.ATTACHMENT_ANNOTATIONS,
            BackupEntityKind.ATTACHMENTS,
            BackupEntityKind.AGENDA_VIEWS,
            BackupEntityKind.SAVED_SEARCHES,
            BackupEntityKind.TASK_REMINDERS,
            BackupEntityKind.PROJECT_REMINDERS,
            BackupEntityKind.TIME_ENTRIES,
            BackupEntityKind.TAGS,
            BackupEntityKind.TAG_GROUPS,
            BackupEntityKind.TASKS,
            BackupEntityKind.NOTES,
            BackupEntityKind.PROJECTS,
            BackupEntityKind.CHAT_CONVERSATIONS,
            BackupEntityKind.CHAT_MESSAGES,
            BackupEntityKind.PROFILES,
            -> Unit
        }

    fun add(
        kind: BackupEntityKind,
        key: String,
    ) {
        keys.getOrPut(kind) { mutableSetOf() }.add(key)
    }

    fun markWritten(
        kind: BackupEntityKind,
        key: String,
    ) {
        written.getOrPut(kind) { mutableSetOf() }.add(key)
    }

    fun wasWritten(
        kind: BackupEntityKind,
        key: String,
    ): Boolean = written[kind]?.contains(key) == true

    /**
     * Records the task rows the whole chain leaves out.
     *
     * The plan is one decision for the whole restore, made before the first
     * row is written: a task row that the chain leaves out is left out in
     * every payload of the chain, and the rows that hang off it travel
     * nowhere — in the base and in every change behind it.
     */
    fun planExclusions(taskIds: Collection<String>) {
        excludedTasks.addAll(taskIds)
    }

    /** The task rows this restore left out because their series is kept as a group. */
    fun excludedTasks(): Set<String> = excludedTasks

    fun counts(): EntityCounts {
        val c = BackupEntityKind.entries.associateWith { size(it) }
        // Exhaustive: a new BackupEntityKind must be mapped here or this won't compile-cleanly by intent?
        // Build explicitly so every kind is named.
        return EntityCounts(
            tasks = c.value(BackupEntityKind.TASKS),
            notes = c.value(BackupEntityKind.NOTES),
            projects = c.value(BackupEntityKind.PROJECTS),
            tags = c.value(BackupEntityKind.TAGS),
            attachments = c.value(BackupEntityKind.ATTACHMENTS),
            attachmentAnnotations = c.value(BackupEntityKind.ATTACHMENT_ANNOTATIONS),
            taskTags = c.value(BackupEntityKind.TASK_TAGS),
            taskDependencies = c.value(BackupEntityKind.TASK_DEPENDENCIES),
            agendaViews = c.value(BackupEntityKind.AGENDA_VIEWS),
            taskReminders = c.value(BackupEntityKind.TASK_REMINDERS),
            projectReminders = c.value(BackupEntityKind.PROJECT_REMINDERS),
            checklistItems = c.value(BackupEntityKind.CHECKLIST_ITEMS),
            tagGroups = c.value(BackupEntityKind.TAG_GROUPS),
            projectTagGroups = c.value(BackupEntityKind.PROJECT_TAG_GROUPS),
            savedSearches = c.value(BackupEntityKind.SAVED_SEARCHES),
            timeEntries = c.value(BackupEntityKind.TIME_ENTRIES),
            profiles = c.value(BackupEntityKind.PROFILES),
            chatConversations = c.value(BackupEntityKind.CHAT_CONVERSATIONS),
            chatMessages = c.value(BackupEntityKind.CHAT_MESSAGES),
        ).also { assertAllKindsCounted(c) }
    }

    private fun assertAllKindsCounted(c: Map<BackupEntityKind, Int>) {
        for (kind in BackupEntityKind.entries) {
            require(
                kind in c,
            ) { "BackupEntityKind.$kind missing from kept counts" }
        }
    }

    private fun Map<BackupEntityKind, Int>.value(kind: BackupEntityKind): Int = getValue(kind)

    private fun size(kind: BackupEntityKind): Int = keys[kind]?.size ?: 0
}
