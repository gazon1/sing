package com.singularity.todo.feature.tasks.presentation.screen

import com.singularity.todo.feature.nav.LocalAppNavigator

/**
 * A feature screen that opens another feature's destination.
 *
 * The sanctioned cross-feature path. It must stay allowed — a rule that
 * refused it would forbid the architecture instead of protecting it.
 */
@Suppress("unused")
class LocalAppNavigatorFixture {
    /** The app-level callback the screen navigates through. */
    val navigator: LocalAppNavigator? = null
}
