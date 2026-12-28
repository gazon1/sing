package com.singularity.todo.core.commands

import kotlinx.datetime.LocalDate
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
        val key = CommandKey<NoPayload>(CommandId("task.create"))
        val scope = CommandScopeHolder()
        scope.publishGlobal(
            listOf(
                commandAction(
                    key = key,
                    title = "New Task",
                    handler = { ran = true },
                ),
            ),
        )
        val dispatcher = CommandDispatcher(scope)

        assertTrue(dispatcher.execute(key))
        assertTrue(ran)
    }

    @Test
    fun a_command_that_is_not_offered_does_not_run() {
        val scope = CommandScopeHolder()
        val dispatcher = CommandDispatcher(scope)

        assertFalse(dispatcher.execute(CommandKey<NoPayload>(CommandId("task.create"))))
    }

    @Test
    fun a_command_that_stopped_being_possible_does_not_run() {
        var available = true
        var ran = false
        val key = CommandKey<NoPayload>(CommandId("task.delete"))
        val scope = CommandScopeHolder()
        scope.publishGlobal(
            listOf(
                commandAction(
                    key = key,
                    title = "Delete task",
                    availability = { available },
                    handler = { ran = true },
                ),
            ),
        )
        val dispatcher = CommandDispatcher(scope)

        // The command was possible when it was listed...
        assertTrue(scope.actions.single().isAvailable)

        // ...and is not any more by the time it is run.
        available = false
        assertFalse(dispatcher.execute(key))
        assertFalse(ran)
    }

    @Test
    fun the_typed_path_runs_the_handler_with_the_payload_the_caller_names() {
        var written: LocalDate? = null
        val key = CommandKey<LocalDate>(CommandId("task.schedule"))
        val scope = CommandScopeHolder()
        scope.publishGlobal(
            listOf(
                commandAction(
                    key = key,
                    title = "Schedule",
                    payload = LocalDate(2026, 3, 14),
                    handler = { written = it },
                ),
            ),
        )
        val dispatcher = CommandDispatcher(scope)

        assertTrue(dispatcher.execute(key, LocalDate(2026, 3, 15)))
        assertEquals(LocalDate(2026, 3, 15), written)
    }

    @Test
    fun the_typed_path_of_a_command_that_is_not_offered_does_nothing() {
        val key = CommandKey<LocalDate>(CommandId("task.schedule"))
        val dispatcher = CommandDispatcher(CommandScopeHolder())

        assertFalse(dispatcher.execute(key, LocalDate(2026, 3, 15)))
    }

    @Test
    fun two_keys_with_the_same_name_are_two_commands() {
        var first = false
        var second = false
        // The same name, declared twice: the name is what the world reads,
        // and the key is what the command is. A dispatcher that matched the
        // name would run the handler of the other payload type.
        val firstKey = CommandKey<LocalDate>(CommandId("task.schedule"))
        val secondKey = CommandKey<LocalDate>(CommandId("task.schedule"))
        val scope = CommandScopeHolder()
        scope.publishGlobal(
            listOf(
                commandAction(
                    key = firstKey,
                    title = "Schedule",
                    payload = LocalDate(2026, 3, 14),
                    handler = { first = true },
                ),
                commandAction(
                    key = secondKey,
                    title = "Schedule",
                    payload = LocalDate(2026, 3, 15),
                    handler = { second = true },
                ),
            ),
        )
        val dispatcher = CommandDispatcher(scope)

        assertTrue(dispatcher.execute(firstKey, LocalDate(2026, 3, 16)))

        assertTrue(first, "the handler of the key that was named runs")
        assertFalse(second, "the handler of the other key with the same name does not run")
    }

    @Test
    fun the_typed_path_asks_whether_the_command_can_run_again() {
        var available = true
        var ran = false
        val key = CommandKey<LocalDate>(CommandId("task.schedule"))
        val scope = CommandScopeHolder()
        scope.publishGlobal(
            listOf(
                commandAction(
                    key = key,
                    title = "Schedule",
                    payload = LocalDate(2026, 3, 14),
                    availability = { available },
                    handler = { ran = true },
                ),
            ),
        )
        val dispatcher = CommandDispatcher(scope)

        available = false

        assertFalse(dispatcher.execute(key, LocalDate(2026, 3, 15)))
        assertFalse(ran, "a command that cannot run any more writes nothing")
    }

    @Test
    fun two_keys_with_the_same_name_run_their_own_handlers() {
        var first = false
        var second = false
        // The same name, declared twice: the name is what the world reads,
        // and the key is what the command is. The bound path runs the
        // handler of the key that was named — a dispatcher that matched the
        // name would run the handler of the other one.
        val firstKey = CommandKey<NoPayload>(CommandId("task.schedule"))
        val secondKey = CommandKey<NoPayload>(CommandId("task.schedule"))
        val scope = CommandScopeHolder()
        scope.publishGlobal(
            listOf(
                commandAction(
                    key = firstKey,
                    title = "Schedule",
                    handler = { first = true },
                ),
                commandAction(
                    key = secondKey,
                    title = "Schedule",
                    handler = { second = true },
                ),
            ),
        )
        val dispatcher = CommandDispatcher(scope)

        assertTrue(dispatcher.execute(secondKey))

        assertTrue(second, "the handler of the key that was named runs")
        assertFalse(first, "the handler of the other key with the same name does not run")
    }

    @Test
    fun the_action_of_the_screen_on_top_runs_when_the_key_is_offered_twice() {
        var appWide = false
        var onScreen = false
        // The same key offered by the app and by the screen on top: the
        // screen the person is on is the one that carries what the command
        // acts on, so its action is the one that runs — the same rule the
        // holder follows for the commands it offers.
        val key = CommandKey<NoPayload>(CommandId("task.toggleComplete"))
        val scope = CommandScopeHolder()
        scope.publishGlobal(
            listOf(
                commandAction(
                    key = key,
                    title = "Complete task",
                    handler = { appWide = true },
                ),
            ),
        )
        scope.publish(
            Any(),
            listOf(
                commandAction(
                    key = key,
                    title = "Complete task",
                    handler = { onScreen = true },
                ),
            ),
            ScreenOrder(listOf(0)),
        )
        val dispatcher = CommandDispatcher(scope)

        assertTrue(dispatcher.execute(key))

        assertTrue(onScreen, "the action of the screen on top runs")
        assertFalse(appWide, "the app-wide action of the same key does not run")
    }

    @Test
    fun the_screen_on_top_answers_for_the_one_underneath_it() {
        val scope = CommandScopeHolder()
        val under = Any()
        val onScreen = Any()

        scope.publish(
            under,
            listOf(commandAction(key = CommandKey(CommandId("under")), title = "Under", handler = {})),
            ScreenOrder(listOf(0)),
        )
        scope.publish(
            onScreen,
            listOf(commandAction(key = CommandKey(CommandId("top")), title = "Top", handler = {})),
            ScreenOrder(listOf(1)),
        )

        assertEquals(listOf("top"), scope.surface.map { it.key.id.value })
    }

    @Test
    fun the_screen_that_leaves_gives_the_commands_back_to_the_one_underneath() {
        val scope = CommandScopeHolder()
        val under = Any()
        val onScreen = Any()

        scope.publish(
            under,
            listOf(commandAction(key = CommandKey(CommandId("under")), title = "Under", handler = {})),
            ScreenOrder(listOf(0)),
        )
        scope.publish(
            onScreen,
            listOf(commandAction(key = CommandKey(CommandId("top")), title = "Top", handler = {})),
            ScreenOrder(listOf(1)),
        )
        scope.release(onScreen)

        assertEquals(listOf("under"), scope.surface.map { it.key.id.value })
    }

    @Test
    fun the_commands_of_the_app_and_the_commands_of_the_screen_are_both_offered() {
        val scope = CommandScopeHolder()
        scope.publishGlobal(listOf(commandAction(key = CommandKey(CommandId("app")), title = "App", handler = {})))
        scope.publish(
            Any(),
            listOf(commandAction(key = CommandKey(CommandId("screen")), title = "Screen", handler = {})),
            ScreenOrder(listOf(0)),
        )

        assertEquals(listOf("app", "screen"), scope.actions.map { it.id.value })
    }
}
