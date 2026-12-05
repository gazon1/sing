package com.singularity.todo.feature.tasks.domain.logic

import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskSeriesId
import com.singularity.todo.feature.tasks.domain.model.TaskSharedField

/**
 * The rules a decision about a series may not break.
 *
 * ## Why this exists
 *
 * The repository owns the transaction; the caller owns the rule. The rule
 * answers with the rows to write, and the repository writes them. That split
 * is only safe as long as the answer is *bound* — a rule that answers with
 * rows nobody asked about is a write that reports success and changed
 * something else.
 *
 * The bound rules live here, in one place, because two writers answer these
 * questions: the production repository and the fake the tests run against. A
 * rule checked in one of them and not in the other is a rule the tests do not
 * hold the production code to.
 *
 * The rules are deliberately *structural*: they say which rows may be written,
 * how their membership may change, and what they may still say about the
 * work. What the rows say about the work is the shared-field half of the
 * rules ([TaskSeriesInvariants]) — and a decision that changes a title is a
 * decision about the work, not about the membership, so both operations
 * refuse it.
 */
object TaskSeriesDecisions {
    /**
     * The rules a detach decision may not break.
     *
     * A detach takes one occurrence out of its series. So the answer is about
     * the addressed row and the members of its series, and nothing else:
     *
     * * every row in the answer is the addressed row or a member of its
     *   series, and no row is written twice. A row from somewhere else is a
     *   write the caller never looked at;
     * * a row that stands alone already has nothing to leave, so the answer
     *   for it is empty — the no-op stays a no-op;
     * * the answer is complete: the addressed row leaves, and the one row
     *   that would be left behind when only two members remain leaves with it.
     *   A row that is missing is a row the detach silently drops, and a series
     *   of one that keeps its series id is a series the database cannot
     *   explain;
     * * a row that is in a series is in the answer, and it leaves: the answer
     *   says `seriesId = null` for every row it writes. A row that keeps the
     *   series id is not a detach — it is an edit smuggled into an operation
     *   whose name says the membership changes;
     * * the rows keep what they say about the work — the title, the project,
     *   the tags. A detach changes where a row belongs, not what the work is.
     *   The only thing that goes with the series id is the repeat rule: a row
     *   that keeps a rule it no longer has a series for promises a repeat
     *   nothing materialises.
     *
     * @param task the row the caller addressed.
     * @param members the members of its series, as the database holds them.
     * @param rows the rows the decision writes.
     */
    fun requireDetachDecision(
        task: Task,
        members: List<Task>,
        rows: List<Task>,
    ) {
        val ids = rows.map { it.id }
        require(ids.distinct().size == ids.size) {
            "The decision writes a row twice: $ids"
        }
        val reachable = members.mapTo(mutableSetOf()) { it.id }.apply { add(task.id) }
        require(ids.all { it in reachable }) {
            "The decision reaches rows outside the series of ${task.id}: $ids"
        }
        if (task.seriesId == null) {
            // A row that stands alone has nothing to leave. The answer for it
            // is empty, and an answer that is not empty writes rows the detach
            // was never about.
            require(rows.isEmpty()) {
                "The decision writes rows for a task that stands alone: $ids"
            }
            return
        }
        val memberIds = members.mapTo(mutableSetOf()) { it.id }
        require(task.id in memberIds) {
            "The addressed task ${task.id} is not a member of its series"
        }
        // The answer is complete. A two-member series ends when one member leaves:
        // the remaining row cannot stand for a series of one, so both leave. A
        // larger series keeps going, so only the addressed row leaves.
        val expectedIds = if (members.size == 2) memberIds else setOf(task.id)
        require(ids.toSet() == expectedIds) {
            "The detach decision does not contain exactly the rows required: " +
                "$ids != $expectedIds"
        }
        require(rows.all { it.seriesId == null }) {
            "The decision keeps a row in the series it is detaching from: " +
                "${rows.filter { it.seriesId != null }.map { it.id }}"
        }
        // The membership changes; the work does not. Every row the decision
        // writes is a row the database already holds, and the answer may only
        // say where that row belongs now.
        val sources = members.associateBy { it.id }
        rows.forEach { row ->
            val source = sources[row.id] ?: task
            require(TaskSeriesInvariants.sharedFieldsOf(row) == expectedSharedOfDetach(source)) {
                "The decision changes the work of the row it writes: ${row.id}"
            }
            require(sameOccurrence(row, source)) {
                "The decision changes what belongs to the occurrence ${row.id}"
            }
        }
    }

