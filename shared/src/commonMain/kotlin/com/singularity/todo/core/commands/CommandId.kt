package com.singularity.todo.core.commands

import androidx.compose.runtime.Immutable

/**
 * The name of an app command.
 *
 * The id is a contract, the way a wire name is: it names the command for as
 * long as the command exists, and it is what a keyboard shortcut, a palette
 * entry and a test all name the same thing by. Two adapters that answer to
 * two ids for one action are two commands that can drift apart, and a
 * shortcut that opens the palette must reach the same action the palette
 * reaches.
 *
 * The id is a *name*, and a name is not the identity of the command: the
 * identity is the [CommandKey], and two keys may carry the same name. The id
 * is what the docs, the logs and the tests read; the runtime dispatch is done
 * by the key, because a dispatcher that matched the name would run the
 * handler of the other command that goes by it.
 *
 * The value is a dotted path (`task.toggleComplete`), not a display string:
 * the title is a word in a language, and a language can change.
 */
@Immutable
@JvmInline
value class CommandId(val value: String) {
    init {
        require(value.isNotBlank()) { "A command id cannot be blank" }
    }

    override fun toString(): String = value
}
