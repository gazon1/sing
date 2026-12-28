package com.singularity.todo.shell.commands

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import com.singularity.todo.core.commands.CommandAction
import com.singularity.todo.core.commands.CommandDispatcher
import com.singularity.todo.core.commands.CommandKey
import com.singularity.todo.core.commands.CommandScopeHolder
import com.singularity.todo.core.commands.NoPayload
import com.singularity.todo.core.commands.ScreenOrder
import com.singularity.todo.core.commands.commandAction
import com.singularity.todo.feature.tasks.presentation.commands.TaskCommandKeys
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The keyboard of the desktop shell.
 *
 * The mechanics of the keys — the strokes, the chords, the scopes and the
 * resolution — belong to the keymap runtime of the library. What is tested
 * here is the seam of the app: which command every chord runs, which scopes
 * are active, and what happens to a chord when the screen on top changes.
 */
@Tag("fast")
class DesktopKeymapTest {
    private val scope = CommandScopeHolder()
    private val dispatcher = CommandDispatcher(scope)
    private var quit = false
    private val keymap =
        DesktopKeymap(
            dispatcher = dispatcher,
            onQuit = { quit = true },
            scope = CoroutineScope(UnconfinedTestDispatcher()),
        )
    private val publisher = Any()

    @Test
    fun the_chord_of_an_app_command_runs_the_command_through_the_dispatcher() {
        var created = false
        publish(global = listOf(command(DesktopCommandKeys.TaskCreate) { created = true }))

        assertTrue(press(Key.N, ctrl = true, context = DesktopKeymapContext.IDLE))

        assertTrue(created, "the chord of the command runs the command")
    }

    @Test
    fun the_chord_of_the_screen_on_top_runs_the_command_of_that_screen() {
        var completed = false
        publish(surface = listOf(command(TaskCommandKeys.ToggleComplete) { completed = true }))

        assertTrue(press(Key.Enter, ctrl = true, context = DesktopKeymapContext.IDLE))

        assertTrue(completed, "the chord of the screen on top runs the command of that screen")
    }

    @Test
    fun the_chords_of_the_app_and_of_the_screen_on_top_are_both_offered() {
        var created = false
        var completed = false
        publish(
            global = listOf(command(DesktopCommandKeys.TaskCreate) { created = true }),
            surface = listOf(command(TaskCommandKeys.ToggleComplete) { completed = true }),
        )

        press(Key.N, ctrl = true, context = DesktopKeymapContext.IDLE)
        press(Key.Enter, ctrl = true, context = DesktopKeymapContext.IDLE)

        assertTrue(created, "the chord of the app runs the command of the app")
        assertTrue(completed, "the chord of the screen on top runs the command of that screen")
    }

    @Test
    fun a_chord_stands_down_while_a_field_owns_the_keyboard() {
        var created = false
        var palette = false
        publish(
            global =
                listOf(
                    command(DesktopCommandKeys.TaskCreate) { created = true },
                    command(DesktopCommandKeys.PaletteOpen) { palette = true },
                ),
        )

        press(Key.N, ctrl = true, context = DesktopKeymapContext.TYPING)

        assertFalse(created, "a chord that navigates away stands down while a field is typed in")
    }

    @Test
    fun the_chord_of_the_palette_stays_available_while_a_field_owns_the_keyboard() {
        var palette = false
        publish(global = listOf(command(DesktopCommandKeys.PaletteOpen) { palette = true }))

        assertTrue(press(Key.P, ctrl = true, shift = true, context = DesktopKeymapContext.TYPING))

        assertTrue(palette, "the palette opens over the field that is being typed in")
    }

    @Test
    fun the_chords_of_the_app_stand_down_while_the_palette_is_open() {
        var created = false
        publish(global = listOf(command(DesktopCommandKeys.TaskCreate) { created = true }))

        press(Key.N, ctrl = true, context = DesktopKeymapContext.PALETTE)

        assertFalse(created, "the keyboard belongs to the palette while it is open")
    }

    @Test
    fun a_command_that_cannot_run_any_more_does_not_run() {
        var available = true
        var created = false
        publish(
            global =
                listOf(
                    commandAction(
                        key = DesktopCommandKeys.TaskCreate,
                        title = "New Task",
                        availability = { available },
                        handler = { created = true },
                    ),
                ),
        )

        available = false
        press(Key.N, ctrl = true, context = DesktopKeymapContext.IDLE)

        assertFalse(created, "the availability is asked again before the command runs")
    }

