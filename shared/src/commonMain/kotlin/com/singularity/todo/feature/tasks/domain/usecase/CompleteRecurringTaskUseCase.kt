package com.singularity.todo.feature.tasks.domain.usecase

import com.singularity.todo.core.database.UnitOfWork
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.platform.TimeZoneProvider
import com.singularity.todo.feature.tasks.domain.logic.RecurrenceCalculator
import com.singularity.todo.feature.tasks.domain.model.RecurrenceSpec
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import kotlinx.datetime.LocalDate
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Closes one occurrence of a recurring task and materialises the next one.
 *
 * ## The two things every base does
 *
 * Every base closes the occurrence and materialises the next occurrence as a **new
 * row**. The occurrence stays on its own date; its date never moves. The bases
 * differ only in *which date* the rule is measured from:
 *
 * | Base | The anchor the next occurrences are measured from |
 * |---|---|
 * | [RecurrenceSpec.RecurrenceBase.FROM_DUE] | the occurrence's due date |
 * | [RecurrenceSpec.RecurrenceBase.FROM_COMPLETION] | the completion date |
 * | [RecurrenceSpec.RecurrenceBase.CATCH_UP] | the occurrence's due date, with the missed occurrences materialised as closed rows first |
 *
 * ## Why the date no longer moves
 *
 * The old roll-forward closed the row and then moved its date, and the move never
 * touched `completed_at` — so the row was closed *and* dated in the future. It left
 * "Today" and came back in "Upcoming" struck through, and the next occurrence never
 * existed as an open task. Closing the occurrence and creating the next one as a
 * separate row removes that defect entirely: the row's date never moves.
 *
 * ## The refusal
 *
 * Closing is closing, and the write refuses while a prerequisite is open. The
 * refusal is the guarded statement in [TaskRepository.completeOccurrence] — not a
 * check that runs before it — and it is the *first* write, so a refusal leaves
 * nothing behind: no completion, no new occurrence, no missed copies. The whole
 * close is one transaction.
 *
 * ## A rule that has run out
 *
 * When the rule has run out — there is no next date — the occurrence is **closed**
 * and the series stops growing. Nothing is archived: a closed occurrence is already
 * out of the active list, and archiving a row the user closed would move finished
 * work into the trash.
 *
 * @param repo Task repository.
 * @param unitOfWork The transaction the close and the materialisation are one write inside.
 * @param clock Injected clock.
 * @param timeZoneProvider Injected timezone for date calculations.
 * @param calculator Pure recurrence calculator.
 * @param materialize Fills the window of the series after the close.
 */
