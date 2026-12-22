package com.singularity.todo.feature.reminders

import co.touchlab.kermit.Logger
import com.singularity.todo.core.database.UnitOfWork
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.reminders.domain.port.ReminderRepository
import com.singularity.todo.feature.tasks.domain.model.TaskId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/**
 * Removes a task's reminders together with the task itself.
 *
 * ## Why this is a collaborator and not a call at every site
 *
 * A task leaving the active lists is two database writes that have to commit together:
 * delete the reminder rows and write the task row (soft-delete, archive, bulk delete).
 * `TaskRepository.softDelete` touches the **task** row and nothing else, so a delete that
 * only wrote the task row left the reminders behind — armed, deliverable, and attached to a
 * task the user can no longer see.
 *
 * The rule that decides what may fail is the same everywhere, and it is not obvious:
 *
 * - The reminder-row delete and the task write run in **one database transaction** through
 *   [UnitOfWork]. Either both commit or both roll back. If the task write fails, the reminder
 *   rows are restored and the task stays where the user can try again, together with its
 *   reminders; no alarm was cancelled before the commit.
 * - The OS alarm is an **external side effect**, not a database write. It cannot be enrolled in
 *   the transaction, so it is cancelled only **after the transaction commits**. An
 *   unconfirmed or failed cancellation is logged: the row is already gone, so an alarm that
 *   still fires finds no owner-scoped row and shows nothing. Blocking the delete on an
 *   unreachable scheduler would leave the task undeletable while the platform is down, which
 *   is the worse outcome.
 *
 * Two implementations of one destructive step are two contracts, and they drift. So the
 * rule lives here, and every owner of a delete — the task detail screen, the project screen,
 * the proposal dispatch, the seed writer, the agenda bulk path — goes through it.
 *
 * ## The order, and why the alarm moves after the commit
 *
 * The old order stopped the alarms, deleted the rows, then wrote the task, all under one lock
 * but with no database transaction. A failure of the task write after the rows were deleted
 * left an active task with no reminders and no alarm. The order is now:
 *
 * 1. Under the shared [ReminderMutationCoordinator] lock, read the reminders that will be
 *    removed. Their ids are needed after the commit: the scheduler's `cancelByTask` enumerates
 *    the rows, and once the transaction commits those rows are gone.
 * 2. In one [UnitOfWork] transaction, delete the reminder rows and run the task [write].
 * 3. After the transaction commits, cancel the corresponding alarms, still under the same
 *    coordinator lock. A cancellation that cannot be confirmed is logged, not raised.
 * 4. If the transaction rolls back, the task and its reminder rows stay together, and the
 *    post-commit cancellation never runs — the alarms were not destroyed before the commit.
 *
 * ## The critical section is a lock, not a transaction
 *
 * The coordinator serializes the coroutines of one process and, via the cross-process lock,
 * the separate `fire-reminder` process on Desktop. It is what keeps a calendar sync from
 * slipping a reminder in between the cleanup and the write, and what keeps a delivery from
 * firing in the window between the commit and the alarm cancellation. It is **not** a database
 * transaction: the atomicity of the rows comes from [UnitOfWork], and the external alarm
 * cancellation is deliberately outside that transaction. The two guarantees are different
 * things and are documented separately.
 *
 * A caller therefore must **not** take the lock itself: the coordinator is not reentrant, and a
 * `mutate` inside a `mutate` waits for itself forever.
 *
 * ## Cancellation around the commit
 *
 * A [CancellationException] is never swallowed. Before the commit — while the rows are being
 * deleted or the task [write] is running — cancellation aborts the transaction, the rows and
 * the task stay together, and no alarm is cancelled. After the commit, the deletion is durable
 * and the alarm cancellation is best-effort: the remaining alarms are still attempted, the
 * cancellation is remembered by the after-commit runner and rethrown once they are done, and
 * any alarm left armed is harmless because its row is gone.
 */