    /**
     * The rules a merge decision may not break.
     *
     * A merge makes two series one series. So the answer is the union of the
     * two series, and nothing else:
     *
     * * the rows in the answer are the rows of the two series, each of them
     *   once. A row that is missing is a row that is dropped by a merge that
     *   reports success; a row that is there twice is a write of a row the
     *   merge does not own;
     * * every row in the answer belongs to the destination series. The series
     *   that joined keeps its identity in the id of the destination, and a
     *   row that keeps the other id is a row that stayed behind in a series
     *   that is supposed to be gone;
     * * the rows keep what belongs to the occurrence — the date, the time, the
     *   completion state. A merge makes one work of two series; it does not
     *   move an occurrence to another date;
     * * the work of the destination is the work that is kept — every row the
     *   answer writes carries the shared fields of the destination's own source
     *   row, the one [TaskSeriesShape.sourceOf] names. A merge that renames the
     *   work under the person who chose to keep it is not a merge — it is an
     *   edit smuggled into an operation whose name says the membership changes.
     *
     * The source row is chosen by [TaskSeriesShape.sourceOf] and not by list
     * position, because the write path realigns the batch to that same row: a
     * validator that named another source could approve a decision the write then
     * contradicts. A destination whose members already disagree about the work is
     * therefore resolved, not rejected — the merge says what the destination's
     * source row says, which is the rule the write path holds a series to anyway.
     *
     * That resolution covers the shared fields that *can* disagree. A destination
     * whose members disagree about the **repeat rule** never reaches this
     * validator: recurrence agreement is what makes the rows one series at all,
     * and [TaskSeriesKinds.joinRefusal] refuses such a merge before it is called.
     * The same holds for the kind — a recurring series and a series of picked
     * dates are not one work, so there is no source row that could stand for
     * both.
     *
     * @param seriesId the series that keeps its identity.
     * @param members the members of that series, as the database holds them.
     * @param others the members of the series that joins it.
     * @param rows the rows the decision writes.
     */
    fun requireMergeDecision(
        seriesId: TaskSeriesId,
        members: List<Task>,
        others: List<Task>,
        rows: List<Task>,
    ) {
        val ids = rows.map { it.id }
        require(ids.distinct().size == ids.size) {
            "The decision writes a row twice: $ids"
        }
        val expected = (members + others).map { it.id }.toSet()
        require(ids.toSet() == expected) {
            "The decision is not the union of the two series: " +
                "${ids.toSet()} != $expected"
        }
        require(rows.all { it.seriesId == seriesId }) {
            "The decision leaves the merged series: " +
                "${rows.filter { it.seriesId != seriesId }.map { it.id }}"
        }
        // The destination is the work that is kept, so it has to be there: a
        // merge into a series with no members has no work to keep.
        val reference =
            TaskSeriesShape.sourceOf(members)
                ?: throw IllegalArgumentException(
                    "The decision merges into a series that has no members: $seriesId",
                )
        val expectedShared = TaskSeriesInvariants.sharedFieldsOf(reference)
        val sources = (members + others).associateBy { it.id }
        rows.forEach { row ->
            val source = sources.getValue(row.id)
            val rowShared = TaskSeriesInvariants.sharedFieldsOf(row)
            val sourceShared = TaskSeriesInvariants.sharedFieldsOf(source)
            // The merged series says one thing about the work — the thing the
            // destination's source row says. A row that joined takes it. A
            // destination row that already disagreed with the destination's own
            // source may be kept as it stood: the divergence predates the merge,
            // the caller cannot repair it through the merge decision, and the
            // write path realigns the merged batch to the destination source.
            // A destination row that the decision *changed* is still refused.
            val preExistingDestinationDivergence =
                source.seriesId == seriesId && rowShared == sourceShared && rowShared != expectedShared
            require(rowShared == expectedShared || preExistingDestinationDivergence) {
                "The decision changes the work of the series: ${row.id}"
            }
            // What belongs to the occurrence survives the merge. The comparison
            // takes the work's fields from the row the decision started from, so
            // the shared fields are equal on both sides and the difference is
            // exactly the fields that belong to the occurrence.
            require(sameOccurrence(row, source)) {
                "The decision changes what belongs to the occurrence ${row.id}"
            }
        }
    }