    @Test
    fun the_chords_of_the_screen_that_left_are_taken_away() {
        var completed = false
        publish(surface = listOf(command(TaskCommandKeys.ToggleComplete) { completed = true }))
        press(Key.Enter, ctrl = true, context = DesktopKeymapContext.IDLE)
        assertTrue(completed)

        // The screen on top is gone: its chords are gone with it.
        publish(surface = emptyList())
        completed = false

        press(Key.Enter, ctrl = true, context = DesktopKeymapContext.IDLE)

        assertFalse(completed, "the chord of a screen that left runs nothing")
    }

    @Test
    fun a_key_that_is_not_bound_runs_nothing() {
        var created = false
        publish(global = listOf(command(DesktopCommandKeys.TaskCreate) { created = true }))

        assertFalse(press(Key.K, ctrl = true, context = DesktopKeymapContext.IDLE))

        assertFalse(created, "a key without a chord of its own runs nothing")
    }

    @Test
    fun the_chord_that_leaves_the_app_is_not_a_command() {
        publish(global = listOf(command(DesktopCommandKeys.TaskCreate) {}))

        assertTrue(press(Key.Q, ctrl = true, context = DesktopKeymapContext.IDLE))

        assertTrue(quit, "the chord that leaves the app is answered by the window")
    }

    @Test
    fun the_scopes_say_when_a_chord_is_offered() {
        val config =
            keymapConfig(
                global =
                    listOf(
                        command(DesktopCommandKeys.PaletteOpen) {},
                        command(DesktopCommandKeys.TaskCreate) {},
                    ),
                surface = listOf(command(TaskCommandKeys.ToggleComplete) {}),
            )

        assertEquals(
            listOf(DesktopCommandKeys.PaletteOpen.id.value),
            config.scope(DesktopKeymapScopes.Any)?.bindings?.map { it.actionId.value },
            "the chord of the palette stays available in every context",
        )
        assertEquals(
            listOf(DesktopCommandKeys.TaskCreate.id.value),
            config.scope(DesktopKeymapScopes.Idle)?.bindings?.map { it.actionId.value },
            "the chords of the app are offered when the keyboard is free",
        )
        assertEquals(
            listOf(TaskCommandKeys.ToggleComplete.id.value),
            config.scope(DesktopKeymapScopes.Screen)?.bindings?.map { it.actionId.value },
            "the chords of the screen on top are offered below the chords of the app",
        )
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

    /** A command of the app that does nothing but remember that it ran. */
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
        shift: Boolean = false,
        context: DesktopKeymapContext,
    ): Boolean {
        val claimed = keymap.handle(keyEvent(key, KeyEventType.KeyDown, ctrl, shift), context)
        keymap.handle(keyEvent(key, KeyEventType.KeyUp, ctrl, shift), context)
        return claimed
    }

    /**
     * The key event of a key press.
     *
     * The event is built the way the platform builds it: the key, the kind of
     * the event, the character the key produces and the modifiers that were
     * held down.
     */
    @OptIn(InternalComposeUiApi::class)
    private fun keyEvent(
        key: Key,
        type: KeyEventType,
        ctrl: Boolean,
        shift: Boolean,
    ): KeyEvent =
        KeyEvent(
            key = key,
            type = type,
            codePoint = codePointOf(key),
            isCtrlPressed = ctrl,
            isShiftPressed = shift,
            isAltPressed = false,
        )

    /**
     * The character the platform reports for a key.
     *
     * The letters are the ASCII range of the upper case: the platform reports
     * the character of the layout, and the control modifier is reported
     * beside it.
     */
    private fun codePointOf(key: Key): Int {
        val platformCode = (key.keyCode and 0xFFFFFFFFL).toInt()
        return when {
            platformCode in 'A'.code..'Z'.code -> platformCode
            platformCode in 'a'.code..'z'.code -> platformCode - ('a'.code - 'A'.code)
            platformCode in '0'.code..'9'.code -> platformCode
            else -> 0
        }
    }
}
