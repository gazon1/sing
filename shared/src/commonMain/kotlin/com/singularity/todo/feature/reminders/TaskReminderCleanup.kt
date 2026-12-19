package com.singularity.todo.feature.reminders

import co.touchlab.kermit.Logger
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.reminders.domain.port.ReminderRepository
import com.singularity.todo.feature.tasks.domain.model.TaskId
import kotlinx.coroutines.CancellationException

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
 *
 * A caller therefore must **not** take the lock itself: the coordinator is not
 * reentrant, and a `mutate` inside a `mutate` waits for itself forever.
 *
 * ## What a failure says
 *
 * A failed cleanup says which half failed — [ReminderCleanupStage.Cancel] or
 * [ReminderCleanupStage.Rows] — because the two mean different things to a caller that
 * reports the failure: the platform would not stop the alarms, or the rows could not be
 * deleted. The cause is the original failure.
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
     * stays where the user can try again. A failure of one task therefore never leaves
     * the tasks after it armed and undeleted: a series whose second member could not be
     * cleaned is not a reason for the third member to keep its armed alarm and its row.
     *
     * The first failure is the one that is reported; the failures after it are attached
     * to it as suppressed exceptions, so a batch that failed in three places says so
     * instead of saying only the first thing that went wrong.
     *
     * A cancellation is not a cleanup failure: it ends the batch where it happens and
     * propagates, because the coroutine that asked for the cleanup is gone and nobody
     * is waiting for the answer any more.
     */
    private suspend fun cleanupRows(
        taskIds: List<TaskId>,
        userId: UserId,
    ) {
        var failure: ReminderCleanupFailedException? = null
        taskIds.forEach { taskId ->
            val cancelled = cancelAlarms(taskId, userId)
            if (cancelled.isFailure) {
                failure =
                    record(
                        failure,
                        ReminderCleanupFailedException(
                            ReminderCleanupStage.Cancel,
                            causeOf(cancelled),
                        ),
                    )
            } else {
                val outcome = cancelled.getOrNull()
                if (outcome is ReminderCancelOutcome.Unconfirmed) {
                    // The alarm may still be armed, but the row goes anyway: a stale
                    // unit that fires afterwards finds no row and shows nothing. The
                    // fact is worth a log line, because it is the one case where the
                    // platform and the database disagree.
                    logger.w {
                        "Task $taskId is being removed while its reminder alarm could not " +
                            "be confirmed stopped: ${outcome.reason}"
                    }
                }
            }
            val deleted = deleteRows(taskId)
            if (deleted.isFailure) {
                failure =
                    record(
                        failure,
                        ReminderCleanupFailedException(
                            ReminderCleanupStage.Rows,
                            causeOf(deleted),
                        ),
                    )
            }
        }
        failure?.let { throw it }
    }

    /**
     * Keeps the first failure and hangs the ones after it on it.
     *
     * The first failure is the one a caller reads: it is the one that happened first,
     * and the one whose cause explains the outcome. The failures after it are not
     * dropped — they are suppressed exceptions on it, so the batch that failed in three
     * places says three things.
     */
    private fun record(
        primary: ReminderCleanupFailedException?,
        failure: ReminderCleanupFailedException,
    ): ReminderCleanupFailedException {
        if (primary == null) return failure
        primary.addSuppressed(failure)
        return primary
    }

    /** The cause of a failed call, with a fallback for a failure that carries none. */
    private fun causeOf(failure: Result<*>): Throwable =
        failure.exceptionOrNull() ?: IllegalStateException("the reminder cleanup failed")

    /** Stops the alarms of one task; a platform failure is a failure of the cancel half. */
    private suspend fun cancelAlarms(
        taskId: TaskId,
        userId: UserId,
    ): Result<ReminderCancelOutcome> = runCatchingCancellable { scheduler.cancelByTask(taskId, userId) }

    /**
     * Deletes the reminder rows of one task; a repository failure is a failure of the rows half.
     *
     * The repository answers with a `Result` of its own: the outer one says the call
     * itself failed, the inner one says the deletion failed. Both are the same answer for
     * the caller — the rows are still there.
     *
     * A cancellation that arrives **inside** the repository's answer is still a
     * cancellation. The outer catch only sees what the call throws; a repository that
     * hands back `Result.failure(CancellationException)` has said that the coroutine is
     * gone, and treating that as an ordinary cleanup failure would let the batch carry
     * on with a coroutine that nobody is waiting for any more. So the inner failure is
     * unwrapped and a cancellation in it is rethrown.
     */
    private suspend fun deleteRows(taskId: TaskId): Result<Unit> {
        val call = runCatchingCancellable { reminderRepo.deleteByTask(taskId) }
        val thrown = call.exceptionOrNull()
        if (thrown != null) return Result.failure(thrown)
        val answer =
            call.getOrNull()
                ?: return Result.failure(
                    IllegalStateException("the reminder rows could not be deleted"),
                )
        val inner = answer.exceptionOrNull()
        if (inner is CancellationException) throw inner
        return answer
    }
}

/**
 * Which half of a reminder cleanup failed.
 *
 * The two halves fail for different reasons and mean different things to a caller: the
 * platform would not stop the alarms, or the rows could not be deleted. A caller that
 * reports the failure to a user — or groups it under a machine-readable label — needs to
 * say which one it was.
 */
enum class ReminderCleanupStage {
    /** The platform did not stop the alarms: the call failed or the platform refused. */
    Cancel,

    /** The reminder rows could not be deleted. */
    Rows,
}

/**
 * A cleanup that failed, and the half that failed.
 *
 * The cause is the original failure — the platform's own exception, or the repository's
 * — so a caller that reports it reports what actually went wrong and not this wrapper.
 */
class ReminderCleanupFailedException(val stage: ReminderCleanupStage, cause: Throwable) : RuntimeException(cause)
