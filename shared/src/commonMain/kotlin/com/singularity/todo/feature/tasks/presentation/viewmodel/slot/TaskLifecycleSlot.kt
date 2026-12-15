package com.singularity.todo.feature.tasks.presentation.viewmodel.slot

import com.singularity.todo.core.ui.featureSlot.FeatureSlot
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskCoreDeps
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskSchedulingDeps
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import com.singularity.todo.feature.tasks.domain.state.TaskLifecycleIntent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Soft delete, archive, and undo-restore.
 *
 * Deleting and archiving are the same repository call with different follow-up: delete
 * keeps a snapshot so the undo action can restore it and emits an undo event, archive
 * navigates away without offering a way back. Splitting them into two intents keeps that
 * difference explicit at the call site instead of hiding it behind a flag.
 *
 * A deleted task's reminders are removed first — the alarm stopped and the row deleted.
 * Leaving the alarm scheduled would make it fire for a task the user can no longer see,
 * and leaving the row behind would leave a reminder nobody can remove. Archiving is the
 * same step for the same reason: both are the task leaving the active lists. A series is
 * the same step once more: `archiveSeries` archives task rows and knows nothing about
 * reminders, so the reminders of every member are removed before the series goes.
 *
 * The undo puts the tasks back and **not** the reminders: the reminders were removed on
 * purpose, and re-arming them silently would be a promise nobody asked for. A restored
 * task is a task without a reminder until the user sets one again.
 *
 * [TaskLifecycleState.recentlyDeleted] is deliberately not part of the screen's assembled
 * state — nothing renders it, and keeping it out means a delete does not recompute the
 * whole `TaskDetailUi`.
 */
