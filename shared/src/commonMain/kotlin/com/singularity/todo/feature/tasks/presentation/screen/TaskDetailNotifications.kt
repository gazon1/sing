package com.singularity.todo.feature.tasks.presentation.screen

import com.singularity.todo.core.ui.components.Notification
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import com.singularity.todo.feature.tasks.domain.state.TaskDetailUiEvent
import org.jetbrains.compose.resources.ResourceEnvironment
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.getString
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.date_count
import singularity_todo.shared.generated.resources.item_deleted
import singularity_todo.shared.generated.resources.series_deleted
import singularity_todo.shared.generated.resources.subtask_deleted
import singularity_todo.shared.generated.resources.tag_removed
import singularity_todo.shared.generated.resources.task_archived
import singularity_todo.shared.generated.resources.task_deleted
import singularity_todo.shared.generated.resources.undo

/**
 * The undo offer an event means, or null when the event means no such offer.
 *
 * Every undo is the same shape — a title, the word "Undo" and what the undo does —
 * so the offer is built here and the screen only carries it to the notification host.
 *
 * The words are read in [environment], the environment the screen is drawn in: the
 * toast is part of the screen, and a screen that says its dates in Russian must not
 * offer its way back in English. The environment is an argument rather than something
 * this function reads for itself, because the event arrives outside any composition —
 * the screen that owns the event passes the environment it is in.
 *
 * The count in the series offer is a plural resource, not a hand-written branch:
 * Russian says "2 даты" and "5 дат", and the rule that decides which of those a
 * count takes is the resource's, not this file's.
 *
 * @param onRestore what the undo does — the intent the event is undone with.
 * @param onDeclined what happens when the offer is let go of.
 */
suspend fun TaskDetailUiEvent.toUndoNotification(
    environment: ResourceEnvironment,
    onRestore: (TaskDetailIntent.Domain) -> Unit,
    onDeclined: () -> Unit,
): Notification.Undo? =
    when (this) {
        is TaskDetailUiEvent.UndoDelete -> {
            Notification.Undo(
                title = getString(environment, Res.string.task_deleted),
                actionLabel = getString(environment, Res.string.undo),
                onAction = { onRestore(TaskDetailIntent.Domain.Restore) },
            )
        }

        is TaskDetailUiEvent.UndoArchive -> {
            Notification.Undo(
                title = getString(environment, Res.string.task_archived),
                actionLabel = getString(environment, Res.string.undo),
                onAction = { onRestore(TaskDetailIntent.Domain.Restore) },
                onDeclined = onDeclined,
            )
        }

        is TaskDetailUiEvent.UndoRemoveTag -> {
            Notification.Undo(
                title = getString(environment, Res.string.tag_removed, tagName),
                actionLabel = getString(environment, Res.string.undo),
                onAction = { onRestore(TaskDetailIntent.Domain.RestoreTag(tagId)) },
            )
        }

        is TaskDetailUiEvent.UndoDeleteChecklistItem -> {
            Notification.Undo(
                title = getString(environment, Res.string.item_deleted),
                actionLabel = getString(environment, Res.string.undo),
                onAction = { onRestore(TaskDetailIntent.Domain.RestoreChecklistItem(item)) },
            )
        }

        is TaskDetailUiEvent.UndoDeleteSubtask -> {
            Notification.Undo(
                title = getString(environment, Res.string.subtask_deleted, title),
                actionLabel = getString(environment, Res.string.undo),
                onAction = { onRestore(TaskDetailIntent.Domain.RestoreSubtask(taskId)) },
            )
        }

        // The screen leaves when the offer is declined — not before it is made.
        // The toast lives in this screen's composition, so a navigation that
        // came first would destroy the very offer it was supposed to accompany:
        // the user would see the series archived and no way back.
        is TaskDetailUiEvent.UndoDeleteSeries -> {
            Notification.Undo(
                title =
                    getString(environment, Res.string.series_deleted) +
                        " · " +
                        getPluralString(environment, Res.plurals.date_count, dates, dates),
                actionLabel = getString(environment, Res.string.undo),
                onAction = { onRestore(TaskDetailIntent.Domain.RestoreSeries(taskIds)) },
                onDeclined = onDeclined,
            )
        }

        // The events that mean no undo offer. They are spelled out rather
        // than caught by an `else`, so a new event has to say what the offer
        // it means is.
        is TaskDetailUiEvent.Error,
        is TaskDetailUiEvent.Saved,
        is TaskDetailUiEvent.ShareFinished,
        TaskDetailUiEvent.SavedPulse,
        TaskDetailUiEvent.NavigateBack,
        -> {
            null
        }
    }