open class CompleteRecurringTaskUseCase(
    private val repo: TaskRepository,
    private val unitOfWork: UnitOfWork,
    private val clock: Clock,
    private val timeZoneProvider: TimeZoneProvider,
    private val calculator: RecurrenceCalculator,
    private val materialize: MaterializeRecurringSeriesUseCase,
) {
    /**
     * Completes the recurring task identified by [taskId], closing the occurrence
     * and materialising the next occurrences of the series.
     *
     * @param force close the occurrence even while a prerequisite is open. The
     *   caller passes `true` only after the user has confirmed.
     * @return the closed occurrence, or a failure. A task with no rule is a
     *   failure — this path is only for a repeating task.
     */
    open suspend operator fun invoke(
        taskId: TaskId,
        force: Boolean = false,
    ): Result<Task> {
        val task = repo.get(taskId) ?: return Result.failure(IllegalArgumentException("Task not found: $taskId"))
        if (task.recurrence == null) {
            return Result.failure(IllegalArgumentException("Task has no recurrence: $taskId"))
        }
        return invoke(task, force)
    }

    /**
     * The close, in one transaction.
     *
     * The rule and the date the window is measured from are read **inside** the
     * transaction that closes the occurrence: they were read before it, and another
     * writer may have changed the rule or the date since. A window measured from a
     * stale rule writes the occurrences of a rule the series no longer carries.
     */
    private suspend fun invoke(
        task: Task,
        force: Boolean,
    ): Result<Task> {
        val now = clock.now()
        val zone = timeZoneProvider.current()
        val today = now.toLocalDateTime(zone).date
        val nowMillis = now.toEpochMilliseconds()

        return runCatchingCancellable {
            unitOfWork.write {
                val (current, spec) = readCurrent(task.id)
                val anchor: LocalDate =
                    when (spec.base) {
                        RecurrenceSpec.RecurrenceBase.FROM_DUE,
                        RecurrenceSpec.RecurrenceBase.CATCH_UP,
                        -> current.dueDate ?: today

                        RecurrenceSpec.RecurrenceBase.FROM_COMPLETION -> today
                    }
                val missedAnchors =
                    if (spec.base == RecurrenceSpec.RecurrenceBase.CATCH_UP) {
                        // Catch-up fills the gaps between *scheduled* occurrences, so
                        // its anchor is the due date. The missed occurrences become
                        // closed rows dated in the past, in the same transaction as
                        // the close.
                        val missed =
                            calculator
                                .missedCount(spec, anchor, today)
                                .coerceIn(0, RecurrenceSpec.MAX_MISSED)
                        generateMissedAnchors(spec, anchor, missed)
                    } else {
                        emptyList()
                    }
                // The guarded statement: it refuses while a prerequisite is open,
                // and the refusal is the write.
                val done = repo.completeOccurrence(current.id, nowMillis, nowMillis, force).getOrThrow()
                if (!done) throw BlockedTasksException(setOf(current.id))
                writeMissedCopies(current, missedAnchors, now)
                val closed = current.copy(completedAt = now, updatedAt = now)
                // The window is filled from the anchor the base decides, in the same
                // transaction: the materialisation nests into this one, so either
                // the whole close-and-fill lands or none of it does.
                materialize(template = closed, rule = spec, anchor = anchor).getOrThrow()
                closed
            }
        }
    }

    /**
     * The row as it stands **inside** the transaction, with the rule it carries.
     *
     * The row is read again here, not at the call site: the call site read it
     * before the transaction opened, and another writer may have changed it since.
     * The rule that decides the window is the one the row carries *now*.
     */
    private suspend fun readCurrent(taskId: TaskId): Pair<Task, RecurrenceSpec> {
        val current = repo.get(taskId) ?: throw IllegalArgumentException("Task not found: $taskId")
        val spec = current.recurrence ?: throw IllegalArgumentException("Task has no recurrence: $taskId")
        return current to spec
    }

    /**
     * The dates of the occurrences that were scheduled and missed, oldest first.
     *
     * The rolling occurrence itself accounts for the most recent slot, so at most
     * `missed - 1` copies are produced — the same accounting the one-row model used.
     */
    private fun generateMissedAnchors(
        spec: RecurrenceSpec,
        anchor: LocalDate,
        missed: Int,
    ): List<LocalDate> {
        val copies = (missed - 1).coerceAtLeast(0)
        val dates = mutableListOf<LocalDate>()
        var current = anchor
        repeat(copies) {
            dates += current
            current = calculator.nextOccurrence(spec, current)
        }
        return dates
    }

    /**
     * Writes the copies of the occurrences that already happened.
     *
     * They are dated in the past and closed, and they are part of the same
     * transaction as the close: a refusal writes none of them, so a retry after the
     * user's confirmation does not write them twice.
     */
    private suspend fun writeMissedCopies(
        task: Task,
        missedAnchors: List<LocalDate>,
        now: Instant,
    ) {
        missedAnchors.forEach { anchor ->
            val historicalTask =
                task.copy(
                    id = TaskId.generate(),
                    completedAt = now,
                    dueDate = anchor,
                    updatedAt = now,
                )
            repo.create(historicalTask).getOrThrow()
        }
    }
}
