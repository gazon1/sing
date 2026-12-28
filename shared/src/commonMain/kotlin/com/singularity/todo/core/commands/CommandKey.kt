package com.singularity.todo.core.commands

import androidx.compose.runtime.Immutable

/**
 * The identity of a command, together with the type of the payload it takes.
 *
 * The key is what ties the three halves of a command together: the words a
 * person reads, the payload the command acts on, and the handler that runs
 * it. The payload's type is a part of the key, so a command that is handed
 * the wrong payload does not compile — the compiler reads the key and the
 * payload at the same call site and refuses the pair.
 *
 * The key is the identity at runtime as well. Two keys with the same id are
 * two keys: the id is a name, and a name is not the thing. A registry that
 * matched commands by their name would let the handler of one payload type be
 * run with the payload of another, and the type parameter is exactly what
 * says that this cannot happen.
 *
 * A key is declared by the feature that owns the command — there is no
 * catalogue of all the commands of the app, and a feature may declare a key
 * of its own without telling anyone.
 *
 * @param id the stable identity, shared by every adapter that runs the command.
 * @param P the type of the payload the command takes.
 */
@Immutable
class CommandKey<P : Any>(val id: CommandId) {
    override fun toString(): String = id.value
}

/**
 * The payload of a command that takes none.
 *
 * A command that acts on the screen it is published by — complete *this*
 * task, open *this* sheet — reads what it acts on when it runs, and carries
 * nothing at all. Such a command says so with this type instead of with a
 * nullable payload that every handler would have to check.
 */
data object NoPayload

/**
 * What a command does when it runs.
 *
 * The handler receives the payload of its own type and nothing else: a
 * handler of a command that takes a date cannot be handed a task id, because
 * the compiler reads the key of the command and the payload of the call at
 * the same place.
 *
 * @param P the type of the payload the handler takes.
 */
fun interface CommandHandler<in P : Any> {
    /** Runs the command on the payload. */
    fun handle(payload: P)
}
