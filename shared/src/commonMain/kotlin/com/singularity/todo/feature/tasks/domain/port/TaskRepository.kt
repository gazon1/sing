package com.singularity.todo.feature.tasks.domain.port

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.repository.NamespaceBoundDeletable
import com.singularity.todo.core.repository.SoftDeletable
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tags.domain.model.TagEditActor
import com.singularity.todo.feature.tasks.domain.model.DependencyVerb
import com.singularity.todo.feature.tasks.domain.model.RecurrenceSpec
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskDocument
import com.singularity.todo.feature.tasks.domain.model.TaskFilter
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskSeriesId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.datetime.LocalDate

/**
 * Repository for task persistence and observation.
 *
 * Extends [SoftDeletable]: soft-delete + restore are supported.
 * All observation variants automatically re-subscribe when the active user changes.
 */
interface TaskRepository :
    SoftDeletable<Task, TaskId>,
    NamespaceBoundDeletable<Task, TaskId> {
    // ── GenericUserScopedRepository contract ─────────────────────────────────────

    /** Returns the ambient userId for this repository's scope. */
    suspend fun currentUserId(): UserId

    fun observeAll(): Flow<List<Task>>

    /**
     * The number of completed live tasks of the actively scoped profile — the set
     * the bulk archive moves. The same predicate as the write, as a projection:
     * the caller needs the number, not the rows.
     */
    fun observeArchivableCount(): Flow<Int>

    fun observe(id: TaskId): Flow<Task?>

    suspend fun get(id: TaskId): Task?

    suspend fun create(item: Task): Result<Task>

    // A bulk *fixture* is written through
    // [com.singularity.todo.core.seed.SeedTaskWriter], not through this contract: a
    // seeded row is asserted on by the flow that wrote it and never synced, and a
    // `createAll` here made that the invisible choice of every caller. See ADR
    // 2026-11-24-the-seed-writes-its-rows-without-a-patch.

    /**
     * Writes [item] as a whole row — the row, its links, the series repair around
     * it and the patch that describes it, as one unit of work.
     *
     * ## What it may not do
     *
     * It may not change the **membership** of the row — the series the row
     * belongs to. A membership change is not an edit of a row: it is a change
     * of the series, and the series operations read the series inside the
     * transaction and decide on it as a whole (see [startRecurringSeries],
     * [adoptIntoSeries], [detachFromSeries], [detachRowsFromSeries]). A row
     * that left its series here would leave the rest of the series behind
     * without a decision — a series of one that the database cannot explain.
     *
     * A row that is written with the membership it had is an ordinary edit,
     * and this is the path for it.
     *
     * It may not change the **cross-references** of the row — the tags and the
     * two edge sets. They live in tables of their own, and this write does not
     * carry them: a row that claims other ones would be written without them,
     * and the caller would believe the claim landed. The operations that write
     * them are [setTags] and [setDependencies].
     *
     * A row that carries no cross-references at all carries no claim about
     * them: a caller that read the row through a read that does not load them
     * holds their emptiness, and that emptiness says nothing about the work.
     * The write leaves the cross-references as they are.
     */
    suspend fun update(item: Task): Result<Task>

    /**
     * Reads the task, applies [transform] to what it read and writes the result back —
     * in one transaction.
     *
     * ## Why this exists
     *
     * [update] writes a row the caller already holds. The caller read it *before* the
     * write, so between the read and the write another writer can change the same row,
     * and the write lands with the older snapshot: the other writer's field is gone,
     * and both writes reported success.
     *
     * The read here happens **inside** the transaction that performs the write, so the
     * two cannot be interleaved: the database serialises write transactions, and the
     * second writer's read sees what the first one wrote. That makes this the boundary
     * every writer of a task row shares — the task detail and the project detail, two
     * instances of the same screen, an AI proposal.
     *
     * ## What it writes
     *
     * The same thing [update] writes: the whole row, the outgoing links, the series
     * repair around it, and the sync patch — one unit of work, all of it.
     *
     * ## What it may not do
     *
     * It may not change the **cross-references** of the row — the tags and the
     * two edge sets. They live in tables of their own, and this write does not
     * carry them. The transform sees the row *with* them, so a difference is a
     * change the caller decided — and the operations that write them are
     * [setTags] and [setDependencies].
     *
     * It may not change the **membership** of the row — the series the row
     * belongs to. A membership change is not an edit of a row: it is a change
     * of the series, and the series operations read the series inside the
     * transaction and decide on it as a whole (see [startRecurringSeries],
     * [adoptIntoSeries], [detachFromSeries]). A row that left its series here
     * would leave the rest of the series behind without a decision — a series
     * of one that the database cannot explain.
     *
     * @param id the task to change.
     * @param transform what to change; it sees the task as the database holds it *now*.
     * @return the written task, or a failure. A task that is not there is a failure, not
     *   a silent success: the caller asked to change something that no longer exists.
     */
    suspend fun updateWith(
        id: TaskId,
        transform: (Task) -> Task,
    ): Result<Task>

    suspend fun delete(id: TaskId): Result<Unit>

    /**
     * Applies a task document that arrived from a remote sync event.
     *
     * The document says what it carries: the parts it does not speak about are
     * left alone. A device that sends no `tags` key sends no claim about the
     * tags, and the tags of the task stay what they are here.
     *
     * Does NOT emit [_changes] — caller is responsible for observability.
     * Used exclusively by pull handlers in [com.singularity.todo.core.sync.SyncBootstrapper].
     */
    suspend fun upsert(document: TaskDocument): Task

    // ── Domain-specific ─────────────────────────────────────────────────────────

    /**
     * Hard-deletes every task the active profile owns — archived and trashed
     * tasks included — and reports how many rows went.
     *
     * ## Why this exists
     *
     * A sweep that enumerates [observeAll] cannot empty a profile: `observeAll`
     * reports the live tasks only, so every archived task survives the sweep and
     * turns up in the next run's trash — the previous run's state, seen by the
     * next one. This is the one operation that reaches the rows no live read
     * sees.
     *
     * The rows are gone for good rather than archived: the archive is how a
     * *finished* task is kept, and it is exactly what makes a wiped profile
     * still show rows.
     *
     * ## What it does not do
     *
     * It touches nothing outside the active profile: the scope is the current
     * profile's scoped user id, which is what every row of that profile
     * carries. The profile and the session are left alone.
     *
     * @return the number of rows removed.
     */
    suspend fun deleteAllForCurrentProfile(): Result<Int>

    /**
     * Hard-deletes every task owned by [userId], archived ones included.
     *
     * The current-profile variant delegates to this with the ambient identity.
     */
    suspend fun deleteAllForUser(userId: UserId): Result<Int>

    suspend fun softDelete(id: TaskId): Result<Unit>

    /**
     * Completes the task, stamping it with the repository's own clock.
     *
     * ## The refusal
     *
     * A task whose prerequisite is still open is not completed: the write is
     * refused and the answer says so. The refusal is not a check that runs
     * before the write — it *is* the write, a statement that completes the task
     * only while nothing stands in the way. A check-then-write would have a
     * window between the two, and the window is where another device reopens
     * the prerequisite.
     *
     * @param id the task to complete.
     * @param force complete even while a prerequisite is open. The caller passes
     *   `true` only after the user has confirmed.
     * @return `true` when the task was completed, `false` when the completion
     *   was refused because a prerequisite is still open.
     */
    suspend fun complete(
        id: TaskId,
        force: Boolean = false,
    ): Result<Boolean>

    /**
     * Takes a completed task back into work.
     *
     * Never gated: a task that was closed can always be opened again, and the
     * direction of the change is the user's business, not the dependency
     * graph's.
     */
    suspend fun reopen(id: TaskId): Result<Unit>

    /**
     * Closes one occurrence of a recurring task, without moving it forward.
     *
     * A recurring task is not closed in place: closing one occurrence stamps
     * the completion, and moving the row to its next due date is a second
     * write. This is the first of the two, and it is the same guarded
     * statement the ordinary close uses — the write refuses while a
     * prerequisite is open, so a roll-forward cannot land on a task whose
     * prerequisite has just come back.
     *
     * @param id the task whose occurrence is closed.
     * @param completedAt when the occurrence was completed.
     * @param updatedAt the timestamp of the write.
     * @param force close even while a prerequisite is open. The caller passes
     *   `true` only after the user has confirmed.
     * @return `true` when the occurrence was closed, `false` when the write
     *   refused it because a prerequisite is still open.
     */
    suspend fun completeOccurrence(
        id: TaskId,
        completedAt: Long,
        updatedAt: Long,
        force: Boolean = false,
    ): Result<Boolean>

    /**
     * Moves a task to its next due date, leaving everything else alone.
     *
     * The second half of a roll-forward, and deliberately narrow: a full-row
     * update would carry the completion back over the guard that has just
     * refused it.
     */
    suspend fun moveDueDate(
        id: TaskId,
        nextDue: LocalDate,
        updatedAt: Long,
    ): Result<Unit>

    /**
     * The ids among [taskIds] that have an open blocking prerequisite.
     *
     * A targeted read — the edges of the given tasks only, not the whole task
     * list.
     */
    suspend fun blockedTaskIds(taskIds: Collection<TaskId>): Set<TaskId>

    /**
     * The still-open prerequisites of [taskId] — the tasks that stand in the way
     * of closing it, with the titles the confirmation names them by.
     *
     * A targeted read, and the one the task-detail guard asks. Reading every task
     * of the profile to answer "what blocks this one" costs the profile: on a 50k
     * dataset the detail screen loaded the whole list, its tags and its edges to
     * name at most a few prerequisites.
     *
     * @param taskId the task whose prerequisites are asked about.
     * @return the open prerequisites; empty when nothing is in the way.
     */
    suspend fun openBlockersOf(taskId: TaskId): List<Task>

    suspend fun togglePinned(id: TaskId): Result<Unit>

    suspend fun setTags(
        taskId: TaskId,
        tagIds: List<TagId>,
        actor: TagEditActor = TagEditActor.User,
    ): Result<Unit>

    /**
     * Adds [tagIds] to the task's tag set — in one transaction.
     *
     * ## Why this exists
     *
     * A delta reads the set and writes the result of that read. Reading it *outside* the
     * write transaction is what loses an edit: the set is read, another writer changes
     * it, and the delta writes the set it read — the other writer's tags are gone, and
     * both writes reported success.
     *
     * Here the set is read inside the transaction that writes it, so the delta is
     * computed from the set the database holds at the moment of the write. The write is
     * therefore ordered against [setTags] and against the other delta, whichever way
     * round they happen.
     *
     * @param actor who is changing the tags. It decides the suppression bookkeeping:
     *   a [TagEditActor.User] addition clears the suppression of the tag it adds, and
     *   an [TagEditActor.AiProposal] addition never adds a tag the user took off.
     */
    suspend fun addTags(
        taskId: TaskId,
        tagIds: Collection<TagId>,
        actor: TagEditActor = TagEditActor.User,
    ): Result<Unit>

    /**
     * Removes [tagIds] from the task's tag set — in one transaction.
     *
     * The same boundary as [addTags], and the same reason: the set is read inside the
     * transaction that writes it.
     *
     * @param actor who is changing the tags. A [TagEditActor.User] removal records the
     *   tag as suppressed, so an AI proposal does not put it straight back.
     * @return whether the tag set changed. A removal of a tag the task does not carry
     *   changes nothing, and the caller that offers an undo needs to know that.
     */
    suspend fun removeTags(
        taskId: TaskId,
        tagIds: Collection<TagId>,
        actor: TagEditActor = TagEditActor.User,
    ): Result<Boolean>

    fun getTagIds(taskId: TaskId): Flow<List<TagId>>

    /**
     * Replaces the full dependency set for [taskId] using [DependencyVerb.BLOCKS].
     * Uses a diff-and-apply strategy: clears all existing BLOCKS refs, inserts the new set.
     *
     * For typed dependencies use [setDependency].
     */
    suspend fun setDependencies(
        taskId: TaskId,
        deps: Set<TaskId>,
    ): Result<Unit>

    /**
     * Adds or removes a single typed dependency edge.
     *
     * @param from The owner task (the one holding the edge).
     * @param to The dependency target.
     * @param verb The semantic relationship from [from] to [to].
     * @param enabled `true` to insert the edge, `false` to remove it.
     */
    suspend fun setDependency(
        from: TaskId,
        to: TaskId,
        verb: DependencyVerb,
        enabled: Boolean,
    ): Result<Unit>

    /**
     * Replaces the full dependency set for [taskId] with [relations] (target → verb)
     * in a single transaction: one validation of the resulting blocking set, one
     * enqueue. A verb change for an existing target is one upsert, not a
     * delete-then-add.
     */
    suspend fun setDependencyRelations(
        taskId: TaskId,
        relations: Map<TaskId, DependencyVerb>,
    ): Result<Unit>

    suspend fun exists(id: TaskId): Boolean

    // ── Series ─────────────────────────────────────────────────────────────────

    /**
     * Creates every row of a series in one transaction.
     *
     * One transaction is the point: a series that landed halfway would be a set of
     * rows that share an id but describe different work, and no reader could tell.
     * A failure therefore leaves nothing behind.
     */
    suspend fun createSeries(tasks: List<Task>): Result<List<Task>>

    /**
     * Writes every row of a series in one transaction, with the same
     * read-before-write guard the single-row [update] has.
     *
     * The batch is given the tags of the whole batch, and it writes them: the
     * tags are a shared field of a series, and a merge is exactly the write
     * that changes them. A caller that read its rows through [get] — which does
     * not load the tags — holds no tags at all, and writing that emptiness
     * would take the tags off the rows. A caller that changes a series reads
     * it through [getSeries], which does load them.
     */
    suspend fun updateAll(tasks: List<Task>): Result<List<Task>>

    /**
     * Writes the task [taskId] — and, when the row belongs to a series and the
     * caller says so, every member of that series — in one transaction.
     *
     * ## Why this exists
     *
     * "Is this task part of a series?" is a question about the row, and the row
     * changes under the screen's feet: a detach that lands between the read and
     * the write turns the answer from "yes" into "no". A caller that decided on
     * the snapshot it holds writes the series the task has already left — the edit
     * reaches the members that remain, and the task the user was editing is not
     * changed at all. A write that reports success and changed something else.
     *
     * Here the row is read inside the transaction that writes it, so the series
     * the write touches is the series the row belongs to at the moment of the
     * write.
     *
     * ## What the caller decides
     *
     * The repository owns the transaction; the caller owns the rule. [decide] is
     * that rule: it sees the row and the members as the database holds them now,
     * and returns the rows to write — the row alone when the write is about this
     * occurrence, every member when the write is about the work.
     *
     * The rule is bound by what it may look at and by what it may answer:
     *
     * * it decides on the row and the members it was handed, and on nothing
     *   else — a decision made on a copy the caller read earlier is a decision
     *   about rows that may have changed;
     * * it does no I/O — a read inside the decision is a read outside the
     *   transaction, and the write it decides on may already be stale;
     * * it answers with rows to write, and the answer has to include the row
     *   the caller addressed. An answer that leaves it out is a write that
     *   reports success and changed something else — the addressed task is
     *   still there, unchanged, and the caller is told it was changed;
     * * it does not change the series the addressed row belongs to. The
     *   membership of a series is the repository's to decide: it is read inside
     *   the transaction, and a row leaves its series through [detachFromSeries]
     *   and joins one through [adoptIntoSeries]. A decision that changes it
     *   would write a row that no longer holds the series it was read with.
     *
     * A decision that breaks the rules the repository can check is refused: the
     * write fails and the transaction rolls back, rather than the repository
     * writing a set of rows nobody asked for.
     *
     * The one rule the repository **cannot** check is the rule that does no I/O:
     * the decision is the caller's own code, called inside the transaction, and
     * what it does with the database is not visible from here. That part is the
     * caller's to keep — a decision that reads is a decision made outside the
     * transaction, and the write it decides on may already be stale.
     *
     * [then] is what the caller adds to the write, and it runs in the same
     * transaction with the written rows in hand. The re-plan of a recurring series
     * belongs there: a re-plan outside the transaction plans from a snapshot
     * another writer has already replaced, and writes the occurrences of a rule
     * the series no longer carries.
     *
     * ## What the callback may do
     *
     * The callback runs **inside** the transaction, so it holds the write lock
     * and it shares the transaction's fate. That makes it the right place for
     * the work that has to land with the write, and it makes the following
     * limits part of its contract:
     *
     * * the work it does is **bounded database work** — the rows it reads and
     *   writes through the repository. A callback that scans, sorts or computes
     *   for a long time holds the write lock while it does, and every other
     *   writer waits for it;
     * * it does **no network I/O**. A call that leaves the device cannot be
     *   rolled back with the transaction: the row it wrote is rolled back and
     *   the request it sent is not, so the two halves disagree for good;
     * * it starts **no detached coroutines**. A coroutine that outlives the
     *   callback is not in the transaction: its writes commit on their own, and
     *   the rollback that follows a failure here does not reach them. The
     *   callback's own coroutine is the one that may write;
     * * a **nested repository operation** is part of the same write — it joins
     *   the transaction, and a failure in it takes the whole write with it.
     *   That is what the re-plan relies on: the occurrences of the new rule
     *   land with the rule, or neither lands.
     *
     * A callback that breaks these limits does not fail loudly. It holds the
     * write lock for longer than the caller expects, it writes rows outside the
     * transaction, or it leaves the series saying one thing and its dates
     * saying another — which is why the limits are stated here rather than left
     * to the callback's author.
     *
     * ## Which row the write realigns the series to
     *
     * The rows of a series have to say the same thing about the work, so a write
     * has to name the row that says it — the work source — and align the batch to
     * it. The repository names it, not the decision: the decision may answer with
     * a subset of the series, and a subset cannot say which row the work is. The
     * rule is
     * [com.singularity.todo.feature.tasks.domain.logic.TaskSeriesShape.workSourceOf],
     * and it is two-sided:
     *
     * * a row whose shared fields changed in this write is the row that says what
     *   the work is now — the write realigns the rest of the series to it;
     * * a write that changed no shared field — an occurrence-only edit, whose
     *   timestamp moved but whose title did not — leaves the work as it was, so
     *   the source is the row that said it before the write. A row that was only
     *   touched in its occurrence must not become the work's source because the
     *   edit made it the newest row of the series.
     *
     * A write that realigned the series to the row of an occurrence-only edit
     * would overwrite the canonical work with a stale one: the series would say
     * what the edited row said, and the edit was about a date.
     *
     * @param taskId the row the caller means.
     * @param decide the rule: the rows to write.
     * @param then what the caller adds to the write, in the same transaction.
     * @return the written rows, or a failure. A task that is not there is a
     *   failure, not a silent success: the caller asked to change something that
     *   no longer exists.
     */
    suspend fun updateTaskOrSeries(
        taskId: TaskId,
        then: suspend (List<Task>) -> Unit,
        decide: (task: Task, members: List<Task>) -> List<Task>,
    ): Result<List<Task>>

    /**
     * Puts a legacy repeating row into a series — in one transaction.
     *
     * ## Why this exists
     *
     * A legacy repeating row is a row that carries a rule and no series id: the shape
     * the old one-row model left behind. Adopting it is two writes — the row gains
     * the series id, and the window of the rule is materialised beside it — and the
     * second write is a read of the series followed by a write of whole rows.
     *
     * Done outside one transaction, the two writes can come apart: the adoption
     * commits, the materialisation fails, and the row is left carrying a series id
     * with no occurrence in it. Such a row is not a repair candidate any more (the
     * candidate query asks for rows with a rule and *no* series id), so nothing
     * picks it up again: the repair is over and the work has no window.
     *
     * ## What it does
     *
     * The row is read inside the transaction that writes it, so the adoption is made
     * on the row as the database holds it *now* — a row another writer has changed
     * in the meantime is adopted as it is, not as the caller last saw it. The row
     * gains the series id, the patch that describes it is enqueued in the same
     * transaction, and [then] runs in that same transaction.
     *
     * [then] is the rest of the change — the materialisation of the window — and it
     * runs here so that it cannot come apart from the adoption. It is **required**,
     * not defaulted: an adoption without the window is the failure this operation
     * exists to remove.
     *
     * The callback runs inside the transaction, so it carries the same limits as
     * the one of [updateTaskOrSeries]: bounded database work, no network I/O, no
     * detached coroutines, and nested repository operations that join this
     * transaction rather than starting one of their own.
     *
     * A row that already carries a series id is another writer's work: it is
     * returned as it is, and [then] does not run — the row is not adopted twice.
     *
     * @param taskId the row to adopt.
     * @param seriesId the series the row joins.
     * @param then the rest of the change, in the same transaction, with the adopted
     *   row in hand. It runs only when the row was adopted.
     * @return the row as it stands after the adoption, or a failure.
     */
    suspend fun adoptIntoSeries(
        taskId: TaskId,
        seriesId: TaskSeriesId,
        then: suspend (Task) -> Unit,
    ): Result<Task>

    /**
     * Turns a row that stands alone into the first member of a new recurring
     * series — in one transaction.
     *
     * ## Why this is an operation of its own
     *
     * [updateWith] refuses to change the membership of the row it writes: a
     * membership change is a change of the series, and the series operations
     * read the series inside the transaction and decide on it as a whole. The
     * start of a recurring series is such a change — the row gains a series id
     * and the rule the series repeats by — so it is a statement of its own.
     *
     * ## Where the row is read
     *
     * The row is read inside the transaction that writes it, so the start is
     * made on the row as the database holds it *now*. A row another writer has
     * changed in the meantime starts as it is, not as the caller last saw it.
     *
     * A row that already carries a series id is another writer's series: it is
     * refused, and the refusal is the write — two series around one row are
     * two stories about one piece of work.
     *
     * @param taskId the row that becomes the first member.
     * @param seriesId the series the row joins.
     * @param rule the rule the series repeats by.
     * @return the row as it stands after the start, or a failure.
     */
    suspend fun startRecurringSeries(
        taskId: TaskId,
        seriesId: TaskSeriesId,
        rule: RecurrenceSpec,
    ): Result<Task>

    /**
     * Takes one occurrence out of its series — in one transaction.
     *
     * ## Why this exists
     *
     * The detach reads the row and the members of its series, decides what the rows
     * become, and writes them. Read outside the write transaction, the members are
     * the members as they were: another writer adds an occurrence, and the detach
     * writes back the series it read — the new occurrence is gone, and both writes
     * reported success.
     *
     * Here the row and the members are read inside the transaction that writes
     * them, so the decision is made on the series as it stands at the moment of the
     * write.
     *
     * ## What the caller decides
     *
     * The repository owns the transaction; the caller owns the rule. [decide] is
     * that rule: it sees the row and the members as the database holds them now,
     * and returns the rows to write — the row that leaves, and the member that
     * stands alone when the series ends with it.
     *
     * The answer is bound, and the bound is checked before a row is written:
     *
     * * every row in the answer is the addressed row or a member of its series,
     *   and no row is written twice;
     * * a row that stands alone already has nothing to leave, so the answer
     *   for it is empty — the no-op stays a no-op;
     * * a row that is in a series is in the answer, and every row the answer
     *   writes leaves the series. A row that keeps the series id is not a
     *   detach — it is an edit smuggled into an operation whose name says the
     *   membership changes;
     * * every row the answer writes keeps what it said about the work — the
     *   title, the project, the tags. A detach changes where a row belongs, not
     *   what the work is. The repeat rule goes with the series id and nothing
     *   else does: a rule on a row that stands alone promises a repeat nothing
     *   materialises.
     *
     * A decision that breaks these rules is refused: the write fails and the
     * transaction rolls back, rather than the repository writing rows nobody
     * asked about.
     *
     * @param taskId the occurrence to detach.
     * @param decide the rule: what the rows become.
     * @return the detached row, or a failure. A row that stands alone already is
     *   returned as it is: it has nothing to leave.
     */
    suspend fun detachFromSeries(
        taskId: TaskId,
        decide: (task: Task, members: List<Task>) -> List<Task>,
    ): Result<Task>

    /**
     * Takes the rows that leave a series out of it — in one transaction.
     *
     * ## Why this exists
     *
     * The materialisation lets rows go: the row that falls out of the window
     * and the row the ceiling rotates out leave the series and keep the work.
     * That is a membership change, so the generic [update] refuses it — and
     * the materialisation needs a path of its own, the way the start of a
     * series has one ([startRecurringSeries]).
     *
     * ## What the caller decides
     *
     * The caller names the rows that leave; the repository decides what they
     * become. The rows are read inside the transaction that writes them, and
     * the write is derived from the row the database holds — the caller cannot
     * smuggle a change of the work into a detach: the title, the project, the
     * tags and the occurrence stay what the database holds, and only the
     * membership and the repeat rule go.
     *
     * A row that is not in the series, or a row that is not there, is refused:
     * the refusal is the write, and the series keeps the rows it had.
     *
     * @param seriesId the series the rows leave.
     * @param rowIds the rows that leave it.
     * @return the rows as they stand after the detach, or a failure.
     */
    suspend fun detachRowsFromSeries(
        seriesId: TaskSeriesId,
        rowIds: List<TaskId>,
    ): Result<List<Task>>

    /**
     * Archives every member of [seriesId] — in one transaction.
     *
     * The member set is read inside the write, so the set that is archived is the
     * set the database holds at that moment: a member another writer added is
     * archived with the rest, and a member whose own write is refused fails the
     * whole archive rather than being dropped from the answer. The archive reports
     * success only when no live member is left behind.
     *
     * A series that has no members is refused: an archive that succeeded for it
     * would tell the undo to restore nothing while the screen said it went away.
     *
     * @param seriesId the series to archive.
     * @return the ids that were archived, so the undo can restore exactly them.
     */
    suspend fun archiveSeries(seriesId: TaskSeriesId): Result<List<TaskId>>

    /**
     * Makes two series one series — in one transaction.
     *
     * ## Why this exists
     *
     * A merge reads two series, decides what the joined rows become, and writes
     * them all. Read outside the write transaction, the two reads are two snapshots:
     * another writer changes one of the series in between, and the merge writes back
     * the series it read — the other writer's change is gone, and both writes
     * reported success.
     *
     * Here both series are read inside the transaction that writes them.
     *
     * ## What the caller decides
     *
     * The repository owns the transaction; the caller owns the rule. [decide] is
     * that rule: it sees the members of both series as the database holds them now,
     * and returns the rows of the merged series. It refuses by throwing — a merge
     * that may not happen takes the whole write with it, and leaves nothing behind.
     *
     * The answer is bound, and the bound is checked before a row is written:
     *
     * * the rows in the answer are the rows of the two series, each of them
     *   once. A row that is missing is a row that a merge reporting success
     *   dropped; a row that is there twice is a write of a row the merge does
     *   not own;
     * * every row in the answer belongs to the destination series — the series
     *   that keeps its identity. A row that keeps the other id is a row that
     *   stayed behind in a series that is supposed to be gone;
     * * the rows keep what belongs to the occurrence — the date, the time, the
     *   completion state;
     * * the work of the destination is the work that is kept, and it is *one*
     *   work: **every** row in the answer carries the shared fields of the
     *   destination's source row, the one
     *   [com.singularity.todo.feature.tasks.domain.logic.TaskSeriesShape.sourceOf]
     *   names. The rows that join take them, and so do the destination's own
     *   rows — a merge aligns the batch it returns rather than writing back a
     *   destination that disagreed with itself, because the write path realigns
     *   to that same row anyway. A merge that renames the work under the person
     *   who chose to keep it is not a merge — it is an edit smuggled into an
     *   operation whose name says the membership changes.
     *
     * A destination whose members disagree about their **repeat rule** is not
     * resolved that way: recurrence agreement is a precondition of a series, not
     * a divergence a merge may repair, so
     * [com.singularity.todo.feature.tasks.domain.logic.TaskSeriesKinds] refuses
     * the merge before this bound is reached.
     *
     * A decision that breaks these rules is refused: the write fails and the
     * transaction rolls back, rather than the repository writing a set of rows
     * that is not the merged series.
     *
     * @param seriesId the series that keeps its identity.
     * @param otherSeriesId the series that joins it.
     * @param decide the rule: the rows of the merged series, or a refusal.
     * @return the members of the merged series, or a failure.
     */
    suspend fun mergeSeries(
        seriesId: TaskSeriesId,
        otherSeriesId: TaskSeriesId,
        decide: (members: List<Task>, others: List<Task>) -> List<Task>,
    ): Result<List<Task>>

    /** Observes the rows of [seriesId] for the currently active user, in date order. */
    fun observeSeries(seriesId: TaskSeriesId): Flow<List<Task>>

    /** The rows of [seriesId] as of now — the one-shot form of [observeSeries]. */
    suspend fun getSeries(seriesId: TaskSeriesId): List<Task> = observeSeries(seriesId).first()

    /**
     * The members of [seriesId] as the database holds them right now.
     *
     * A plain read, not a flow. [getSeries] collects a flow, and a flow belongs to
     * no transaction — it cannot be made inside a write transaction. This one can,
     * and the implementation that has a transactional read makes it there: the plan
     * a recurring series is re-planned from is made from the members as they stand
     * at the moment of the write, not from a snapshot another writer has already
     * replaced.
     *
     * The default reads through [getSeries]; an implementation that can read inside
     * a transaction overrides it.
     */
    suspend fun seriesMembers(seriesId: TaskSeriesId): List<Task> = getSeries(seriesId)

    /**
     * The active profile's rows that carry a repeat rule and belong to no series —
     * the legacy repeating tasks the launch repair adopts into series.
     *
     * A one-shot read scoped to the current profile: the repair runs at launch and
     * needs the candidates once. Reading every active task and filtering in memory
     * would pull the whole profile in to find the handful that repeat.
     */
    suspend fun legacyRecurringTasks(): List<Task>

    // ── User-scoped observers ──────────────────────────────────────────────────

    /**
     * Observes tasks matching [filter] for the currently active user.
     * Re-subscribes automatically when the user changes.
     */
    fun observeByFilter(filter: TaskFilter): Flow<List<Task>>

    /**
     * Returns tasks scheduled for exactly [date], ordered by pin status then due time.
     * Re-subscribes automatically when the user changes.
     */
    fun observeByDate(date: LocalDate): Flow<List<Task>>

    /**
     * Returns direct child tasks of the given [parentId].
     * Re-subscribes automatically when the user changes.
     */
    fun observeSubtasks(parentId: TaskId): Flow<List<Task>>

    /**
     * Rewrites the subtask order for [parentId] to [orderedIds], in one
     * transaction. The list must be the full current visible direct-child
     * subtask set for [parentId]; stale or incomplete lists are rejected.
     */
    suspend fun reorderSubtasks(
        parentId: TaskId,
        orderedIds: List<TaskId>,
    ): Result<Unit>
}