    /**
     * The rules a task-and-series decision may not break.
     *
     * A decision is the caller's answer to "what rows does this write touch",
     * and the write is the repository's. The answer is bound, because an answer
     * that is not bound is a write that reports success and changed something
     * else:
     *
     * * the answer names the row the caller addressed. An answer that leaves
     *   it out is a write of something else — the task the user edited is
     *   still there, unchanged, and the screen was told it changed;
     * * no row is named twice. A row written twice is a row the decision
     *   cannot describe once: the last write wins and the patches go out
     *   twice;
     * * every row the answer names is the addressed row or a member of its
     *   series. A row from somewhere else is a write the caller never looked
     *   at;
     * * the addressed row does not change its series. The membership of a
     *   series is the repository's to decide — the row was read inside the
     *   transaction, and the series it belongs to is the one it belongs to
     *   now. A row leaves its series through the detach and joins one
     *   through the adoption, not through an answer to a write.
     *
     * The rule is here, in one place, because two writers answer it: the
     * production repository and the fake the tests run against. A rule
     * checked in one of them and not in the other is a rule the tests do not
     * hold the production code to.
     *
     * @param task the row the caller addressed, as the database holds it.
     * @param members the members of its series, as the database holds them.
     * @param rows the rows the decision writes.
     */
    fun requireTaskOrSeriesDecision(
        task: Task,
        members: List<Task>,
        rows: List<Task>,
    ) {
        require(rows.any { it.id == task.id }) {
            "The decision does not include the task it is about: ${task.id}"
        }
        val ids = rows.map { it.id }
        require(ids.distinct().size == ids.size) {
            "The decision writes a row twice: $ids"
        }
        val reachable = members.mapTo(mutableSetOf()) { it.id }.apply { add(task.id) }
        require(rows.all { it.id in reachable }) {
            "The decision reaches rows outside the series of ${task.id}: $ids"
        }
        val addressed = rows.first { it.id == task.id }
        require(addressed.seriesId == task.seriesId) {
            "The decision changes the series of ${task.id}: " +
                "${task.seriesId} -> ${addressed.seriesId}"
        }
    }

    /**
     * The rule an archive of a series may not break: there is a series to
     * archive.
     *
     * A series that has no members is not there. An archive that reported
     * success for it would tell the undo to restore nothing while the screen
     * said the series went away.
     *
     * The rule is here, in one place, because two writers answer it: the
     * production repository and the fake the tests run against.
     *
     * @param seriesId the series the caller means.
     * @param members the members of that series, as the database holds them.
     */
    fun requireSeriesNotEmpty(
        seriesId: TaskSeriesId,
        members: List<Task>,
    ) {
        require(members.isNotEmpty()) { "Series $seriesId has no members" }
    }

    /**
     * The rule a generic single-row update may not break: it may not change the
     * membership of the row it writes.
     *
     * A membership change is not an edit of a row. It is a change of the series
     * itself — which rows are in it, and what they say about the work — and the
     * operations that make such a change read the series inside the transaction
     * and decide on it as a whole: the detach refuses to leave one row of a
     * two-member series behind, the adoption refuses a row that is already in a
     * series, the merge refuses a row that stays behind.
     *
     * A row written through the generic update can do none of that. It moves
     * one row out of a series of two and leaves the other row behind — a series
     * of one that the database cannot explain — or moves a row into a series it
     * was never read with. The write reports success and the series says
     * something the caller never decided.
     *
     * The rule is here, in one place, because two writers answer it: the
     * production repository and the fake the tests run against. A rule checked
     * in one of them and not in the other is a rule the tests do not hold the
     * production code to.
     *
     * @param before the row as the database held it.
     * @param after the row the caller wants to write.
     */
    fun requireMembershipUnchanged(
        before: Task,
        after: Task,
    ) {
        require(before.seriesId == after.seriesId) {
            "A task update cannot change the series membership of ${before.id.value}: " +
                "${before.seriesId} -> ${after.seriesId}. " +
                "A membership change is a series operation."
        }
    }

