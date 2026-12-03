package com.singularity.todo.feature.tasks.domain.usecase

import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskSeriesId
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock

/**
 * Writes one change to a task and — when the change is about the work rather
 * than about this occurrence — to every member of the series the task belongs
 * to.
 *
 * ## Why this exists
 *
 * A series is several rows that stand for one piece of work. Editing the title
 * of one of them has to change the title of all of them — otherwise the series
 * says two different things about the same job, and there is no rule that says
 * which one is right.
 *
 * ## Which rows the change reaches
 *
 * Two questions, and only one of them is the caller's.
 *
 * The **field** is the caller's: [spreadToSeries] says whether the change is
 * about the work (title, description, priority, project) or about this
 * occurrence (its date, its time). That rule lives in
 * [com.singularity.todo.feature.tasks.domain.model.TaskSharedField], and the
 * caller reads it.
 *
 * The **membership** is not the caller's to decide: the row is read inside the
 * transaction that writes it, so the series the change reaches is the series the
 * row belongs to at the moment of the write. A detach that lands first means the
 * change reaches the task alone — which is what the user meant when they edited
 * the task that is no longer part of a series. Deciding on the snapshot the
 * screen was holding would send the change to the members that remain and leave
 * the edited task untouched.
 *
 * ## Where the read-modify-write happens
 *
 * The row and the members are read and written in **one repository
 * transaction**, so a concurrent writer of those rows — an occurrence write, a
 * series write from another screen — reads what this one wrote rather than the
 * rows it read before it. The boundary is the repository, and the reason is the
 * same as for the single-row write: a lock here would order the writes of one
 * instance only, and DI binds this class as a `factory`, so two screens hold
 * two locks. See ADR `2026-12-02-the-repository-transaction-owns-the-task-write`.
 *
 * ## When the change is a rule
 *
 * A **recurring** series is re-planned when its rule **changes**: the open
 * occurrences the new rule does not give are removed, the ones it does give are
 * materialised, and the closed occurrences stay closed.
 *
 * The re-plan is part of the same transaction as the rule write — the
 * repository's `then` continuation, not a second write after it. That is the
 * whole point of the boundary: a rule write that commits and a re-plan that
 * runs afterwards are two writes, and the second one plans from a snapshot the
 * first one has already replaced. The series then carries one rule and the
 * occurrences of another, and both writes reported success. One transaction
 * leaves no such gap: the rule and the occurrences of that rule land together
 * or not at all.
 */