class TaskReminderCleanup(
    private val scheduler: ReminderScheduler,
    private val reminderRepo: ReminderRepository,
    private val unitOfWork: UnitOfWork,
    private val coordinator: ReminderMutationCoordinator,
    private val logger: Logger = Logger.withTag("TaskReminderCleanup"),
) {
    /**
     * Removes the reminders of one task and then runs [write], atomically in the database.
     *
     * [write] reports its own failure by throwing: the row deletes and the write are one
     * transaction, and the caller gets one answer — the task and its reminders were removed,
     * or they were not.
     */
    suspend fun <T> withRemindersRemoved(
        taskId: TaskId,
        userId: UserId,
        write: suspend () -> T,
    ): Result<T> = withRemindersRemoved(listOf(taskId), userId, write)

    /**
     * Removes the reminders of every task in [taskIds] and then runs [write], under one lock
     * and one database transaction.
     *
     * The batch is the right unit of work for a series: its reminders are deleted and the
     * archive/write that follows commits as one database operation, so a failure rolls the
     * whole batch back rather than archiving part of a series and leaving its reminders in an
     * arbitrary state. One lock covers the whole of it — a lock taken per task would leave a
     * window in which a reminder for a still-active member could be created between the
     * cleanup and the write.
     *
     * Alarm cancellation is not part of the transaction: it runs after the commit, one alarm
     * at a time, and a cancellation that could not be confirmed is logged rather than failing
     * an operation whose rows are already gone.
     */
    suspend fun <T> withRemindersRemoved(
        taskIds: List<TaskId>,
        userId: UserId,
        write: suspend () -> T,
    ): Result<T> =
        runCatchingCancellable {
            coordinator.mutate {
                removeAtomically(taskIds, userId, write)
            }
        }

    /**
     * Removes the reminders of every task [resolveTaskIds] returns and then runs [write],
     * under one lock and one database transaction.
     *
     * The list of tasks is read **inside** the lock, because the caller usually cannot know it
     * beforehand: the members of a series are whatever the repository lists now, and a list
     * read before the lock is a list that may already be stale when the lock is finally taken.
     * Resolving the list inside the lock is what closes the window in which a reminder for a
     * still-active member could be written between the cleanup and the write that follows it.
     *
     * [write] reports its own failure by throwing, exactly as in the other overloads: the
     * cleanup and the write are one transaction and the caller gets one answer.
     */
    suspend fun <T> withRemindersRemoved(
        userId: UserId,
        resolveTaskIds: suspend () -> List<TaskId>,
        write: suspend () -> T,
    ): Result<T> =
        runCatchingCancellable {
            coordinator.mutate {
                val taskIds = resolveTaskIds()
                removeAtomically(taskIds, userId, write)
            }
        }

    /**
     * The shared body of every overload: read the alarms to cancel, delete the rows and run
     * the task [write] in one transaction, and cancel the alarms only after the commit.
     */
    private suspend fun <T> removeAtomically(
        taskIds: List<TaskId>,
        userId: UserId,
        write: suspend () -> T,
    ): T {
        val alarms = readAlarms(taskIds, userId)

        // The registrar runs its actions only after the outermost transaction commits, and
        // never after a rollback. The alarm cancellation is therefore post-commit by
        // construction: a failed write or row delete throws out of the block, the transaction
        // rolls back, and the registered cancellation never runs.
        return unitOfWork.writeWithAfterCommit { afterCommit ->
            deleteRows(taskIds)
            val result = write()
            alarms.forEach { alarm ->
                afterCommit { cancelAlarm(alarm.id, alarm.userId) }
            }
            result
        }
    }

    /**
     * Reads the reminders of [taskIds] while the lock serializes every reminder owner.
     *
     * The ids are captured before the transaction because the post-commit cancellation has to
     * name alarms whose rows are already deleted: the scheduler's `cancelByTask` enumerates the
     * rows and would find nothing after the commit.
     *
     * A read failure is an enumeration problem, not a row-deletion problem: it is logged and
     * the affected tasks simply have no alarms explicitly cancelled. The rows are still
     * deleted and the task write still commits, and any alarm left behind is harmless because
     * its row is gone. A [CancellationException] is rethrown by [runCatchingCancellable] and
     * propagates rather than being logged.
     */
    private suspend fun readAlarms(
        taskIds: List<TaskId>,
        userId: UserId,
    ): List<Reminder> {
        val alarms = mutableListOf<Reminder>()
        taskIds.forEach { taskId ->
            val read = runCatchingCancellable { reminderRepo.watchByTask(taskId).first() }
            val failure = read.exceptionOrNull()
            if (failure != null) {
                logger.w(failure) {
                    "Could not read the reminders of task $taskId before its removal; its " +
                        "alarms will not be explicitly cancelled, but a stale alarm finds no row."
                }
                return@forEach
            }
            read
                .getOrNull()
                ?.filter { it.userId == userId }
                ?.let { alarms.addAll(it) }
        }
        return alarms
    }

    /**
     * Deletes the reminder rows of every task in [taskIds] inside the current transaction.
     *
     * The first failure aborts the loop and throws [ReminderCleanupFailedException], which
     * rolls the whole transaction back: the row deletes already issued and the task write that
     * follows commit together or not at all, so a batch never archives part of a series while
     * leaving its reminders in an arbitrary state.
     *
     * The repository answers with a `Result` of its own: the outer one says the call itself
     * failed, the inner one says the deletion failed. A cancellation that arrives **inside**
     * the repository's answer is still a cancellation — a repository that hands back
     * `Result.failure(CancellationException)` has said the coroutine is gone, so it is rethrown
     * rather than treated as an ordinary cleanup failure.
     */
    private suspend fun deleteRows(taskIds: List<TaskId>) {
        taskIds.forEach { taskId -> deleteRowsOf(taskId) }
    }

    /**
     * Deletes the reminder rows of one task, inside the current transaction.
     *
     * The call itself and the deletion it asked for are two failures, and they
     * are told apart by [deleteByTask]: the outer one is the call, the inner
     * one is the deletion. A cancellation that arrives inside the answer is
     * still a cancellation, so it is rethrown rather than reported as a
     * cleanup failure.
     */
    private suspend fun deleteRowsOf(taskId: TaskId) {
        val answer = deleteByTask(taskId)
        val innerFailure = answer.exceptionOrNull()
        if (innerFailure is CancellationException) throw innerFailure
        if (answer.isFailure) {
            throw ReminderCleanupFailedException(
                ReminderCleanupStage.Rows,
                innerFailure ?: IllegalStateException("the reminder rows could not be deleted"),
            )
        }
    }

    /**
     * Asks the repository to delete the rows of one task.
     *
     * @return the repository's own answer: it says the deletion failed, and
     *   the failure it carries is the one the caller reports.
     */
    private suspend fun deleteByTask(taskId: TaskId): Result<Unit> {
        val call = runCatchingCancellable { reminderRepo.deleteByTask(taskId) }
        val outerFailure = call.exceptionOrNull()
        if (outerFailure != null) {
            throw ReminderCleanupFailedException(ReminderCleanupStage.Rows, outerFailure)
        }
        return call.getOrNull()
            ?: throw ReminderCleanupFailedException(
                ReminderCleanupStage.Rows,
                IllegalStateException("the reminder rows could not be deleted"),
            )
    }

    /**
     * Cancels one alarm after the transaction that removed its row has committed.
     *
     * This is external side-effect work, not a database write: it cannot roll back, and it does
     * not fail the committed deletion. An ordinary failure — the platform refused the stop, or
     * the manager did not answer — is an unconfirmed cancellation and is logged. The alarm may
     * still be armed, but its row is gone, so a later fire finds no owner-scoped row and shows
     * nothing.
     *
     * A [CancellationException] is rethrown by [runCatchingCancellable] and leaves this action;
     * the after-commit runner remembers it, still runs the remaining alarm cancellations, and
     * rethrows it once they are done, so cancellation is never swallowed.
     */
    private suspend fun cancelAlarm(
        reminderId: ReminderId,
        userId: UserId,
    ) {
        val cancelled = runCatchingCancellable { scheduler.cancel(reminderId, userId) }
        val thrown = cancelled.exceptionOrNull()
        if (thrown != null) {
            logger.w(thrown) {
                "Reminder $reminderId was removed after commit while its alarm could not be " +
                    "stopped: ${thrown.message}"
            }
            return
        }
        val outcome = cancelled.getOrNull()
        if (outcome is ReminderCancelOutcome.Unconfirmed) {
            logger.w {
                "Reminder $reminderId was removed after commit while its alarm could not be " +
                    "confirmed stopped: ${outcome.reason}"
            }
        }
    }
}

/**
 * Which half of a reminder cleanup failed.
 *
 * The two halves fail for different reasons and mean different things to a caller: the
 * platform would not stop the alarms, or the rows could not be deleted. A caller that reports
 * the failure to a user — or groups it under a machine-readable label — needs to say which one
 * it was.
 */
enum class ReminderCleanupStage {
    /**
     * The platform did not stop the alarms: the call failed or the platform refused.
     *
     * Kept for the callers that map a stage onto a message, but no longer produced: alarm
     * cancellation runs after the commit and a cancellation that could not be confirmed — or
     * that failed outright — is logged, not thrown. The alarm it may leave behind has no row
     * to deliver, so the deletion stays committed.
     */
    Cancel,

    /** The reminder rows could not be deleted; the transaction rolls back and the task stays. */
    Rows,
}

/**
 * A cleanup that failed, and the half that failed.
 *
 * The cause is the original failure — the repository's own exception — so a caller that
 * reports it reports what actually went wrong and not this wrapper.
 */
class ReminderCleanupFailedException(val stage: ReminderCleanupStage, cause: Throwable) : RuntimeException(cause)
