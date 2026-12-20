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
 * - A cancellation that **failed outright** is the same case, and says even less: the
 *   platform's call did not come back with an answer at all. It is treated as an
 *   unconfirmed cancellation — the cause is logged — for the same reason. Blocking there
 *   would leave the task in the active lists **without** its reminders: a reminder the
 *   user asked to remove, gone anyway, and a task that cannot be deleted while the
 *   platform is unreachable.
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
 * A failed cleanup says which half failed — [ReminderCleanupStage.Rows] — because the
 * caller that reports the failure has to say what went wrong: the rows could not be
 * deleted, while the task stayed where the user can try again. The cause is the original
 * failure.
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
     * case — but only a failure of the **rows** keeps it from running: a cancellation that
     * could not be confirmed leaves an alarm that may still be armed, and an alarm without
     * a row has nothing to deliver, so the task may go with its reminders.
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
     * Only a failure of the **rows** is such a failure. A cancellation that could not be
     * confirmed — or that failed outright — is recorded in the log and nothing more: the
     * rows are deleted anyway, and the task goes with them. A task that stays behind must
     * keep its reminders, because a task whose reminders are gone is a reminder the user
     * asked to remove, removed without their task.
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
            cancelAlarms(taskId, userId)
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

    /**
     * Stops the alarms of one task. A cancellation that cannot be confirmed is not a
     * cleanup failure.
     *
     * Two ways the answer can be missing, and they mean the same thing here:
     *
     * - the platform answered that it could not confirm the alarm is stopped
     *   ([ReminderCancelOutcome.Unconfirmed]);
     * - the platform's call failed outright, and there is no answer at all.
     *
     * Both leave an alarm that **may** still be armed. The rows are deleted anyway, and the
     * task goes with them: an alarm that fires afterwards finds no row and shows nothing.
     * The cause is logged, because it is the one case where the platform and the database
     * may disagree — and the disagreement is what a diagnosis needs.
     *
     * Blocking the delete on either of them would be the worse outcome twice over: the task
     * would stay in the active lists **without** its reminders, and the cleanup would be
     * impossible for as long as the platform's scheduler is unreachable.
     *
     * A cancellation that arrives as a [CancellationException] is neither of those: the
     * coroutine that asked for the cleanup is gone, so the batch ends where it happens and
     * the answer propagates.
     */
    private suspend fun cancelAlarms(
        taskId: TaskId,
        userId: UserId,
    ) {
        val cancelled = runCatchingCancellable { scheduler.cancelByTask(taskId, userId) }
        val thrown = cancelled.exceptionOrNull()
        if (thrown != null) {
            logger.w(thrown) {
                "Task $taskId is being removed while its reminder alarm could not be " +
                    "stopped: ${thrown.message}"
            }
            return
        }
        val outcome = cancelled.getOrNull()
        if (outcome is ReminderCancelOutcome.Unconfirmed) {
            // The alarm may still be armed, but the row goes anyway: a stale unit that
            // fires afterwards finds no row and shows nothing. The fact is worth a log
            // line, because it is the one case where the platform and the database
            // disagree.
            logger.w {
                "Task $taskId is being removed while its reminder alarm could not " +
                    "be confirmed stopped: ${outcome.reason}"
            }
        }
    }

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
    /**
     * The platform did not stop the alarms: the call failed or the platform refused.
     *
     * Kept for the callers that map a stage onto a message, but no longer produced: a
     * cancellation that could not be confirmed — or that failed outright — is an
     * unconfirmed cancellation, and it does not stop the cleanup. The alarm it may leave
     * behind has no row to deliver, so the task goes with its reminders.
     */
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
