package com.singularity.todo.feature.tasks.presentation.commands

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.singularity.todo.core.commands.CommandAction
import com.singularity.todo.core.commands.CommandHandler
import com.singularity.todo.core.commands.CommandId
import com.singularity.todo.core.commands.CommandKey
import com.singularity.todo.core.commands.NoPayload
import com.singularity.todo.core.commands.PublishCommands
import com.singularity.todo.core.commands.commandAction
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
 * The day a scheduling command writes.
 *
 * The payload of a scheduling command is the day the command *means*, and not
 * the date that day happens to be: "today" is the day the command runs on,
 * and a command that carried a date would carry the date of the day it was
 * built on. A task detail that stays open across the local midnight would
 * then write yesterday's date.
 *
 * The payload is typed all the same: a handler of a scheduling command cannot
 * be handed a task id, and a handler of another kind of command cannot be
 * handed a day.
 */
enum class ScheduleDay {
    /** The local date of the moment the command runs. */
    Today,

    /** The local date after the one the command runs on. */
    Tomorrow,
}

/**
 * The keys of the commands of the task on screen.
 *
 * The key is the identity of the command and the type of its payload at the
 * same time, so the commands of the task screen are declared here and
 * nowhere else: the palette, the keyboard and the tests all name them by the
 * key, and the key says what payload the command takes.
 */
object TaskCommandKeys {
    /** The command that closes the task on screen, or opens it again. */
    val ToggleComplete: CommandKey<NoPayload> = CommandKey(CommandId("task.toggleComplete"))

    /** The command that turns the title of the task on screen into a field. */
    val EditTitle: CommandKey<NoPayload> = CommandKey(CommandId("task.title.edit"))

    /** The command that writes today's due date. */
    val ScheduleToday: CommandKey<ScheduleDay> = CommandKey(CommandId("task.schedule.today"))

    /** The command that writes tomorrow's due date. */
    val ScheduleTomorrow: CommandKey<ScheduleDay> = CommandKey(CommandId("task.schedule.tomorrow"))

    /** The command that opens the date picker of the editor. */
    val ScheduleOpen: CommandKey<NoPayload> = CommandKey(CommandId("task.schedule.open"))

    /** The command that opens the priority sheet of the editor. */
    val PriorityOpen: CommandKey<NoPayload> = CommandKey(CommandId("task.priority.open"))

    /** The command that deletes the task on screen. */
    val Delete: CommandKey<NoPayload> = CommandKey(CommandId("task.delete"))
}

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
 * @param today the local date of the moment a command runs — a question and not
 *   a value: the command that writes a date asks for it when it runs, so a
 *   screen that stays open across the local midnight writes the right day.
 */
@Composable
fun PublishTaskCommands(
    state: TaskDetailUiState,
    coordinator: TaskDetailCoordinator,
    sheets: OverlayState<TaskEditorSheet>,
    onEditTitle: () -> Unit,
    today: () -> LocalDate,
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
): List<CommandAction<*>> =
    listOf(
        commandAction(
            key = TaskCommandKeys.EditTitle,
            title = title,
            keywords =
                listOf(
                    "rename",
                    "title",
                    "name",
                    "переименовать",
                    "название",
                ).toImmutableList(),
            availability = available,
            takesFocus = true,
            handler = { onEditTitle() },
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
): List<CommandAction<*>> =
    listOf(
        commandAction(
            key = TaskCommandKeys.ToggleComplete,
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
            availability = available,
            handler = { coordinator.onIntent(TaskDetailIntent.Domain.ToggleComplete) },
        ),
    )

/**
 * The commands that write the due date without opening the editor.
 *
 * The day is the payload of both commands: the two commands differ in the day
 * they mean, and the handler that writes it is the same one. The date itself
 * is read when the command runs — the day the command means is only known
 * then.
 */
private fun scheduleCommands(
    todayTitle: String,
    tomorrowTitle: String,
    today: () -> LocalDate,
    available: () -> Boolean,
    coordinator: TaskDetailCoordinator,
): List<CommandAction<*>> {
    val writeDate =
        CommandHandler<ScheduleDay> { day ->
            // The date is read here, at the moment the command runs, and not
            // when the command was built: a task detail that stays open
            // across the local midnight would otherwise write the day it was
            // opened on.
            val date =
                when (day) {
                    ScheduleDay.Today -> today()
                    ScheduleDay.Tomorrow -> today().plus(1, DateTimeUnit.DAY)
                }
            coordinator.onIntent(
                TaskDetailIntent.Domain.SetSchedule(
                    dueDate = ScheduleChange.Value(date),
                ),
            )
        }
    return listOf(
        commandAction(
            key = TaskCommandKeys.ScheduleToday,
            title = todayTitle,
            keywords = listOf("due", "today", "сегодня").toImmutableList(),
            payload = ScheduleDay.Today,
            availability = available,
            handler = writeDate,
        ),
        commandAction(
            key = TaskCommandKeys.ScheduleTomorrow,
            title = tomorrowTitle,
            keywords = listOf("due", "tomorrow", "завтра").toImmutableList(),
            payload = ScheduleDay.Tomorrow,
            availability = available,
            handler = writeDate,
        ),
    )
}

/**
 * The commands that open a sheet of the editor, and the one that deletes the
 * task.
 *
 * The two sheets take the focus for themselves: a sheet is a surface of its
 * own, and on the Desktop it is a window of its own that owns the focus while
 * it is up. A palette that handed the focus back to the control it was opened
 * from would take the focus out of the sheet — or try to, against a window
 * that is not the one the focus is in.
 */
private fun sheetCommands(
    scheduleOpenTitle: String,
    priorityTitle: String,
    deleteTitle: String,
    available: () -> Boolean,
    coordinator: TaskDetailCoordinator,
    sheets: OverlayState<TaskEditorSheet>,
): List<CommandAction<*>> =
    listOf(
        commandAction(
            key = TaskCommandKeys.ScheduleOpen,
            title = scheduleOpenTitle,
            keywords = listOf("date", "calendar", "дата", "календарь").toImmutableList(),
            availability = available,
            takesFocus = true,
            handler = { sheets.show(TaskEditorSheet.Date) },
        ),
        commandAction(
            key = TaskCommandKeys.PriorityOpen,
            title = priorityTitle,
            keywords = listOf("importance", "urgent", "приоритет").toImmutableList(),
            availability = available,
            takesFocus = true,
            handler = { sheets.show(TaskEditorSheet.Priority) },
        ),
        commandAction(
            key = TaskCommandKeys.Delete,
            title = deleteTitle,
            keywords = listOf("remove", "trash", "удалить").toImmutableList(),
            availability = available,
            handler = { coordinator.onIntent(TaskDetailIntent.Domain.Delete) },
        ),
    )
