package com.singularity.todo.shell.commands

import com.singularity.todo.core.commands.CommandKey
import com.singularity.todo.feature.tasks.presentation.commands.TaskCommandKeys
import io.github.gazon1.keymap.core.KeySequence
import io.github.gazon1.keymap.core.parseKeySequence

/**
 * The chords of the commands of the desktop shell.
 *
 * This is the one table that says which key runs which command. The window
 * menu shows the chord beside the entry that runs the command, and the
 * keyboard resolves the chord against it, so the menu and the keyboard cannot
 * disagree about which key does what.
 *
 * The table lives in the desktop layer because the chords are a desktop
 * concern: the command model in commonMain knows nothing about the keyboard.
 * The chords are written in the notation of the keymap runtime, which is the
 * notation the runtime parses and the notation the runtime prints.
 *
 * The table is keyed by the *key* of the command and not by its name: the key
 * is the identity of the command, and two commands that go by the same name
 * are two commands with two chords of their own.
 *
 * The table is a class so that the chords of a command that is not one of the
 * app's own can be handed in — the test that proves the identity of a command
 * survives the keyboard needs two commands of the same name, and the two
 * commands of the app share no name. The table of the app itself is
 * [Default].
 */
internal class DesktopKeymapBindings(
    private val chords: Map<CommandKey<*>, String>,
    private val alwaysAvailable: Set<CommandKey<*>> = emptySet(),
) {
    /**
     * The chords of the commands, parsed once.
     *
     * The notation is parsed when the table is built and not on every key
     * press: a chord that cannot be parsed is a mistake in this file, and it
     * is a mistake that a test sees at once.
     */
    private val sequences: Map<CommandKey<*>, KeySequence> =
        chords.mapValues { (_, notation) -> parseKeySequence(notation) }

    /** The chord of the command, as a person reads it, or null when it has none. */
    fun chord(key: CommandKey<*>): String? = chords[key]

    /** The parsed chord of the command, or null when it has none. */
    fun sequence(key: CommandKey<*>): KeySequence? = sequences[key]

    /** Whether the chord of the command stays available in every context. */
    fun isAlwaysAvailable(key: CommandKey<*>): Boolean = key in alwaysAvailable

    companion object {
        /** The chord that opens the command palette. */
        const val PALETTE_OPEN = "Ctrl+Shift+P"

        /** The chord that leaves the app. */
        const val QUIT = "Ctrl+Q"

        /**
         * The chords of the commands of the desktop shell.
         *
         * This is the table the window menu reads, the table the palette
         * prints, and the table the resolver of the keyboard runs against.
         */
        val Default: DesktopKeymapBindings =
            DesktopKeymapBindings(
                chords =
                    mapOf<CommandKey<*>, String>(
                        DesktopCommandKeys.PaletteOpen to PALETTE_OPEN,
                        DesktopCommandKeys.TaskCreate to "Ctrl+N",
                        DesktopCommandKeys.SearchOpen to "Ctrl+F",
                        DesktopCommandKeys.SettingsOpen to "Ctrl+,",
                        TaskCommandKeys.ToggleComplete to "Ctrl+Enter",
                        TaskCommandKeys.EditTitle to "Ctrl+E",
                        TaskCommandKeys.ScheduleToday to "Ctrl+1",
                        TaskCommandKeys.ScheduleTomorrow to "Ctrl+2",
                        TaskCommandKeys.ScheduleOpen to "Ctrl+D",
                        TaskCommandKeys.PriorityOpen to "Ctrl+P",
                        TaskCommandKeys.Delete to "Ctrl+Backspace",
                    ),
                // The palette's own chord is the exception to the rule that a
                // shortcut stands down while a field owns the keyboard: it
                // opens an overlay over the screen and takes no keystroke
                // away from the person typing. Every other chord navigates
                // away from the field or writes to what is on screen, and a
                // chord that fires while the person is typing takes the
                // keystroke away.
                alwaysAvailable = setOf(DesktopCommandKeys.PaletteOpen),
            )
    }
}
