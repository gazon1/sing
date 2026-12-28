package com.singularity.todo.shell.commands

import com.singularity.todo.core.commands.CommandId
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
 */
internal object DesktopKeymapBindings {
    /** The chord that opens the command palette. */
    const val PALETTE_OPEN = "Ctrl+Shift+P"

    /** The chord that leaves the app. */
    const val QUIT = "Ctrl+Q"

    /**
     * The chords that stay available whatever the context is.
     *
     * The palette's own chord is the exception to the rule that a shortcut
     * stands down while a field owns the keyboard: it opens an overlay over
     * the screen and takes no keystroke away from the person typing. Every
     * other chord navigates away from the field or writes to what is on
     * screen, and a chord that fires while the person is typing takes the
     * keystroke away.
     */
    private val alwaysAvailable: Set<CommandId> = setOf(DesktopCommandKeys.PaletteOpen.id)

    /** The chord of every command that has one, by command id. */
    private val chords: Map<CommandId, String> =
        mapOf(
            DesktopCommandKeys.PaletteOpen.id to PALETTE_OPEN,
            DesktopCommandKeys.TaskCreate.id to "Ctrl+N",
            DesktopCommandKeys.SearchOpen.id to "Ctrl+F",
            DesktopCommandKeys.SettingsOpen.id to "Ctrl+,",
            TaskCommandKeys.ToggleComplete.id to "Ctrl+Enter",
            TaskCommandKeys.EditTitle.id to "Ctrl+E",
            TaskCommandKeys.ScheduleToday.id to "Ctrl+1",
            TaskCommandKeys.ScheduleTomorrow.id to "Ctrl+2",
            TaskCommandKeys.ScheduleOpen.id to "Ctrl+D",
            TaskCommandKeys.PriorityOpen.id to "Ctrl+P",
            TaskCommandKeys.Delete.id to "Ctrl+Backspace",
        )

    /**
     * The chords of the commands, parsed once.
     *
     * The notation is parsed when the table is built and not on every key
     * press: a chord that cannot be parsed is a mistake in this file, and it
     * is a mistake that a test sees at once.
     */
    private val sequences: Map<CommandId, KeySequence> =
        chords.mapValues { (_, notation) -> parseKeySequence(notation) }

    /** The chord of the command, as a person reads it, or null when it has none. */
    fun chord(commandId: CommandId): String? = chords[commandId]

    /** The parsed chord of the command, or null when it has none. */
    fun sequence(commandId: CommandId): KeySequence? = sequences[commandId]

    /** Whether the chord of the command stays available in every context. */
    fun isAlwaysAvailable(commandId: CommandId): Boolean = commandId in alwaysAvailable
}
