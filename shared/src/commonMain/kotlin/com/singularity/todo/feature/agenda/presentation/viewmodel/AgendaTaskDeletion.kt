package com.singularity.todo.feature.agenda.presentation.viewmodel

import com.singularity.todo.feature.reminders.ReminderCleanupFailedException
import com.singularity.todo.feature.reminders.ReminderCleanupStage
import com.singularity.todo.feature.tasks.domain.model.TaskId

/**
 * The delete of a task — and of a selection of tasks — together with its reminders.
 *
 * ## Why this is its own class
 *
 * A delete is three writes that have to happen together: stop the alarms, delete the
 * reminder rows, write the task row. `TaskRepository.softDelete` touches the **task**
 * row and nothing else, so a delete that only wrote the task row left the reminders
 * behind — armed, deliverable, and attached to a task the user can no longer see in
 * the active lists. A reminder whose task is gone is a reminder the user can neither
 * see nor remove.
 *
 * ## Why the cleanup is somebody else's job
 *
 * The rule that decides what may fail on that way out — an unconfirmed cancellation does
 * not keep the rows, a failed row deletion does not write the task row — lives in
 * [com.singularity.todo.feature.reminders.TaskReminderCleanup], and so does the lock: the
 * cleanup and the task write happen together, under the shared
 * [com.singularity.todo.feature.reminders.ReminderMutationCoordinator], so a calendar sync
 * cannot slip a reminder for this task in between them, and so the delete cannot interleave
 * with a sync that is moving this task's reminders right now.
 *
 * This class used to do the cancellation and the row deletion itself, and to be told that
 * the lock was held by its caller. Two copies of the rule — and a lock held somewhere else
 * than the operation that needs it — is how the two drift apart. So the cleanup does the
 * work, and this class only says what the user is told when it fails.
 *
 * The class is a collaborator of the ViewModel rather than part of it: the ViewModel
 * keeps one handler per intent, and the destructive sequence — with its rules about
 * what may fail and what may not — is one thing with one owner.
 */
internal class AgendaTaskDeletion(private val deps: AgendaDeps) {
    /**
     * Removes the task's reminders and then the task, under one lock.
     *
     * The alarms are stopped first, so no alarm can fire while the rows are still
     * there; the rows are deleted anyway, because a row is what makes a stale alarm
     * harmless — a unit that fires afterwards finds no row and shows nothing.
     *
     * An **unconfirmed** cancellation is not a reason to keep the rows: the platform
     * did not confirm that the unit is stopped, but the row is gone either way, so the
     * alarm that may still be armed has nothing to deliver. Blocking the delete there
     * would make the task undeletable for as long as the platform's scheduler is
     * unreachable — which is the worse outcome, because it makes the cleanup
     * impossible rather than noisy.
     *
     * A **failed row deletion** is the opposite: the rows are what make the leftover
     * alarm harmless, so the task stays where the user can try again.
     */
    suspend fun delete(taskId: TaskId): AgendaDeleteOutcome {
        val userId = deps.currentUser.scopedUserId.value
        val result =
            deps.reminderCleanup.withRemindersRemoved(taskId, userId) {
                deps.taskRepo.softDelete(taskId).getOrThrow()
            }
        return result.fold(
            onSuccess = { AgendaDeleteOutcome.Deleted },
            onFailure = { error ->
                cleanupFailure(error)
                    ?: AgendaDeleteOutcome.Failed(
                        error,
                        SOFT_DELETE_FAILED,
                        "Delete failed",
                    )
            },
        )
    }

    /**
     * Removes the reminders of every selected task and then the tasks themselves,
     * under one lock.
     *
     * The alarms are stopped and the rows are deleted for every task before the
     * first task row is touched; a cleanup that fails stops the delete, so a task
     * that is gone while its reminder rows are still there is never produced.
     *
     * The lock is taken once for the whole batch, not once per task: the coordinator
     * is not reentrant, and a lock per task would leave a window in which a reminder
     * for a task that is still active could be created between the cleanup and the
     * delete.
     */
    suspend fun bulkDelete(ids: List<TaskId>): AgendaDeleteOutcome {
        val userId = deps.currentUser.scopedUserId.value
        val result =
            deps.reminderCleanup.withRemindersRemoved(ids, userId) {
                deps.taskMutations.bulkDelete(ids).getOrThrow()
            }
        return result.fold(
            onSuccess = { AgendaDeleteOutcome.Deleted },
            onFailure = { error ->
                cleanupFailure(error)
                    ?: AgendaDeleteOutcome.Failed(
                        error,
                        BULK_DELETE_FAILED,
                        error.message ?: "Delete failed",
                    )
            },
        )
    }

    /**
     * The failure of the cleanup itself, or `null` when the failure was the task write.
     *
     * The two halves of the cleanup fail for different reasons, and the user is told
     * different things about them: the platform would not stop the alarms, or the rows
     * could not be removed. The machine-readable label says the same, so the failure can
     * be counted apart from the failures of the task write itself.
     */
    private fun cleanupFailure(error: Throwable): AgendaDeleteOutcome.Failed? {
        val cleanup = error as? ReminderCleanupFailedException ?: return null
        val cause = cleanup.cause ?: cleanup
        return when (cleanup.stage) {
            ReminderCleanupStage.Cancel -> {
                AgendaDeleteOutcome.Failed(
                    cause,
                    CANCEL_REMINDERS_FAILED,
                    "Could not delete — its reminder is still scheduled",
                )
            }

            ReminderCleanupStage.Rows -> {
                AgendaDeleteOutcome.Failed(
                    cause,
                    REMINDER_CLEANUP_FAILED,
                    "Could not delete — its reminder could not be removed",
                )
            }
        }
    }

    companion object {
        // Machine-shaped grouping keys — these leave the device.
        private const val CANCEL_REMINDERS_FAILED = "agenda.cancel_reminders_failed"
        private const val REMINDER_CLEANUP_FAILED = "agenda.reminder_cleanup_failed"
        private const val SOFT_DELETE_FAILED = "agenda.soft_delete_failed"
        private const val BULK_DELETE_FAILED = "agenda.bulk_delete_failed"
    }
}

/**
 * How the removal of one task's reminders — and the task — ended.
 *
 * A failure carries the three things the caller needs: the error to report, the
 * label it is reported under, and the message the user reads. They differ per
 * failure — the platform would not stop the alarm, the rows could not be deleted,
 * or the task row itself could not be written — and each of them leaves the task in
 * place, where the user can try again.
 */
internal sealed interface AgendaDeleteOutcome {
    /** The reminders are gone and the task has left the active lists. */
    data object Deleted : AgendaDeleteOutcome

    /** The cleanup or the write failed; the task stays where the user can retry. */
    data class Failed(val error: Throwable, val label: String, val message: String) : AgendaDeleteOutcome
}
