package com.singularity.todo.feature.tasks.presentation.commands

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.singularity.todo.core.commands.AppCommand
import com.singularity.todo.core.commands.CommandAction
import com.singularity.todo.core.commands.CommandId
import com.singularity.todo.core.commands.CommandShortcut
import com.singularity.todo.core.commands.PublishCommands
import com.singularity.todo.core.ui.components.OverlayState
import com.singularity.todo.feature.tasks.domain.state.ScheduleChange
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import com.singularity.todo.feature.tasks.domain.state.TaskEditorSheet
import com.singularity.todo.feature.tasks.presentation.state.TaskDetailUiState
import com.singularity.todo.feature.tasks.presentation.viewmodel.TaskDetailCoordinator
import kotlinx.collections.immutable.toImmutableList
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus
import org.jetbrains.compose.resources.stringResource
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.command_task_complete
import singularity_todo.shared.generated.resources.command_task_delete
import singularity_todo.shared.generated.resources.command_task_edit_title
import singularity_todo.shared.generated.resources.command_task_priority
import singularity_todo.shared.generated.resources.command_task_reopen
import singularity_todo.shared.generated.resources.command_task_schedule_open
import singularity_todo.shared.generated.resources.command_task_schedule_today
import singularity_todo.shared.generated.resources.command_task_schedule_tomorrow

/**
 * The commands of the task on screen.
 *
 * The task detail screen is where one task is the subject, and it is therefore
 * where the task commands live: the screen publishes them, and every adapter
 * that can run a command — the keyboard, the palette — runs the same ones.
 *
 * Nothing here writes a task. Every command is an intent the coordinator
 * already understands, or a sheet the screen already opens:
 *
 * - completing a task goes through the completion slot, so a task whose
 *   prerequisites are still open still asks before it closes;
 * - scheduling goes through the schedule slot, so a change of the due date is
 *   written the way the editor writes it;
 * - deleting goes through the lifecycle slot, so the undo offer comes with it;
 * - the date and the priority are opened as the sheets the editor opens.
 *
 * The availability of every command is read from the coordinator at the moment
 * it is asked, not from the state the screen had when the command was built:
 * a command that acts on a task that is no longer on screen must not run.
 *
 * @param state the screen's state — it says whether the task is open, and
 *   whether the task is closed already (which is what the complete command is
 *   called).
 * @param coordinator the screen's coordinator: the intents go through it.
 * @param sheets the editor's sheets: the date and the priority are opened the
 *   way the editor opens them.
 * @param onEditTitle asks the title to become a field, the way a tap on it
 *   does — the keyboard's way of editing the task that is on screen.
 * @param today the date "schedule for today" means.
 */
@Composable
fun PublishTaskCommands(
    state: TaskDetailUiState,
    coordinator: TaskDetailCoordinator,
    sheets: OverlayState<TaskEditorSheet>,
    onEditTitle: () -> Unit,
    today: LocalDate,
) {
    val completeTitle = stringResource(Res.string.command_task_complete)
    val reopenTitle = stringResource(Res.string.command_task_reopen)
    val editTitleTitle = stringResource(Res.string.command_task_edit_title)
    val scheduleTodayTitle = stringResource(Res.string.command_task_schedule_today)
    val scheduleTomorrowTitle = stringResource(Res.string.command_task_schedule_tomorrow)
    val scheduleOpenTitle = stringResource(Res.string.command_task_schedule_open)
    val priorityTitle = stringResource(Res.string.command_task_priority)
    val deleteTitle = stringResource(Res.string.command_task_delete)

    val isCompleted = (state as? TaskDetailUiState.Loaded)?.ui?.task?.completedAt != null
    val completeCommandTitle = if (isCompleted) reopenTitle else completeTitle

    val actions =
        remember(
            coordinator,
            sheets,
            onEditTitle,
            today,
            completeCommandTitle,
            editTitleTitle,
            scheduleTodayTitle,
            scheduleTomorrowTitle,
            scheduleOpenTitle,
            priorityTitle,
            deleteTitle,
        ) {
            // The task is on screen: the commands that act on it are possible.
            // The question is asked again when the command runs, so a task that
            // left the screen in the meantime does not get written to.
            val loaded = { coordinator.stateFlow.value is TaskDetailUiState.Loaded }
            (
                completionCommand(completeCommandTitle, loaded, coordinator) +
                    editTitleCommand(editTitleTitle, loaded, onEditTitle) +
                    scheduleCommands(
                        scheduleTodayTitle,
                        scheduleTomorrowTitle,
                        today,
                        loaded,
                        coordinator,
                    ) +
                    sheetCommands(
                        scheduleOpenTitle,
                        priorityTitle,
                        deleteTitle,
                        loaded,
                        coordinator,
                        sheets,
                    )
            ).toImmutableList()
        }

    PublishCommands(actions)
}