class UpdateTaskSeriesUseCase(
    private val repo: TaskRepository,
    private val materialize: MaterializeRecurringSeriesUseCase? = null,
    private val clock: Clock,
) {
    /**
     * Applies [transform] to the task [taskId] and, when [spreadToSeries] is
     * true and the task belongs to a series, to every member of that series.
     *
     * @param taskId the task the change is about.
     * @param spreadToSeries whether the change is about the work rather than
     *   about this occurrence.
     * @param transform what to change; it sees the row as the database holds it
     *   *now*.
     * @return the written rows, or a failure. A task that is not there is a
     *   failure, not a silent success: the caller asked to change something that
     *   no longer exists.
     */
    suspend fun updateTaskOrSeries(
        taskId: TaskId,
        spreadToSeries: Boolean,
        transform: (Task) -> Task,
    ): Result<List<Task>> {
        // Whether the rule changed is decided on the rows the write was made on:
        // the rules they carried before the write are read inside the transaction,
        // next to the write they belong to.
        var ruleChanged = false
        var replanned = false
        val written =
            repo.updateTaskOrSeries(
                taskId = taskId,
                // The re-plan is part of this write, not a second write after it:
                // it plans from the members this transaction wrote and writes the
                // occurrences of the rule this transaction set. A re-plan outside
                // the transaction plans from a snapshot another writer has already
                // replaced, and writes the occurrences of a rule the series no
                // longer carries.
                then = { rows ->
                    val rule = rows.firstOrNull()?.recurrence
                    // A change that is about the work, and that changed the rule:
                    // the only case a re-plan belongs to.
                    val aboutTheWork = spreadToSeries && ruleChanged
                    // A rule that writes nothing plans nothing: the row that stands
                    // alone carries a rule of its own, and the window around it is
                    // the work of the series that starts it, not of this write.
                    if (aboutTheWork && rule != null) {
                        // A rule change without a materialiser is refused rather
                        // than half-applied: the series would carry the new rule
                        // and the window of the old one, and both writes would
                        // report success. The refusal rolls the rule back with
                        // it — the transaction is the same one.
                        val materializer =
                            materialize
                                ?: throw IllegalStateException(
                                    "The rule of a series changed, but there is no materialiser to re-plan its window",
                                )
                        val template = rows.firstOrNull { it.id == taskId } ?: rows.first()
                        materializer(
                            template = template,
                            rule = rule,
                            anchor = anchorOf(rows, template),
                            members = rows,
                        ).getOrThrow()
                        replanned = true
                    }
                },
                decide = { task, members ->
                    // The rows the write reaches: every member when the change is
                    // about the work, the row alone when it is about this
                    // occurrence. The membership is the one the database holds now.
                    val target = if (spreadToSeries && members.isNotEmpty()) members else listOf(task)
                    val previousRules = target.map { it.recurrence }.toSet()
                    val transformed = target.map(transform)
                    val rule = transformed.first().recurrence
                    // "Changed" means the rows did not all already carry the
                    // written rule — a series that had drifted is re-planned, and
                    // a rename or a re-tag, which leaves the rule alone, is not.
                    ruleChanged = rule != null && previousRules != setOf(rule)
                    transformed
                },
            )
        written.getOrNull() ?: return written

        // A re-planned series is read again: the occurrences the re-plan created
        // are members now, and the caller wants the series as it stands.
        val rows = written.getOrThrow()
        val seriesId = rows.firstOrNull()?.seriesId
        return if (replanned && seriesId != null) {
            // The re-read is the series as it stands after the re-plan. A re-read
            // that fails does not turn a write that landed into a failure: the
            // write is the thing the caller asked for, and it happened.
            Result.success(
                runCatchingCancellable { repo.seriesMembers(seriesId) }.getOrElse { rows },
            )
        } else {
            Result.success(rows)
        }
    }

    /**
     * The series' position: the earliest open occurrence's date, or — when the
     * series holds no open occurrence — the latest occurrence's date.
     *
     * The clock is the last resort, for a series whose rows all carry no date;
     * it is never replaced by an epoch default, which is a date nobody chose.
     */
    private fun anchorOf(
        members: List<Task>,
        fallback: Task,
    ): LocalDate {
        val open = members.filter { it.completedAt == null && !it.isTrashed }
        return open.mapNotNull { it.dueDate }.minOrNull()
            ?: members.mapNotNull { it.dueDate }.maxOrNull()
            ?: fallback.dueDate
            ?: clock.now().toLocalDateTime(TimeZone.UTC).date
    }

    /**
     * Archives every member of [seriesId] and returns the ids it archived.
     *
     * Archiving, not deleting: the trash is the same trash a single task goes
     * to, so the user can undo the whole series from one place. The ids come
     * back because the undo has to put back exactly what went away — a series
     * that was rebuilt from "the members of that id" would restore a series
     * that had meanwhile changed.
     *
     * The archive is not one transaction: each member is archived by its own
     * write, so a writer that changes the series in between is not lost — it is
     * archived or it is not, and the series it left behind keeps its own
     * members. The series-wide archive is tracked under #3280.
     */
    suspend fun archiveSeries(seriesId: TaskSeriesId): Result<List<TaskId>> {
        val members = repo.getSeries(seriesId)
        if (members.isEmpty()) {
            return Result.failure(IllegalStateException("Series $seriesId has no members"))
        }
        val archived = mutableListOf<TaskId>()
        members.forEach { member ->
            repo.softDelete(member.id).onSuccess { archived += member.id }
        }
        return Result.success(archived)
    }
}
