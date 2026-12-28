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
    fun find(id: CommandId): CommandAction<*>? = scope.actions.firstOrNull { it.id == id }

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
     * Runs the command of this key, which takes no payload.
     *
     * A command that acts on the screen it was published by reads what it
     * acts on when it runs, so the caller has nothing to hand it.
     */
    fun execute(key: CommandKey<NoPayload>): Boolean = execute(key, NoPayload)

    /**
     * Runs the command of this key with the payload the caller names.
     *
     * This is the typed path: the key says what the payload is, and the
     * compiler refuses a payload of another type at the call site. The command
     * is found by the key itself and not by its name, so the handler that runs
     * is the handler of the payload the caller passed.
     *
     * @return whether the command ran.
     */
    fun <P : Any> execute(
        key: CommandKey<P>,
        payload: P,
    ): Boolean {
        val action = scope.actions.firstOrNull { it.key === key } ?: return false
        return action.executeWith(payload)
    }
}
