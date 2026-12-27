package com.singularity.todo.core.commands

/**
 * A command as the current screen offers it: what it is, whether it can run
 * right now, and what it does when it runs.
 *
 * The availability is asked *every time it is needed* rather than stored. A
 * command that was listed a moment ago may have stopped being possible — the
 * task it acts on was closed, the selection was cleared, the sheet it opens is
 * already open — and a command that runs on a stale answer writes to a world
 * that is no longer there. So the answer is a question, asked again at the
 * moment the command is about to run.
 *
 * The action is a closure, and the closure reads the state it needs when it
 * runs: the task id it acts on is read from the screen's state at that moment,
 * not captured when the action was built.
 */
class CommandAction(
    val command: AppCommand,
    private val availability: () -> Boolean,
    private val action: () -> Unit,
    /**
     * Whether the command takes the person to another screen.
     *
     * A command that navigates ends the screen the person was on, and the
     * destination decides where the focus goes — the focus policy of the screen
     * that is now on top. A command that stays where it is leaves the screen
     * as it was, and the focus belongs where it was.
     */
    val navigates: Boolean = false,
    /**
     * Whether the command takes the focus for itself.
     *
     * Some commands open a field to type into — "edit the title" turns the
     * title into a field and puts the caret in it. The focus there belongs to
     * the command, not to the screen: the palette hands the focus back to the
     * control it was opened from, and a hand-back would take the caret out of
     * the field the command has just opened.
     */
    val takesFocus: Boolean = false,
) {
    constructor(
        command: AppCommand,
        action: () -> Unit,
        navigates: Boolean = false,
        takesFocus: Boolean = false,
    ) : this(command, { true }, action, navigates, takesFocus)

    /** The stable identity of the command this action runs. */
    val id: CommandId get() = command.id

    /** Whether the command can run right now. */
    val isAvailable: Boolean get() = availability()

    /**
     * Runs the command, if it can run.
     *
     * The availability is asked again here, and a command that cannot run does
     * nothing at all: no write, no navigation, no sheet.
     *
     * @return whether the command ran.
     */
    fun execute(): Boolean {
        if (!isAvailable) return false
        action()
        return true
    }
}
