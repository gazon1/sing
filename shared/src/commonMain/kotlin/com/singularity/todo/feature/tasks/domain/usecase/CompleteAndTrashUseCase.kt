package com.singularity.todo.feature.tasks.domain.usecase

import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.reminders.ReminderScheduler
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.port.TaskRepository

/**
 * Finishing a task: closing it, and moving it to the trash.
 *
 * ## Why a finished task goes to the trash
 *
 * A closed task is not work any more. The lists the user reads are the lists
 * that answer "what is left to do", and a finished task sitting in one of them
 * is noise in the answer.
 *
 * The trash is where it goes, because the trash is already where a finished
 * task ends up: the refresh run archives the completed tasks in bulk (see
 * `CompletedTaskArchiver`), so a closed task leaves the lists on its own — at
 * the next refresh, which may be a long time after the user closed it. This
 * use case does the same move at the moment the task is closed, so the task
 * leaves the list at once, and it says which of the two happened, so the caller
 * can offer a way back.
 *
 * ## Why the trash is a write and not a filter
 *
 * Hiding a closed task in the list would be enough for the list, but the
 * finished task would still be in every other list, in the search, and in the
 * counts. The trash is one state that every read already understands: a task
 * with `archivedAt` is out of the way, and the refresh run puts it there too.
 *
 * ## The undo
 *
 * The undo puts the task back the way it was: out of the trash and open again.
 * Restoring it *closed* would put a finished task straight back into the list,
 * which is the state the move to the trash was meant to end.
 *
 * @param repo the task store.
 * @param reopen the rule of taking a task back into work.
 * @param reminders the alarms of the tasks that are removed from the lists.
 * @param currentUser the profile the task belongs to.
 */
class CompleteAndTrashUseCase(
    private val repo: TaskRepository,
    private val reopen: TaskReopenUseCase,
    private val reminders: ReminderScheduler,
    private val currentUser: ProfileAwareCurrentUser,
) {
    /**
     * What the close did.
     *
     * The three cases are three different promises to the user, and the caller
     * acts on each of them differently: a refused close asks a question, a
     * closed task offers a way back, and a trashed task offers the same way
     * back with the move to the trash to undo as well.
     */
    sealed interface Outcome {
        /** The task was closed and moved to the trash. */
        data class Trashed(val taskId: TaskId) : Outcome

        /**
         * The task was closed, but it stayed in the list: the move to the trash
         * did not happen.
         *
         * The undo still has something to reverse — the close — so the caller
         * offers it as it offers the undo of a delete.
         *
         * @param problem why the move to the trash did not happen, when it is
         *   known. The caller reports it: a close the user cannot undo silently
         *   is a close that looks like a delete that did not happen.
         */
        data class Closed(val taskId: TaskId, val problem: Throwable? = null) : Outcome

        /** The close was refused: a prerequisite is still open. Nothing was written. */
        data object Refused : Outcome
    }

    /**
     * Closes the task and moves it to the trash.
     *
     * ## The order
     *
     * The close comes first, because it is the write that can be refused: a
     * task whose prerequisite is still open is not closed, and nothing is
     * written for it.
     *
     * The alarm is cancelled before the move to the trash, and a cancellation
     * that fails stops the move. The invariant that buys is the one the delete
     * path already keeps: an alarm never outlives the task it belongs to. A
     * task in the trash with a live alarm is a notification about work the
     * user cannot see, and it arrives with no way to act on it.
     *
     * @param taskId the task to close.
     * @param force close even while a prerequisite is open. The caller passes
     *   `true` only after the user has confirmed.
     */
    suspend fun complete(
        taskId: TaskId,
        force: Boolean = false,
    ): Result<Outcome> =
        runCatchingCancellable {
            val closed = repo.complete(taskId, force).getOrThrow()
            if (!closed) return@runCatchingCancellable Outcome.Refused
            val trashed = trash(taskId)
            if (trashed.isSuccess) {
                Outcome.Trashed(taskId)
            } else {
                Outcome.Closed(taskId, trashed.exceptionOrNull())
            }
        }

    /**
     * Moves a closed task to the trash.
     *
     * The second half of [complete], for the callers that have already closed
     * the task: a bulk close writes the close for the whole selection at once,
     * and the move to the trash follows it.
     *
     * ## The order
     *
     * The alarm is cancelled before the move, and a cancellation that fails
     * stops the move. The invariant that buys is the one the delete path already
     * keeps: an alarm never outlives the task it belongs to. A task in the trash
     * with a live alarm is a notification about work the user cannot see, and it
     * arrives with no way to act on it.
     */
    suspend fun trash(taskId: TaskId): Result<Unit> =
        runCatchingCancellable {
            reminders.cancelByTask(taskId, currentUser.scopedUserId.value)
            repo.softDelete(taskId).getOrThrow()
        }

    /**
     * Puts the task back the way it was before the close.
     *
     * @param taskId the task to put back.
     * @param trashed whether the task is in the trash. A task that stayed in the
     *   list is only opened again — there is nothing to take out of the trash.
     */
    suspend fun undo(
        taskId: TaskId,
        trashed: Boolean,
    ): Result<Unit> =
        runCatchingCancellable {
            if (trashed) {
                repo.restore(taskId).getOrThrow()
            }
            reopen.reopen(taskId).getOrThrow()
        }
}
