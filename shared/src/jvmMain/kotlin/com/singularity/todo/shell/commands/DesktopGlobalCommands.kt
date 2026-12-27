package com.singularity.todo.shell.commands

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.singularity.todo.core.commands.AppCommand
import com.singularity.todo.core.commands.CommandAction
import com.singularity.todo.core.commands.CommandId
import com.singularity.todo.core.commands.CommandShortcut
import com.singularity.todo.feature.nav.AppDestination
import com.singularity.todo.feature.nav.Navigator
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import org.jetbrains.compose.resources.stringResource
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.command_new_task
import singularity_todo.shared.generated.resources.command_palette
import singularity_todo.shared.generated.resources.command_search
import singularity_todo.shared.generated.resources.command_settings

/**
 * The shortcut that opens the palette.
 *
 * It is written once and read in two places: the command that opens the
 * palette, and the shell's answer to a shortcut that arrives while a field
 * owns the keyboard. The second reading is the exception — a chord that opens
 * an overlay takes no keystroke away from the person typing — and a second
 * spelling of the chord would be a second chance for the two to disagree.
 */
internal val PaletteShortcut = CommandShortcut(key = "P", ctrl = true, shift = true)

/**
 * The commands of the app itself.
 *
 * They are the commands that are true wherever the person is: open the
 * palette, make a task, look for something, open the settings. A command
 * that belongs to a screen — complete *this* task — is published by that
 * screen, not here.
 *
 * The shortcuts are the ones the window menu already showed, so the menu and
 * the keyboard cannot disagree about *which* key does what. They are two
 * bindings that happen to agree, not one binding read twice: the menu opens
 * the destination itself, and the command runs through the dispatcher.
 */
@Composable
internal fun desktopGlobalCommands(
    navigator: Navigator,
    onOpenPalette: () -> Unit,
): ImmutableList<CommandAction> {
    val paletteTitle = stringResource(Res.string.command_palette)
    val newTaskTitle = stringResource(Res.string.command_new_task)
    val searchTitle = stringResource(Res.string.command_search)
    val settingsTitle = stringResource(Res.string.command_settings)

    return remember(
        navigator,
        onOpenPalette,
        paletteTitle,
        newTaskTitle,
        searchTitle,
        settingsTitle,
    ) {
        listOf(
            CommandAction(
                command =
                    AppCommand(
                        id = CommandId("palette.open"),
                        title = paletteTitle,
                        keywords = listOf("commands", "palette", "команды", "палитра").toImmutableList(),
                        shortcut = PaletteShortcut,
                    ),
                action = onOpenPalette,
            ),
            CommandAction(
                command =
                    AppCommand(
                        id = CommandId("task.create"),
                        title = newTaskTitle,
                        keywords = listOf("add", "new", "создать", "новая").toImmutableList(),
                        shortcut = CommandShortcut(key = "N", ctrl = true),
                    ),
                action = {
                    navigator.open(
                        AppDestination.TasksGraph(start = AppDestination.TasksStartRoute.Create()),
                    )
                },
                navigates = true,
            ),
            CommandAction(
                command =
                    AppCommand(
                        id = CommandId("search.open"),
                        title = searchTitle,
                        keywords = listOf("find", "filter", "найти", "поиск").toImmutableList(),
                        shortcut = CommandShortcut(key = "F", ctrl = true),
                    ),
                action = { navigator.open(AppDestination.Search) },
                navigates = true,
            ),
            CommandAction(
                command =
                    AppCommand(
                        id = CommandId("settings.open"),
                        title = settingsTitle,
                        keywords = listOf("preferences", "options", "настройки").toImmutableList(),
                        shortcut = CommandShortcut(key = "Comma", ctrl = true),
                    ),
                action = { navigator.open(AppDestination.Settings) },
                navigates = true,
            ),
        ).toImmutableList()
    }
}
