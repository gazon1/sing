package com.singularity.todo.feature.reminders

import co.touchlab.kermit.Logger
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.reminders.domain.port.ReminderRepository
import com.singularity.todo.feature.tasks.domain.model.TaskId

/**
 * Removes a task's reminders together with the task itself.
 *
 * ## Why this is a collaborator and not a call at every site
 *
 * A task leaving the active lists is three writes that have to happen together: stop the
 * alarms, delete the reminder rows, write the task row. `TaskRepository.softDelete`
 * touches the **task** row and nothing else, so a delete that only wrote the task row
 * left the reminders behind — armed, deliverable, and attached to a task the user can no
 * longer see.
 *
 * The rule that decides what may fail is the same everywhere, and it is not obvious:
 *
 * - An **unconfirmed** cancellation is not a reason to keep the rows. The platform did not
 *   confirm that the unit is stopped, but the row is gone either way, so the alarm that
 *   may still be armed has nothing to deliver. Blocking the delete there would make the
 *   task undeletable for as long as the platform's scheduler is unreachable — which is
 *   the worse outcome, because it makes the cleanup impossible rather than noisy.
 * - A **failed row deletion** is the opposite: the rows are what make the leftover alarm
 *   harmless, so the write does not happen and the task stays where the user can try
 *   again.
 *
 * Two implementations of one destructive step are two contracts, and they drift. So the
 * rule lives here, and every owner of a delete — the task detail screen, the project
 * screen, the proposal dispatch, the seed writer — goes through it.
 *
 * ## The critical section
 *
 * The cleanup and the write that follows it are one critical section under the shared
 * [ReminderMutationCoordinator]. A calendar sync that is moving this task's reminders
 * right now cannot slip a reminder in between the two, and cannot interleave with the
 * delete at all. The lock is taken once, for the whole of it.
 */
class TaskReminderCleanup(
    private val scheduler: ReminderScheduler,
    private val reminderRepo: ReminderRepository,
    private val coordinator: ReminderMutationCoordinator,
    private val logger: Logger = Logger.withTag("TaskReminderCleanup"),
) {
    /**
     * Removes the reminders of one task and then runs [write], under one lock.
     *
     * [write] reports its own failure by throwing: the cleanup and the write are one
     * operation, and the caller gets one answer — the task was removed, or it was not.
     */
    suspend fun <T> withRemindersRemoved(
        taskId: TaskId,
        userId: UserId,
        write: suspend () -> T,
    ): Result<T> = withRemindersRemoved(listOf(taskId), userId, write)

    /**
     * Removes the reminders of every task in [taskIds] and then runs [write], under one lock.
     *
     * The batch is the right unit of work for a series: its reminders are cleaned in one
     * step with the archive that follows, and one lock covers the whole of it — a lock
     * taken per task would leave a window in which a reminder for a still-active member
     * could be created between the cleanup and the write.
     *
     * Every member is attempted even when one of them fails: the cleanup that can be done
     * is done, and the first failure is what is reported. The write does not run in that
     * case.
     */
    suspend fun <T> withRemindersRemoved(
        taskIds: List<TaskId>,
        userId: UserId,
        write: suspend () -> T,
    ): Result<T> =
        runCatchingCancellable {
            coordinator.mutate {
                cleanupRows(taskIds, userId)
                write()
            }
        }

    /**
     * Removes the reminders of every task [resolveTaskIds] returns and then runs
     * [write], under one lock.
     *
     * The list of tasks is read **inside** the lock, because the caller usually cannot
     * know it beforehand: the members of a series are whatever the repository lists now,
     * and a list read before the lock is a list that may already be stale when the lock is
     * finally taken. Resolving the list inside the lock is what closes the window in which
     * a reminder for a still-active member could be written between the cleanup and the
     * write that follows it.
     *
     * [write] reports its own failure by throwing, exactly as in the other overloads:
     * the cleanup and the write are one operation and the caller gets one answer.
     */
    suspend fun <T> withRemindersRemoved(
        userId: UserId,
        resolveTaskIds: suspend () -> List<TaskId>,
        write: suspend () -> T,
    ): Result<T> =
        runCatchingCancellable {
            coordinator.mutate {
                cleanupRows(resolveTaskIds(), userId)
                write()
            }
        }

    /**
     * Stops the alarms and deletes the rows of every task in [taskIds].
     *
     * Both halves, and the order matters: the alarm is stopped first, so no alarm can
     * fire while the rows are still there. The rows are deleted anyway, because a row is
     * what makes a stale alarm harmless — a unit that fires afterwards finds no row and
     * shows nothing.
     *
     * Every task is attempted even when one of them fails: the cleanup that can be done
     * is done, and the failure that is reported keeps the write from running — the task
     * stays where the user can try again.
     */
    private suspend fun cleanupRows(
        taskIds: List<TaskId>,
        userId: UserId,
    ) {
        var failure: Result<Unit> = Result.success(Unit)
        taskIds.forEach { taskId ->
            val cancelled = scheduler.cancelByTask(taskId, userId)
            if (cancelled is ReminderCancelOutcome.Unconfirmed) {
                // The alarm may still be armed, but the row goes anyway: a stale
                // unit that fires afterwards finds no row and shows nothing. The
                // fact is worth a log line, because it is the one case where the
                // platform and the database disagree.
                logger.w {
                    "Task $taskId is being removed while its reminder alarm could not " +
                        "be confirmed stopped: ${cancelled.reason}"
                }
            }
            val deleted = reminderRepo.deleteByTask(taskId)
            if (deleted.isFailure) failure = deleted
        }
        val cleanupError = failure.exceptionOrNull()
        if (cleanupError != null) throw cleanupError
    }
}
