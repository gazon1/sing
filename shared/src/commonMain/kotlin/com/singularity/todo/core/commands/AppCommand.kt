package com.singularity.todo.core.commands

import androidx.compose.runtime.Immutable
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

/**
 * What a command *is*, apart from whether it can run right now.
 *
 * The description is the half of a command that does not change with the
 * screen: the id and the words a person reads. Whether the command can run,
 * and what it does when it runs, belong to the action (see [CommandAction]) —
 * the two are separate so
 * that the same description can be offered by two screens that execute it
 * differently, and so that the availability of a command is asked at the
 * moment the command is about to run rather than at the moment it was listed.
 *
 * @param key the identity of the command, together with the type of the
 *   payload it takes. The description borrows the identity from the key, so
 *   the words a person reads and the payload the command acts on cannot
 *   drift apart: there is one name for the command, and it is the key.
 * @param title the words a person reads: the palette row and the shortcut's
 *   tooltip are the same string.
 * @param keywords the words the search matches on besides the title — the
 *   synonyms a person would type that the title does not carry. The list is a
 *   persistent one: the command is immutable, and a raw list in an immutable
 *   class is a promise the compiler does not check.
 */
@Immutable
data class AppCommand<P : Any>(
    val key: CommandKey<P>,
    val title: String,
    val keywords: ImmutableList<String> = persistentListOf(),
) {
    /** The stable identity of the command. */
    val id: CommandId get() = key.id
}
