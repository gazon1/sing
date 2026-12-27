package com.singularity.todo.core.commands

import androidx.compose.runtime.Immutable

/**
 * The stable identity of an app command.
 *
 * The id is a contract, the way a wire name is: it names the command for as
 * long as the command exists, and it is what a keyboard shortcut, a palette
 * entry and a test all name the same thing by. Two adapters that answer to
 * two ids for one action are two commands that can drift apart, and a
 * shortcut that opens the palette must reach the same action the palette
 * reaches.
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
