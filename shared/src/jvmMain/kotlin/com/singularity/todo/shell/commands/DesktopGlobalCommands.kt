package com.singularity.todo.shell.commands

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.singularity.todo.core.commands.CommandAction
import com.singularity.todo.core.commands.CommandId
import com.singularity.todo.core.commands.CommandKey
import com.singularity.todo.core.commands.NoPayload
import com.singularity.todo.core.commands.commandAction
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
 * The keys of the commands of the app itself.
 *
 * The identity of a command is a contract between the command and everything
 * that names it: the palette, the tests, and the keyboard bindings of the
 * desktop layer. A binding that named the command by a string of its own would
 * be a second spelling of the same identity, and the two would drift apart the
 * way two spellings always do.
 *
 * The keys are declared by the desktop layer, because the commands they name
 * are the commands of the desktop shell: the palette and the destinations of
 * the app itself.
 */
internal object DesktopCommandKeys {
    /** The command that opens the command palette. */
    val PaletteOpen: CommandKey<NoPayload> = CommandKey(CommandId("palette.open"))

    /** The command that opens the create screen of the tasks. */
    val TaskCreate: CommandKey<NoPayload> = CommandKey(CommandId("task.create"))

    /** The command that opens the search. */
    val SearchOpen: CommandKey<NoPayload> = CommandKey(CommandId("search.open"))

    /** The command that opens the settings. */
    val SettingsOpen: CommandKey<NoPayload> = CommandKey(CommandId("settings.open"))
}

/**
 * The commands of the app itself.
 *
 * They are the commands that are true wherever the person is: open the
 * palette, make a task, look for something, open the settings. A command
 * that belongs to a screen — complete *this* task — is published by that
 * screen, not here.
 *
 * The chords of these commands are the ones the window menu already showed,
 * so the menu and the keyboard cannot disagree about *which* key does what.
 * They are two bindings that happen to agree, not one binding read twice: the
 * menu opens the destination through the same dispatcher, and the command runs
 * through the dispatcher.
 */
@Composable
internal fun desktopGlobalCommands(
    navigator: Navigator,
    onOpenPalette: () -> Unit,
): ImmutableList<CommandAction<*>> {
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
            commandAction(
                key = DesktopCommandKeys.PaletteOpen,
                title = paletteTitle,
                keywords = listOf("commands", "palette", "команды", "палитра").toImmutableList(),
                handler = { onOpenPalette() },
            ),
            commandAction(
                key = DesktopCommandKeys.TaskCreate,
                title = newTaskTitle,
                keywords = listOf("add", "new", "создать", "новая").toImmutableList(),
                navigates = true,
                handler = {
                    navigator.open(
                        AppDestination.TasksGraph(start = AppDestination.TasksStartRoute.Create()),
                    )
                },
            ),
            commandAction(
                key = DesktopCommandKeys.SearchOpen,
                title = searchTitle,
                keywords = listOf("find", "filter", "найти", "поиск").toImmutableList(),
                navigates = true,
                handler = { navigator.open(AppDestination.Search) },
            ),
            commandAction(
                key = DesktopCommandKeys.SettingsOpen,
                title = settingsTitle,
                keywords = listOf("preferences", "options", "настройки").toImmutableList(),
                navigates = true,
                handler = { navigator.open(AppDestination.Settings) },
            ),
        ).toImmutableList()
    }
}
