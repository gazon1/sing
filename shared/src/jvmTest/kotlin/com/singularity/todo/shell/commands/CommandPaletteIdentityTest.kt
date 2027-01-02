package com.singularity.todo.shell.commands

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import com.singularity.todo.core.commands.CommandAction
import com.singularity.todo.core.commands.CommandDispatcher
import com.singularity.todo.core.commands.CommandId
import com.singularity.todo.core.commands.CommandKey
import com.singularity.todo.core.commands.CommandScopeHolder
import com.singularity.todo.core.commands.NoPayload
import com.singularity.todo.core.commands.commandAction
import com.singularity.todo.shell.runPaletteCommand
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The identity of a command survives the palette.
 *
 * The palette draws a list of commands and names the one the person picked.
 * The name it draws is the name of the command, and the command it runs is the
 * *key* of that command: two commands may go by the same name, and the row the
 * person picked is the row of the command whose handler runs.
 */
@Tag("fast")
class CommandPaletteIdentityTest {
    private val scope = CommandScopeHolder()
    private val dispatcher = CommandDispatcher(scope)

    /** Two commands that go by the same name. */
    private val firstKey = CommandKey<NoPayload>(CommandId("task.schedule"))
    private val secondKey = CommandKey<NoPayload>(CommandId("task.schedule"))

    @Test
    fun the_palette_names_the_command_the_person_picked_by_its_key() {
        var first = false
        var second = false
        publish(
            command(firstKey) { first = true },
            command(secondKey) { second = true },
        )
        var picked: CommandKey<*>? = null

        val claimed =
            handlePaletteKey(
                event = desktopKeyEvent(Key.Enter, KeyEventType.KeyDown),
                results = scope.entries,
                selected = 1,
                onHighlight = {},
                onExecute = { key -> picked = key },
                onDismiss = {},
            )

        assertTrue(claimed, "the palette owns the key")
        assertSame(secondKey, picked, "the row the person picked is the command they picked")
    }

    @Test
    fun the_command_the_palette_runs_is_the_command_of_the_key() {
        var first = false
        var second = false
        publish(
            command(firstKey) { first = true },
            command(secondKey) { second = true },
        )
        val closes = mutableListOf<Boolean>()

        runPaletteCommand(secondKey, dispatcher) { restore -> closes += restore }

        assertTrue(second, "the handler of the key that was picked runs")
        assertFalse(first, "the handler of the other command of the same name does not run")
        assertEquals(listOf(true), closes, "a command that stays hands the focus back")
    }

    @Test
    fun a_command_that_is_not_on_offer_runs_nothing() {
        val closes = mutableListOf<Boolean>()

        runPaletteCommand(firstKey, dispatcher) { restore -> closes += restore }

        assertEquals(listOf(true), closes, "the palette closes the way it closes when it is dismissed")
    }

    @Test
    fun a_command_that_navigates_hands_the_focus_to_the_destination() {
        var ran = false
        val closes = mutableListOf<Boolean>()
        val navigating = CommandKey<NoPayload>(CommandId("task.navigate"))
        publish(command(navigating, navigates = true) { ran = true })

        runPaletteCommand(navigating, dispatcher) { restore -> closes += restore }

        assertTrue(ran, "the command runs")
        assertEquals(listOf(false), closes, "a command that navigates hands nothing back")
    }

    /** Publishes the commands of the app. */
    private fun publish(vararg commands: CommandAction<*>) {
        scope.publishGlobal(commands.toList())
    }

    /** A command that does nothing but remember that it ran. */
    private fun command(
        key: CommandKey<NoPayload>,
        navigates: Boolean = false,
        handler: () -> Unit,
    ): CommandAction<*> =
        commandAction(
            key = key,
            title = key.id.value,
            navigates = navigates,
            handler = { handler() },
        )
}
