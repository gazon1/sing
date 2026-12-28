package com.singularity.todo.core.commands

import androidx.compose.runtime.Immutable
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

/**
 * A command as a list of commands sees it.
 *
 * The palette draws rows and the search matches words: it needs the identity
 * of a command, the words a person reads and the words a person would search
 * for. It needs nothing else — and what it does not need, it does not get.
 * The payload of a command is a thing of the command that owns it, and the
 * handler is the command's own business: a list that could name a payload
 * could also build one, and a row that could build a payload would be a
 * second place where the business of a command is decided.
 *
 * So the entry is a projection: it carries what the list needs to draw and to
 * search, and it carries the answer to the one question the list asks —
 * whether the command can run right now.
 *
 * The availability is a question and not a value: the answer is read when the
 * list reads it, so a command that stopped being possible is not offered any
 * more, and a command that became possible is offered without waiting for
 * anybody to publish it again.
 *
 * @param key the identity of the command — the key itself, and not its name.
 *   The list names the command by this and nothing else; the command is run
 *   through the dispatcher, and the dispatcher finds it by the key.
 * @param title the words a person reads.
 * @param keywords the words the search matches on besides the title.
 * @param availability whether the command can run right now.
 */
@Immutable
class CommandEntry internal constructor(
    val key: CommandKey<*>,
    val title: String,
    val keywords: ImmutableList<String> = persistentListOf(),
    private val availability: () -> Boolean,
) {
    /**
     * The name of the command.
     *
     * The name is what a person reads and what the docs and the tests write
     * down; it is not the identity of the command, and two commands may carry
     * the same name. The identity is the [key].
     */
    val id: CommandId get() = key.id

    /** Whether the command can run right now. */
    val isAvailable: Boolean get() = availability()

    override fun toString(): String = id.value
}
