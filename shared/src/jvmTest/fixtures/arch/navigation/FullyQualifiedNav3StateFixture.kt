package com.singularity.todo.feature.tasks.presentation.screen

/**
 * A feature screen that reaches for the app's own navigation state in full.
 *
 * The forbidden list is a list of exact names, and a name written in full is a
 * use of one of them.
 */
@Suppress("unused")
class FullyQualifiedNav3StateFixture {
    /** The app-level state the screen reads — the state a screen may not read. */
    val state: Any = com.singularity.todo.feature.nav.Nav3State
}