    /**
     * The rule a generic write may not break: it may not change the repeat rule
     * of the row it writes.
     *
     * The rule of a series is a shared field like the title: it says what the
     * work is, and the occurrences of a recurring series are planned from it. A
     * generic write edits one row; it cannot re-plan the series the row belongs
     * to. So a row that kept its membership and changed its rule leaves the
     * series saying one thing and its dates saying another: the rule is the new
     * one, the occurrences are the old ones.
     *
     * Changing the rule of a series is the job of the series operation that
     * re-plans the occurrences in the same transaction
     * (see [com.singularity.todo.feature.tasks.domain.usecase.UpdateTaskSeriesUseCase]).
     *
     * A row that stands alone carries no rule at all — the forbidden shape is
     * refused on every write — so this rule refuses nothing a legitimate write
     * needs to do.
     *
     * @param before the row as the database held it.
     * @param after the row the caller wants to write.
     */
    fun requireSeriesRuleUnchanged(
        before: Task,
        after: Task,
    ) {
        require(before.recurrence == after.recurrence) {
            "A task update cannot change the repeat rule of ${before.id.value}: " +
                "${before.recurrence} -> ${after.recurrence}. " +
                "A rule change is a series operation: the rule and the occurrences " +
                "it describes are planned together."
        }
    }

    /**
     * The rule a planned detach may not break: the row leaves the series it is
     * in, and it leaves it with nothing but the membership changed.
     *
     * A planned detach is the materialisation letting go of a row — the row
     * that falls out of the window, the row the ceiling rotates out. It holds
     * to the same rule as the user-driven detach ([requireDetachDecision]): a
     * detach changes where a row belongs, not what the work is. The repeat
     * rule goes with the series id — a rule on a row that stands alone
     * promises a repeat nothing materialises — and everything else about the
     * row stays what it was.
     *
     * The rule is here, in one place, because two writers answer it: the
     * production repository and the fake the tests run against.
     *
     * @param seriesId the series the row leaves.
     * @param before the row as the database held it.
     * @param after the row the caller wants to write.
     */
    fun requirePlannedDetach(
        seriesId: TaskSeriesId,
        before: Task,
        after: Task,
    ) {
        require(before.seriesId == seriesId) {
            "A detach reaches a row that is not in the series ${seriesId.value}: ${before.id.value}"
        }
        require(after.seriesId == null) {
            "A detach leaves the series, it does not move the row into another one: ${after.id.value}"
        }
        require(after.recurrence == null) {
            "A row that leaves its series carries no rule: ${after.id.value}"
        }
        require(TaskSeriesInvariants.sharedFieldsOf(after) == expectedSharedOfDetach(before)) {
            "A detach changes the work of the row it writes: ${after.id.value}"
        }
        require(sameOccurrence(after, before)) {
            "A detach changes what belongs to the occurrence ${after.id.value}"
        }
    }

    /**
     * The shared fields a row that leaves its series may still carry.
     *
     * The repeat rule goes with the series id — a rule on a row that stands
     * alone promises a repeat nothing materialises, and the launch repair
     * would adopt the row back into a series. Everything else about the work
     * stays what it was.
     */
    private fun expectedSharedOfDetach(source: Task): Map<TaskSharedField, Any?> =
        TaskSeriesInvariants.sharedFieldsOf(source).toMutableMap().apply {
            put(TaskSharedField.Recurrence, null)
        }

    /**
     * What belongs to the occurrence — everything that is not a shared field.
     *
     * The shared fields are masked on both sides, so the comparison says
     * whether the date, the time or the completion state moved. The series id
     * is masked as well: the membership is the operation's business, and it
     * is checked by the rules above.
     */
    private fun sameOccurrence(
        row: Task,
        source: Task,
    ): Boolean {
        val aligned =
            TaskSeriesInvariants
                .alignedTo(listOf(row.copy(seriesId = null)), source.copy(seriesId = null))
                .single()
        val untouched = source.copy(seriesId = null)
        return aligned == untouched
    }
}
