package com.singularity.todo.shell.commands

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import com.singularity.todo.core.commands.CommandAction
import com.singularity.todo.core.commands.CommandDispatcher
import com.singularity.todo.core.commands.CommandId
import com.singularity.todo.core.commands.CommandKey
import com.singularity.todo.core.commands.CommandScopeHolder
import com.singularity.todo.core.commands.NoPayload
import com.singularity.todo.core.commands.ScreenOrder
import com.singularity.todo.core.commands.commandAction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The identity of a command survives the keyboard.
 *
 * The runtime of the keymap library knows nothing about commands: it resolves
 * a chord to an action id, and the app decides what an action id means. The
 * action id of a command is therefore the app's own word for it, and the word
 * is the *key* of the command and not its name — two commands that go by the
 * same name are two commands, and the chord of one runs the handler of that
 * one and not of the other.
 */
@Tag("fast")
class DesktopKeymapIdentityTest {
    private val scope = CommandScopeHolder()
    private val dispatcher = CommandDispatcher(scope)
    private val publisher = Any()

    /** Two commands that go by the same name. */
    private val firstKey = CommandKey<NoPayload>(CommandId("task.schedule"))
    private val secondKey = CommandKey<NoPayload>(CommandId("task.schedule"))

    private val keymap =
        DesktopKeymap(
            dispatcher = dispatcher,
            onQuit = {},
            scope = CoroutineScope(UnconfinedTestDispatcher()),
            bindings =
                DesktopKeymapBindings(
                    chords =
                        mapOf<CommandKey<*>, String>(
                            firstKey to "Ctrl+A",
                            secondKey to "Ctrl+B",
                        ),
                ),
        )

    @Test
    fun the_chord_of_a_command_runs_the_handler_of_that_command() {
        var first = false
        var second = false
        publish(
            global =
                listOf(
                    command(firstKey) { first = true },
                    command(secondKey) { second = true },
                ),
        )

        press(Key.A, ctrl = true)
        press(Key.B, ctrl = true)

        assertTrue(first, "the chord of the first command runs the first command")
        assertTrue(second, "the chord of the second command runs the second command")
    }

    @Test
    fun two_commands_with_the_same_name_get_two_action_ids() {
        publish(
            global =
                listOf(
                    command(firstKey) {},
                    command(secondKey) {},
                ),
        )

        val tokens = keymap.commands.keys.toList()

        assertEquals(2, tokens.size, "every command of the configuration has a token of its own")
        assertNotEquals(tokens[0], tokens[1], "two commands never share a token")
        assertEquals(firstKey, keymap.commands[tokens[0]])
        assertEquals(secondKey, keymap.commands[tokens[1]])
    }

    @Test
    fun the_token_of_a_command_is_the_same_when_it_is_published_again() {
        publish(global = listOf(command(firstKey) {}))
        val token = keymap.commands.keys.single()

        publish(global = listOf(command(firstKey) {}))

        assertEquals(token, keymap.commands.keys.single(), "a command keeps its token")
    }

    @Test
    fun a_rejected_configuration_keeps_the_previous_one_and_its_commands() {
        var first = false
        var second = false
        // The second command wants the chord of the first: the runtime turns
        // the configuration down, and the configuration that worked stays.
        val clashing =
            DesktopKeymap(
                dispatcher = dispatcher,
                onQuit = {},
                scope = CoroutineScope(UnconfinedTestDispatcher()),
                bindings =
                    DesktopKeymapBindings(
                        chords =
                            mapOf<CommandKey<*>, String>(
                                firstKey to "Ctrl+A",
                                secondKey to "Ctrl+A",
                            ),
                    ),
            )
        scope.publishGlobal(listOf(command(firstKey) { first = true }))
        clashing.publish(global = listOf(command(firstKey) { first = true }), surface = emptyList())
        val token = clashing.commands.keys.single()

        scope.publishGlobal(
            listOf(
                command(firstKey) { first = true },
                command(secondKey) { second = true },
            ),
        )
        clashing.publish(
            global =
                listOf(
                    command(firstKey) { first = true },
                    command(secondKey) { second = true },
                ),
            surface = emptyList(),
        )

        clashing.handle(
            desktopKeyEvent(Key.A, KeyEventType.KeyDown, ctrl = true),
            DesktopKeymapContext.IDLE,
        )

        assertTrue(first, "the chord of the configuration that worked still works")
        assertFalse(second, "the command of the configuration that was turned down does not run")
        assertEquals(firstKey, clashing.commands[token], "the previous mapping is still in force")
    }

    /**
     * Publishes the commands of the app and of the screen on top.
     *
     * The commands go into the scope of the app — the dispatcher finds them
     * there — and into the keymap, which resolves the chords against them.
     */
    private fun publish(
        global: List<CommandAction<*>> = emptyList(),
        surface: List<CommandAction<*>> = emptyList(),
    ) {
        scope.publishGlobal(global)
        scope.publish(publisher, surface, ScreenOrder(listOf(0)))
        keymap.publish(global, surface)
    }

    /** A command that does nothing but remember that it ran. */
    private fun command(
        key: CommandKey<NoPayload>,
        handler: () -> Unit,
    ): CommandAction<*> =
        commandAction(
            key = key,
            title = key.id.value,
            handler = { handler() },
        )

    /**
     * Presses a key and releases it again.
     *
     * The release matters: the runtime keeps the keys that are held down, and
     * a key that was never released makes the next press of it look like an
     * auto repeat.
     */
    private fun press(
        key: Key,
        ctrl: Boolean = false,
    ): Boolean {
        val claimed = keymap.handle(desktopKeyEvent(key, KeyEventType.KeyDown, ctrl), DesktopKeymapContext.IDLE)
        keymap.handle(desktopKeyEvent(key, KeyEventType.KeyUp, ctrl), DesktopKeymapContext.IDLE)
        return claimed
    }
}
