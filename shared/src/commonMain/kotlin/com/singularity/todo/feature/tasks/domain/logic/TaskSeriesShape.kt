package com.singularity.todo.feature.tasks.domain.logic

import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskSeriesId

/**
 * The shape of a series: which rows form one, and whether a row may carry a
 * repeat rule at all.
 *
 * This is the structural half of [TaskSeriesInvariants]. The shared-field half
 * answers "do the rows of this series say the same thing about the work"; this
 * one answers "is this batch one series", "is this row allowed to carry a rule",
 * and "which row is the work's source when a batch is written".
 *
 * The two are separate because they change for different reasons — a new shared
 * field touches one, a new kind of write touches the other — and an object that
 * answers both invites a caller to reach for the wrong answer.
 */
object TaskSeriesShape {
    /**
     * Whether a row carries a repeat rule without belonging to a series.
     *
     * This is the forbidden shape (FR-001): the rule's dates *are* the series'
     * occurrences, so a rule on a row that stands alone promises a repeat
     * nothing materialises. The predicate is the one statement of the rule: the
     * repository's refusal and the sync writer's decision both read it.
     */
    fun ruleLivesOutsideSeries(task: Task): Boolean = task.recurrence != null && task.seriesId == null

    /**
     * Refuses a row that carries a repeat rule without belonging to a series.
     *
     * The two UI doors uphold the rule by materialising the series, but they are
     * not the only writers — an AI tool, the MCP server and a sync pull all reach
     * the repository directly. So the refusal lives where every writer passes. A
     * writer that means to set a rule must mint the series id and materialise the
     * window
     * ([com.singularity.todo.feature.tasks.domain.usecase.MaterializeRecurringSeriesUseCase]);
     * a writer that forgot fails loudly instead of storing the forbidden shape,
     * which the launch repair would otherwise have to adopt.
     */
    fun requireRuleLivesInSeries(task: Task) {
        require(!ruleLivesOutsideSeries(task)) {
            "A repeating rule must belong to a series: task ${task.id.value} carries a rule but no series id"
        }
    }

    /**
     * Whether a batch of rows is one series.
     *
     * A batch that carries no series id at all is not a series — it is a batch of
     * tasks, and the caller is free to write it. A batch that carries two
     * different ids claims to be two series in one write, which is the mistake
     * the write path refuses.
     */
    fun isOneSeries(tasks: List<Task>): Boolean {
        val ids = tasks.mapNotNull { it.seriesId }.distinct()
        return ids.size <= 1
    }

    /**
     * Whether a batch is either one series or a batch of tasks that stand alone.
     *
     * The two are told apart by the id every member carries: a series is a batch
     * whose members all carry the same id, and a batch of tasks that stand alone
     * is a batch whose members carry none. A batch whose members disagree about
     * that — one carries the id, the other does not — is the mistake the write
     * path refuses: it is a series and a task in one write, and no rule can say
     * which of the two stories was meant.
     */
    fun isOneSeriesOrStandalone(tasks: List<Task>): Boolean {
        if (!isOneSeries(tasks)) return false
        val ids = tasks.mapNotNull { it.seriesId }.distinct()
        return ids.isEmpty() || tasks.all { it.seriesId != null }
    }

    /**
     * The canonical row of a collection, or `null` when the collection is empty.
     *
     * The row is chosen by a canonical rule rather than by list position, so the
     * same collection in any order resolves to the same member: the one with the
     * latest `updatedAt`, and, when two members share that time, the one with the
     * smallest id.
     *
     * This function answers one question — *which row of this collection is the
     * canonical one* — and it does not answer the question of what a write
     * realigns a series to. That question has its own function,
     * [workSourceOf], which decides between the rows of the series before the
     * write and the rows after it; the write path uses that one, and a merge
     * decision is bound to this one, because a merge keeps the destination's
     * work rather than changing it.
     *
     * The two are separate because they answer different questions. A caller
     * that reused this function to name the source of a write would pick the
     * newest row of the series — the row an occurrence-only edit made the
     * newest — and realign the series to a row that says something stale about
     * the work.
     */
    fun sourceOf(members: List<Task>): Task? {
        if (members.isEmpty()) return null
        val latest = members.maxOf { it.updatedAt }
        return members.filter { it.updatedAt == latest }.minBy { it.id.value }
    }

