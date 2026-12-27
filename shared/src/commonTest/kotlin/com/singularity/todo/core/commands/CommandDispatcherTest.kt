package com.singularity.todo.core.commands

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The one path a command runs through.
 *
 * The dispatcher is what makes a shortcut and a palette entry the same
 * command, and what makes a command that stopped being possible do nothing.
 */
@Tag("fast")
class CommandDispatcherTest {
    @Test
    fun a_command_runs_when_it_is_offered_and_can_run() {
        var ran = false
        val scope = CommandScopeHolder()
        scope.publishGlobal(
            listOf(
                CommandAction(
                    command = AppCommand(id = CommandId("task.create"), title = "New Task"),
                    action = { ran = true },
                ),
            ),
        )
        val dispatcher = CommandDispatcher(scope)

        assertTrue(dispatcher.execute(CommandId("task.create")))
        assertTrue(ran)
    }

    @Test
    fun a_command_that_is_not_offered_does_not_run() {
        val scope = CommandScopeHolder()
        val dispatcher = CommandDispatcher(scope)

        assertFalse(dispatcher.execute(CommandId("task.create")))
    }

    @Test
    fun a_command_that_stopped_being_possible_does_not_run() {
        var available = true
        var ran = false
        val scope = CommandScopeHolder()
        scope.publishGlobal(
            listOf(
                CommandAction(
                    command = AppCommand(id = CommandId("task.delete"), title = "Delete task"),
                    availability = { available },
                    action = { ran = true },
                ),
            ),
        )
        val dispatcher = CommandDispatcher(scope)

        // The command was possible when it was listed...
        assertTrue(scope.actions.single().isAvailable)

        // ...and is not any more by the time it is run.
        available = false
        assertFalse(dispatcher.execute(CommandId("task.delete")))
        assertFalse(ran)
    }

    @Test
    fun a_shortcut_runs_the_command_that_is_bound_to_it() {
        var ran = false
        val scope = CommandScopeHolder()
        scope.publishGlobal(
            listOf(
                CommandAction(
                    command =
                        AppCommand(
                            id = CommandId("palette.open"),
                            title = "Command Palette",
                            shortcut = CommandShortcut(key = "P", ctrl = true, shift = true),
                        ),
                    action = { ran = true },
                ),
            ),
        )
        val dispatcher = CommandDispatcher(scope)

        assertTrue(dispatcher.executeShortcut(CommandShortcut(key = "P", ctrl = true, shift = true)))
        assertTrue(ran)
    }

    @Test
    fun a_shortcut_of_another_modifier_set_is_a_different_shortcut() {
        val scope = CommandScopeHolder()
        scope.publishGlobal(
            listOf(
                CommandAction(
                    command =
                        AppCommand(
                            id = CommandId("task.priority.open"),
                            title = "Change priority",
                            shortcut = CommandShortcut(key = "P", ctrl = true),
                        ),
                    action = {},
                ),
            ),
        )
        val dispatcher = CommandDispatcher(scope)

        assertFalse(dispatcher.executeShortcut(CommandShortcut(key = "P", ctrl = true, shift = true)))
    }

    @Test
    fun the_screen_on_top_answers_for_the_one_underneath_it() {
        val scope = CommandScopeHolder()
        val under = Any()
        val onScreen = Any()

        scope.publish(
            under,
            listOf(CommandAction(AppCommand(CommandId("under"), "Under"), {})),
            ScreenOrder(listOf(0)),
        )
        scope.publish(
            onScreen,
            listOf(CommandAction(AppCommand(CommandId("top"), "Top"), {})),
            ScreenOrder(listOf(1)),
        )

        assertEquals(listOf("top"), scope.surface.map { it.id.value })
    }

    @Test
    fun the_screen_that_leaves_gives_the_commands_back_to_the_one_underneath() {
        val scope = CommandScopeHolder()
        val under = Any()
        val onScreen = Any()

        scope.publish(
            under,
            listOf(CommandAction(AppCommand(CommandId("under"), "Under"), {})),
            ScreenOrder(listOf(0)),
        )
        scope.publish(
            onScreen,
            listOf(CommandAction(AppCommand(CommandId("top"), "Top"), {})),
            ScreenOrder(listOf(1)),
        )
        scope.release(onScreen)

        assertEquals(listOf("under"), scope.surface.map { it.id.value })
    }

    @Test
    fun the_commands_of_the_app_and_the_commands_of_the_screen_are_both_offered() {
        val scope = CommandScopeHolder()
        scope.publishGlobal(listOf(CommandAction(AppCommand(CommandId("app"), "App"), {})))
        scope.publish(
            Any(),
            listOf(CommandAction(AppCommand(CommandId("screen"), "Screen"), {})),
            ScreenOrder(listOf(0)),
        )

        assertEquals(listOf("app", "screen"), scope.actions.map { it.id.value })
    }
}