/**
 * The command that edits the title of the task on screen.
 *
 * The title is text until it is tapped, and the tap is what turns it into a
 * field. This command is the keyboard's way of the same tap: it asks the
 * title to become a field, and the field takes the focus the way it does
 * after a tap.
 *
 * The command takes the focus for itself: the caret belongs to the field it
 * opened, and a palette that handed the focus back to the control it was
 * opened from would take the caret out of it.
 */
private fun editTitleCommand(
    title: String,
    available: () -> Boolean,
    onEditTitle: () -> Unit,
): List<CommandAction> =
    listOf(
        CommandAction(
            command =
                AppCommand(
                    id = CommandId("task.title.edit"),
                    title = title,
                    keywords =
                        listOf(
                            "rename",
                            "title",
                            "name",
                            "переименовать",
                            "название",
                        ).toImmutableList(),
                    shortcut = CommandShortcut(key = "E", ctrl = true),
                ),
            availability = available,
            action = onEditTitle,
            takesFocus = true,
        ),
    )

/**
 * The command that closes the task on screen — or opens it again, if it is
 * closed already.
 */
private fun completionCommand(
    title: String,
    available: () -> Boolean,
    coordinator: TaskDetailCoordinator,
): List<CommandAction> =
    listOf(
        CommandAction(
            command =
                AppCommand(
                    id = CommandId("task.toggleComplete"),
                    title = title,
                    keywords =
                        listOf(
                            "done",
                            "complete",
                            "reopen",
                            "finish",
                            "закрыть",
                            "выполнить",
                        ).toImmutableList(),
                    shortcut = CommandShortcut(key = "Enter", ctrl = true),
                ),
            availability = available,
            action = { coordinator.onIntent(TaskDetailIntent.Domain.ToggleComplete) },
        ),
    )

/**
 * The commands that write the due date without opening the editor.
 */
private fun scheduleCommands(
    todayTitle: String,
    tomorrowTitle: String,
    today: LocalDate,
    available: () -> Boolean,
    coordinator: TaskDetailCoordinator,
): List<CommandAction> =
    listOf(
        CommandAction(
            command =
                AppCommand(
                    id = CommandId("task.schedule.today"),
                    title = todayTitle,
                    keywords = listOf("due", "today", "сегодня").toImmutableList(),
                    shortcut = CommandShortcut(key = "1", ctrl = true),
                ),
            availability = available,
            action = {
                coordinator.onIntent(
                    TaskDetailIntent.Domain.SetSchedule(
                        dueDate = ScheduleChange.Value(today),
                    ),
                )
            },
        ),
        CommandAction(
            command =
                AppCommand(
                    id = CommandId("task.schedule.tomorrow"),
                    title = tomorrowTitle,
                    keywords = listOf("due", "tomorrow", "завтра").toImmutableList(),
                    shortcut = CommandShortcut(key = "2", ctrl = true),
                ),
            availability = available,
            action = {
                coordinator.onIntent(
                    TaskDetailIntent.Domain.SetSchedule(
                        dueDate = ScheduleChange.Value(today.plus(1, DateTimeUnit.DAY)),
                    ),
                )
            },
        ),
    )

/**
 * The commands that open a sheet of the editor, and the one that deletes the
 * task.
 */
private fun sheetCommands(
    scheduleOpenTitle: String,
    priorityTitle: String,
    deleteTitle: String,
    available: () -> Boolean,
    coordinator: TaskDetailCoordinator,
    sheets: OverlayState<TaskEditorSheet>,
): List<CommandAction> =
    listOf(
        CommandAction(
            command =
                AppCommand(
                    id = CommandId("task.schedule.open"),
                    title = scheduleOpenTitle,
                    keywords = listOf("date", "calendar", "дата", "календарь").toImmutableList(),
                    shortcut = CommandShortcut(key = "D", ctrl = true),
                ),
            availability = available,
            action = { sheets.show(TaskEditorSheet.Date) },
        ),
        CommandAction(
            command =
                AppCommand(
                    id = CommandId("task.priority.open"),
                    title = priorityTitle,
                    keywords = listOf("importance", "urgent", "приоритет").toImmutableList(),
                    shortcut = CommandShortcut(key = "P", ctrl = true),
                ),
            availability = available,
            action = { sheets.show(TaskEditorSheet.Priority) },
        ),
        CommandAction(
            command =
                AppCommand(
                    id = CommandId("task.delete"),
                    title = deleteTitle,
                    keywords = listOf("remove", "trash", "удалить").toImmutableList(),
                    shortcut = CommandShortcut(key = "Backspace", ctrl = true),
                ),
            availability = available,
            action = { coordinator.onIntent(TaskDetailIntent.Domain.Delete) },
        ),
    )
