package com.singularity.todo.core.commands

/**
 * The one path an app command runs through.
 *
 * A keyboard shortcut and the command palette are two ways of *asking* for a
 * command; this is the one way of *running* it. A shortcut that opened the
 * create screen on its own and a palette entry that opened it through the
 * navigator would be two implementations of one command, and they would drift:
 * one would know about a route the other did not, one would carry a
 * confirmation the other did not.
 *
 * The dispatcher is the place where availability is asked the second time. The
 * list a palette drew a moment ago is not authority: the task may be gone, the
 * selection may have changed, the sheet may already be open. So the command is
 * looked up again, asked whether it can run, and only then run.
 */
class CommandDispatcher(private val scope: CommandScopeHolder) {
    /** The command with this id, if the current context offers it. */
    fun find(id: CommandId): CommandAction? = scope.actions.firstOrNull { it.id == id }

    /**
     * Runs the command with this id.
     *
     * @return whether the command ran. A command that is not offered, or that
     *   cannot run any more, runs nothing and says so.
     */
    fun execute(id: CommandId): Boolean {
        val action = find(id) ?: return false
        return action.execute()
    }

    /**
     * Runs the command bound to this shortcut.
     *
     * The binding is looked up among the commands of the current context, so a
     * shortcut that belongs to a screen which is not on top is not run.
     */
    fun executeShortcut(shortcut: CommandShortcut): Boolean {
        val action = scope.actions.firstOrNull { it.command.shortcut == shortcut } ?: return false
        return action.execute()
    }
}
