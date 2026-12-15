package com.singularity.todo.feature.tasks.domain.logic

import com.singularity.todo.feature.tasks.domain.model.Task
import kotlinx.datetime.LocalDate

/**
 * Derived predicates for [Task] — the single source of truth for computed state.
 *
 * These are **never** stored in Room; they are always computed on read.
 *
 * ## Rule (from `docs/decisions/2026-09-17-orgmode-functional-patterns.md` R2)
 *
 * Derived values must be computed through [com.singularity.todo.core.tree.cascadeUp] —
 * never as stored fields on entities.
 *
 * ## What is not here
 *
 * The blocking rule is not here: it has its own owner, [Blocking], because it
 * answers more than a yes/no — it has to say *which* prerequisites are in the
 * way, and the answer is used to ask the user a question.
 *
 * ## Usage
 *
 * ```kotlin
 * if (TaskComputed.isOverdue(task, today)) { ... }
 * if (TaskComputed.isReady(task))          { ... }
 * ```
 *
 * @see com.singularity.todo.core.tree.cascadeUp
 * @see Blocking
 */
object TaskComputed {
    /**
     * A task is overdue when:
     * - it has a `dueDate`
     * - `dueDate` is strictly before `today`
     * - it is not completed
     * - it is not trashed (archived)
     *
     * This is the one rule that answers "is this task overdue?": the agenda's
     * `Selector.Overdue` and `DateBucket(RelativeBucket.Overdue)`, the task
     * marking, the calendar mapper and the task filter all ask here.
     */
    fun isOverdue(
        task: Task,
        today: LocalDate,
    ): Boolean {
        val dueDate = task.dueDate
        return dueDate != null &&
            dueDate < today &&
            !task.isCompleted &&
            !task.isTrashed
    }

    /**
     * A task is ready when:
     * - it is not completed
     * - it is not trashed
     *
     * Used by agenda engines to filter out tasks that are "waiting on something".
     */
    fun isReady(task: Task): Boolean = !task.isCompleted && !task.isTrashed

    /**
     * A task is late when its **deadline** has passed and the work is not finished.
     *
     * The rule is the deadline and the state of the task, and nothing else: the
     * deadline says by when the work has to be done, and a finished task cannot
     * be late for it.
     *
     * This is a different question from [isOverdue], which asks about the *due
     * date*: a task may be due yesterday and still have until Friday, and it may
     * have a deadline that has passed while its due date is still ahead. The two
     * rules have one owner each, and neither reads the other's field.
     */
    fun isDeadlineOverdue(
        deadline: LocalDate?,
        today: LocalDate,
        isCompleted: Boolean,
    ): Boolean = !isCompleted && deadline != null && deadline < today

    /**
     * The work of a task has started on [today] when:
     * - it is not completed and not trashed
     * - it has a `startDate` that is on or before [today] (or has no startDate)
     *
     * If no `startDate` is set, the work counts as started (subject only to the
     * completion and trash checks).
     *
     * ## The deadline is not here, and that is the point
     *
     * The rule used to read `endDate` as the end of the active window, so a task whose
     * deadline had passed stopped being active — and the one row that says a deadline has
     * passed is the very row that calls such a task overdue. The two rules answered the
     * same question with opposite answers: the deadline row said "late", the window said
     * "gone", and a task that was late could not be found in the list that was supposed to
     * show it.
     *
     * A deadline is a promise, not a tombstone: it can be broken, and a broken promise is
     * still work to do. So the deadline is read by the overdue rule (which owns it) and not
     * here. What takes a task out of the lists is that it is finished, that it is in the
     * trash, or that its work has not started yet.
     *
     * ## Why the name says what it answers
     *
     * The rule used to be called `isActive`, and it had no production caller: the lists
     * it claimed to decide did not ask it, and the name promised an "active window" the
     * app does not have. It answers one question — has the work started — and it is named
     * after that question.
     *
     * @see TaskComputed.isDeadlineOverdue
     */
    fun hasWorkStarted(
        task: Task,
        today: LocalDate,
    ): Boolean {
        if (task.isCompleted || task.isTrashed) return false
        val afterStart = task.startDate?.let { today >= it } ?: true
        return afterStart
    }
}
