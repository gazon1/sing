package com.singularity.todo.feature.agenda.presentation.viewmodel

import com.singularity.todo.feature.tasks.domain.logic.Blocking
import com.singularity.todo.feature.tasks.domain.model.BlockedCloseRequest
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.usecase.CompleteAndTrashUseCase
import kotlinx.collections.immutable.toImmutableList

/**
 * Closing a task in the agenda.
 *
 * A closed task leaves the list at once: the trash is where a finished task
 * belongs, and the refresh run puts it there too — but the refresh run runs
 * later, and the list the user is reading is the one that has to answer "what
 * is left to do" now.
 *
 * The offer of recovery follows the write, never the other way round: an
 * affordance of recovery for a close that did not happen is worse than no
 * affordance at all. See the `undoable-delete` contract.
 *
 * @param completeAndTrash the write: close the task and move it to the trash.
 * @param undoWindow the offer the screen's snackbar is driven by.
 * @param shownTasks the tasks the agenda is showing — the list the blockers of a
 *   refused close are read from.
 * @param onBlockedClose the close was refused until the user confirms.
 * @param onFailure a write failed.
 */
class AgendaCompletion(
    private val completeAndTrash: CompleteAndTrashUseCase,
    private val undoWindow: AgendaUndoWindow,
    private val shownTasks: () -> List<Task>,
    private val onBlockedClose: (BlockedCloseRequest) -> Unit,
    private val onFailure: suspend (Throwable, String) -> Unit,
    private val onBulkFailure: suspend (Throwable, String) -> Unit,
) {
    /**
     * Closes the task and moves it to the trash, then offers the way back.
     *
     * @param task the task to close.
     * @param force close even while a prerequisite is open. The caller passes
     *   `true` only after the user has confirmed.
     */
    suspend fun close(
        task: Task,
        force: Boolean = false,
    ) {
        val outcome =
            completeAndTrash.complete(task.id, force).getOrElse {
                onFailure(it, "Could not update task")
                return
            }
        when (outcome) {
            is CompleteAndTrashUseCase.Outcome.Refused -> {
                askAboutBlockers(task)
            }

            is CompleteAndTrashUseCase.Outcome.Trashed -> {
                undoWindow.offer(
                    PendingUndo.Completed(listOf(task.id), task.title, trashed = true),
                )
            }

            is CompleteAndTrashUseCase.Outcome.Closed -> {
                // The task is closed but it stayed in the list: the move to the
                // trash did not happen. The user is told, and the undo still has
                // the close to reverse.
                outcome.problem?.let { onFailure(it, "Could not move the task to the trash") }
                undoWindow.offer(
                    PendingUndo.Completed(listOf(task.id), task.title, trashed = false),
                )
            }
        }
    }

    /**
     * Moves the closed tasks to the trash and offers the undo for them.
     *
     * A bulk close closes the whole selection at once, and the tasks leave the
     * list the same way a single close makes them leave: into the trash. The
     * offer covers the tasks that made it — a task that did not is still in the
     * list, closed, and the failure is reported for it.
     *
     * @param ids the tasks that were closed.
     */
    suspend fun closeAll(ids: List<TaskId>) {
        val trashed = mutableListOf<TaskId>()
        ids.forEach { id ->
            completeAndTrash
                .trash(id)
                .onSuccess { trashed += id }
                .onFailure { onBulkFailure(it, "Could not move the task to the trash") }
        }
        if (trashed.isEmpty()) return
        undoWindow.offer(PendingUndo.Completed(trashed, taskCountLabel(trashed.size), trashed = true))
    }

    /**
     * Asks the question a refused close has to ask.
     *
     * The write refused, so nothing was written. The question names the tasks in
     * the way — and when the list says nothing is in the way, the two disagree,
     * so nothing is claimed and the failure is reported instead.
     */
    private suspend fun askAboutBlockers(task: Task) {
        val blockers = Blocking.activeBlockers(task, shownTasks())
        if (blockers.isEmpty()) {
            // The write refused but the list says nothing is in the way —
            // the two disagree, so nothing is claimed.
            reportRefusalWithoutBlocker()
            return
        }
        onBlockedClose(
            BlockedCloseRequest(
                taskId = task.id,
                taskTitle = task.title,
                blockerTitles = blockers.map { it.title }.toImmutableList(),
            ),
        )
    }

    /**
     * The write refused and the list does not say why. The two disagree, so
     * nothing is claimed and the disagreement is reported.
     */
    private suspend fun reportRefusalWithoutBlocker() {
        onFailure(
            IllegalStateException("The completion was refused and no blocker is known"),
            "Could not update task",
        )
    }
}
