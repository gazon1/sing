package com.singularity.todo.core.adk

/**
 * The names the runtime knows the app's agent by.
 *
 * They are in one place because they are in two: the agent is named for the events it writes,
 * and the memory of a conversation is keyed by the name of the conversation. A name that is
 * spelled twice is a name that can drift, and a drifted name is a conversation the runtime does
 * not remember.
 */
internal object AdkNames {
    /** The name the agent is known by — the author of the events it writes. */
    const val AGENT = "singularity-todo"

    /** The name the runs are made under. */
    const val APP = "singularity-todo"

    /** Default identity for one-shot runs. Named conversations use their scoped owner. */
    const val USER = "user"
}