    /**
     * The row that carries the work's shared fields through a series write.
     *
     * A write may answer with a subset of the series — an occurrence-only edit
     * answers with the addressed row alone — so the row that says what the work
     * is has to be chosen from the series as a whole, not from the batch. Two
     * rules decide it, and they are stated once, here, because two callers
     * decide on them: the production writer and the fake that has to answer
     * like it.
     *
     * - A row whose shared fields changed in this write is the row that says
     *   what the work is now; the write realigns the rest of the series to it.
     * - A write that changed no shared field — an occurrence-only edit, whose
     *   updatedAt moved but whose title did not — leaves the work as it was, so
     *   the source is the row that said it before the write. A row that was only
     *   touched in its occurrence must not become the work's source just because
     *   the edit made it the newest row of the series.
     *
     * When several rows changed a shared field in the same write, they say
     * different things about the work, and the series may only say one of them.
     * The canonical order of [sourceOf] settles it: the latest `updatedAt`
     * among the changed rows wins, and the smallest id when two share it. The
     * rule is deterministic and independent of the order of the lists, which is
     * what the series needs — but it is a tie-break, not a merger of two
     * intentions: the write that names two conflicting titles writes the one
     * the canonical order picks.
     *
     * [before] is the series as the database held it when the write began, and
     * [after] the series as the write leaves it. The caller reads both inside
     * the transaction that writes. A series with no members has no source: a
     * batch that stands alone is not a series, and there is nothing to align.
     */
    fun workSourceOf(
        before: List<Task>,
        after: List<Task>,
    ): Task? {
        // A batch that stands alone has no series work source: aligning it to a
        // source would give unrelated tasks one task's work.
        if (seriesIdOf(after) == null && seriesIdOf(before) == null) return null
        val changed =
            after.filter { row ->
                val previous = before.firstOrNull { it.id == row.id }
                previous != null &&
                    TaskSeriesInvariants.sharedFieldsOf(previous) !=
                    TaskSeriesInvariants.sharedFieldsOf(row)
            }
        if (changed.isNotEmpty()) return sourceOf(changed)
        // The write touched no shared field, so the work is the work it was: the
        // row that said it before the write, as the write leaves it.
        val previous = sourceOf(before) ?: return null
        return after.firstOrNull { it.id == previous.id } ?: previous
    }

    /**
     * The row that carries the work's shared fields through the write of [updated].
     *
     * [before] is the series as the database held it when the write began, and
     * [updated] is the row the write is about to store. The two are put together
     * here and the question is asked of [workSourceOf] — so the row the write
     * touches cannot become the work by being the row that was written.
     *
     * It is the one place the two sides of the boundary agree on: the
     * production writer and the fake that has to answer like it both call this,
     * so a fake cannot answer a different question.
     */
    fun workSourceFor(
        before: List<Task>,
        updated: Task,
    ): Task? {
        val replaced = before.map { if (it.id == updated.id) updated else it }
        // A row the series did not hold is still the row the write is about: the
        // series it belongs to is read inside the transaction, and a row that
        // joined it in between is a member the write has to answer for.
        val after = if (replaced.any { it.id == updated.id }) replaced else replaced + updated
        return workSourceOf(before = before, after = after)
    }

    /**
     * The members with the shared fields of [sourceOf] written onto them, when the
     * batch is one series.
     *
     * A batch that stands alone keeps what each row says about itself — aligning
     * it to a source would give every task in it that task's title, which is a
     * different work entirely.
     */
    fun alignedIfOneSeries(members: List<Task>): List<Task> {
        if (seriesIdOf(members) == null) return members
        val source = sourceOf(members) ?: return members
        return TaskSeriesInvariants.alignedTo(members, source)
    }

    /**
     * The one series id of a batch, if it has one.
     */
    fun seriesIdOf(tasks: List<Task>): TaskSeriesId? = tasks.mapNotNull { it.seriesId }.distinct().singleOrNull()
}
