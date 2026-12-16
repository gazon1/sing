package com.singularity.todo.feature.agenda.presentation.viewmodel

import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.feature.reminders.ReminderCancelOutcome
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
 * The three writes are one critical section under the shared
 * [com.singularity.todo.feature.reminders.ReminderMutationCoordinator]: the cleanup
 * and the task write happen together, so a calendar sync cannot slip a reminder for
 * this task in between them, and so the delete cannot interleave with a sync that is
 * moving this task's reminders right now.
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
        val cleanup = cleanupRemindersUnderLock(taskId)
        if (cleanup != null) return cleanup

        val deleted = deps.taskRepo.softDelete(taskId)
        if (deleted.isFailure) {
            return AgendaDeleteOutcome.Failed(
                deleted.exceptionOrNull() ?: IllegalStateException("delete failed"),
                SOFT_DELETE_FAILED,
                "Delete failed",
            )
        }
        return AgendaDeleteOutcome.Deleted
    }

    /**
     * Removes the reminders of every selected task and then the tasks themselves,
     * under one lock.
     *
     * The alarms are stopped and the rows are deleted for every task before the
     * first task row is touched; a cleanup that fails stops the delete, so a task
     * that is gone while its reminder rows are still there is never produced.
     */
    suspend fun bulkDelete(ids: List<TaskId>): AgendaDeleteOutcome {
        ids.forEach { id ->
            val cleanup = cleanupRemindersUnderLock(id)
            if (cleanup != null) return cleanup
        }

        val deleted = deps.taskMutations.bulkDelete(ids)
        if (deleted.isFailure) {
            return AgendaDeleteOutcome.Failed(
                deleted.exceptionOrNull() ?: IllegalStateException("bulk delete failed"),
                BULK_DELETE_FAILED,
                deleted.exceptionOrNull()?.message ?: "Delete failed",
            )
        }
        return AgendaDeleteOutcome.Deleted
    }

    /**
     * Stops the alarms of a task's reminders and deletes their rows.
     *
     * Returns the failure that stopped it, or `null` when the reminders are gone.
     */
    private suspend fun cleanupRemindersUnderLock(taskId: TaskId): AgendaDeleteOutcome.Failed? {
        // `runCatchingCancellable` rather than a try/catch: cancellation must still
        // propagate, and it hands back a Result, which is what the rest of this
        // feature already speaks.
        val cancelOutcome =
            runCatchingCancellable {
                deps.reminderScheduler.cancelByTask(taskId, deps.currentUser.scopedUserId.value)
            }.getOrElse {
                return AgendaDeleteOutcome.Failed(
                    it,
                    CANCEL_REMINDERS_FAILED,
                    "Could not delete — its reminder is still scheduled",
                )
            }
        if (cancelOutcome is ReminderCancelOutcome.Unconfirmed) {
            // The alarm could not be confirmed stopped, but the delete still goes ahead:
            // the reminder row goes with the task, and a stale unit that fires afterwards
            // finds no row and shows nothing. Blocking the delete here would make the
            // task undeletable for as long as the systemd user manager is unreachable.
            deps.logger.w {
                "Task $taskId deleted while its reminder alarm could not be confirmed " +
                    "stopped: ${cancelOutcome.reason}"
            }
        }

        // The repository answers with a `Result` of its own: the outer one says the
        // call itself failed, the inner one says the deletion failed. Both are the
        // same answer for the caller — the rows are still there.
        val rows =
            runCatchingCancellable { deps.reminderRepo.deleteByTask(taskId) }.getOrElse {
                return AgendaDeleteOutcome.Failed(
                    it,
                    REMINDER_CLEANUP_FAILED,
                    "Could not delete — its reminder could not be removed",
                )
            }
        if (rows.isFailure) {
            return AgendaDeleteOutcome.Failed(
                rows.exceptionOrNull() ?: IllegalStateException("reminder cleanup failed"),
                REMINDER_CLEANUP_FAILED,
                "Could not delete — its reminder could not be removed",
            )
        }
        return null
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