class TaskLifecycleSlot(
    private val core: TaskCoreDeps,
    private val scheduling: TaskSchedulingDeps,
    private val scope: CoroutineScope,
    private val taskFlow: StateFlow<Task?>,
    private val onError: (String) -> Unit,
    private val onUndoDelete: (Task) -> Unit,
    private val onUndoArchive: (Task) -> Unit = {},
    private val onUndoDeleteSeries: (List<TaskId>) -> Unit,
    private val onNavigateBack: () -> Unit,
    private val onSaved: (String) -> Unit,
) : FeatureSlot<TaskLifecycleState, TaskLifecycleIntent> {
    private val _state = MutableStateFlow(TaskLifecycleState())
    override val state: StateFlow<TaskLifecycleState> = _state.asStateFlow()

    override fun onIntent(intent: TaskLifecycleIntent) {
        when (intent) {
            TaskDetailIntent.Domain.Delete -> delete()
            TaskDetailIntent.Domain.Archive -> archive()
            TaskDetailIntent.Domain.Restore -> restore()
            TaskDetailIntent.Domain.Unarchive -> unarchive()
            TaskDetailIntent.Domain.DeleteSeries -> deleteSeries()
            is TaskDetailIntent.Domain.RestoreSeries -> restoreSeries(intent.taskIds)
        }
    }

    private fun delete() =
        scope.launch {
            val task = taskFlow.value ?: return@launch
            _state.update { it.copy(recentlyDeleted = task) }
            // One critical section: the reminders go, and the task leaves the active
            // lists, without another owner able to slip a reminder in between. The lock
            // is released before the callbacks below, so nothing that reports to the UI
            // runs while it is held.
            val result =
                scheduling.reminderMutationCoordinator.mutate {
                    val removed = removeRemindersUnderLock(listOf(task))
                    val cleanupError = removed.exceptionOrNull()
                    if (cleanupError != null) {
                        Result.failure(cleanupError)
                    } else {
                        core.taskRepo.softDelete(task.id)
                    }
                }
            result
                .onSuccess { onUndoDelete(task) }
                .onFailure {
                    // The task stays: a task that is gone while its reminder row is still
                    // there is a reminder the user cannot see and cannot remove, and an
                    // armed alarm that can still deliver it. Failing the deletion instead
                    // leaves the task in place, where the user can try again.
                    _state.update { it.copy(recentlyDeleted = null) }
                    onError("Delete failed")
                }
        }

    private fun archive() =
        scope.launch {
            val task = taskFlow.value ?: return@launch
            _state.update { it.copy(recentlyDeleted = task) }
            val result =
                scheduling.reminderMutationCoordinator.mutate {
                    val removed = removeRemindersUnderLock(listOf(task))
                    val cleanupError = removed.exceptionOrNull()
                    if (cleanupError != null) {
                        Result.failure(cleanupError)
                    } else {
                        core.taskRepo.softDelete(task.id)
                    }
                }
            result
                .onSuccess { onUndoArchive(task) }
                .onFailure {
                    _state.update { it.copy(recentlyDeleted = null) }
                    onError("Archive failed")
                }
        }

    private fun restore() =
        scope.launch {
            val task = _state.value.recentlyDeleted ?: return@launch
            core.taskRepo
                .restore(task.id)
                .onSuccess {
                    _state.update { it.copy(recentlyDeleted = null) }
                    onSaved("Task restored")
                }.onFailure {
                    // Keep the snapshot alive: the user saw the undo toast dismissed and the
                    // error dialog will also auto-dismiss. If we clear the snapshot now, the
                    // next snackbar auto-dismiss removes the only safety net and the task is
                    // silently lost. Keeping it gives the user a chance to retry once the
                    // server recovers.
                    onError("Restore failed")
                }
        }

    /**
     * Archives every occurrence of the series, and offers to put them back.
     *
     * A series is several dates of one work, and the work is not something the
     * user throws away by accident — so the undo is not a confirmation dialog
     * with a list of dates to read: it is a way back, offered right after the
     * deletion, with the number of dates the user is about to lose.
     *
     * The screen does not navigate away here: the toast that carries the offer
     * lives in this screen, so leaving before the toast has been seen would
     * take the way back with it. The screen leaves when the offer is declined —
     * the screen decides that, because it is the one that knows how the toast is
     * hosted.
     */
    private fun deleteSeries() =
        scope.launch {
            val task = taskFlow.value ?: return@launch
            val seriesId = task.seriesId ?: return@launch
            // The series' reminders go with it, exactly as one task's do.
            //
            // `archiveSeries` archives the members through the task dao, and the task
            // dao knows nothing about reminders: it soft-deletes task rows. So the
            // reminders of a series used to survive the archive — armed, deliverable, and
            // attached to tasks the user can no longer see in the active lists. The
            // cleanup therefore happens here, before the archive, for every member as
            // the repository lists them now.
            //
            // A failed cleanup stops the archive: a series that went away while its
            // reminders stayed behind is a set of reminders the user can neither see
            // nor remove.
            //
            // The members are read, the reminders are cleaned and the archive is written
            // under one lock, without a gap between them: a reminder created for a member
            // that is still active — by the reminder sheet, by a calendar sync — would
            // otherwise land between the cleanup and the archive and outlive the series.
            val result =
                scheduling.reminderMutationCoordinator.mutate {
                    val members = core.taskRepo.seriesMembers(seriesId)
                    val removed = removeRemindersUnderLock(members)
                    val cleanupError = removed.exceptionOrNull()
                    if (cleanupError != null) {
                        Result.failure(cleanupError)
                    } else {
                        core.taskRepo.archiveSeries(seriesId)
                    }
                }
            result
                .onSuccess { ids ->
                    onUndoDeleteSeries(ids)
                }.onFailure { onError("Failed to delete the series") }
        }

    /**
     * Puts back the occurrences of a series that was deleted.
     *
     * Every id is restored on its own: one that cannot be restored is reported
     * and the others still come back, because a partly restored series is
     * better than a series that stayed in the trash.
     *
     * The reminders are not restored with the tasks: they were removed when the series
     * was archived, and a restore that silently re-armed them would deliver
     * notifications for occurrences the user has already been reminded about. The
     * restored series has no reminders until the user sets them again.
     */
    private fun restoreSeries(taskIds: List<TaskId>) =
        scope.launch {
            if (taskIds.isEmpty()) return@launch
            var restored = 0
            var failed = false
            taskIds.forEach { id ->
                core.taskRepo
                    .restore(id)
                    .onSuccess { restored++ }
                    .onFailure { failed = true }
            }
            if (restored > 0) onSaved("Series restored")
            if (failed) onError("Restore failed")
        }

    /**
     * Un-trashes the task this screen is open on — the action behind "Восстановить"
     * when the detail screen was reached from the Archive screen. Unlike [restore]
     * there is no recently-deleted snapshot to consult: the write targets
     * [taskFlow]'s task directly, and success pops back to the list it came from.
     */
    private fun unarchive() =
        scope.launch {
            val task = taskFlow.value ?: return@launch
            core.taskRepo
                .restore(task.id)
                .onSuccess {
                    onSaved("Task restored")
                    onNavigateBack()
                }.onFailure { onError("Restore failed") }
        }

    /**
     * Removes the task's reminders: the alarms first, then the rows.
     *
     * Both halves, and the order matters. The alarm is stopped first, so no alarm can
     * fire while the rows are still there. The rows are deleted anyway, because a row is
     * what makes a stale alarm harmless — a unit that fires afterwards finds no row and
     * shows nothing — and a reminder the user asked to remove must not stay armed and able
     * to deliver again.
     *
     * An **unconfirmed** cancellation is not a reason to keep the rows: the platform did
     * not confirm that the unit is stopped, but the row is gone either way, so the alarm
     * that may still be armed has nothing to deliver. Failing the deletion here instead
     * would leave the user unable to remove a task while the platform's scheduler is
     * unreachable — which is the worse outcome, because it makes the cleanup
     * impossible rather than noisy.
     *
     * A **failed row deletion** is the opposite: the rows are what make the leftover alarm
     * harmless, so a failure there is reported and the task is left alone. A task that is
     * gone while its reminder row is still there is a reminder the user cannot see and
     * cannot remove, and an armed alarm that can still deliver it.
     *
     * The whole thing is one critical section under the shared reminder lock, so a
     * calendar sync that is moving this task's reminders right now cannot re-arm an alarm
     * for a task that is being deleted: the two would interleave, and the alarm the sync
     * armed would outlive the task.
     *
     * The critical section does not end with the cleanup: it ends with the task leaving
     * the active lists. A cleanup that released the lock before the soft delete would
     * leave a window in which another owner — the reminder sheet on the same screen, a
     * calendar sync — could write a reminder for a task that is on its way out, and that
     * reminder would outlive the task. The lock is therefore taken by the caller and held
     * across the cleanup *and* the write; see [removeRemindersUnderLock].
     *
     * Deleting and archiving are the same path, and they are the same path on purpose:
     * both are the task leaving the active lists, and an alarm that outlives either of
     * them fires for a task the user can no longer see there. Two implementations of one
     * destructive lifecycle step are two contracts, and they drift.
     *
     * The helper takes the reminders of several tasks in one go, under one
     * [ReminderMutationCoordinator] block and not one per task: the lock is not
     * reentrant, so a nested `mutate` would wait for itself forever. The batch is also the
     * right unit of work — a series is archived in one transaction, and its reminders are
     * cleaned in one step with it.
     *
     * **The caller holds the lock.** The helper does not take it: the coordinator is not
     * reentrant, so a `mutate` inside a `mutate` would wait for itself forever. The
     * caller takes the lock once and keeps it across the cleanup *and* the write that
     * follows it — that is the whole point of the arrangement, and it is why the helper
     * cannot take the lock itself.
     *
     * Every member is attempted even when one of them fails: the cleanup that can be done
     * is done, and the first failure is what is reported. The series is not archived in
     * that case — see [deleteSeries].
     */
    private suspend fun removeRemindersUnderLock(tasks: List<Task>): Result<Unit> {
        if (tasks.isEmpty()) return Result.success(Unit)
        val userId = core.taskRepo.currentUserId()
        var failure: Result<Unit> = Result.success(Unit)
        tasks.forEach { task ->
            scheduling.reminderScheduler.cancelByTask(task.id, userId)
            val deleted = scheduling.reminderRepo.deleteByTask(task.id)
            if (deleted.isFailure) failure = deleted
        }
        return failure
    }
}
