package com.singularity.todo.feature.nav

import androidx.navigation3.runtime.NavBackStack

/**
 * The app's navigation core.
 *
 * The state, the stacks and the policy live here, and they have to be able to
 * name the Navigation 3 runtime: the infrastructure is what the runtime is for.
 */
@Suppress("unused")
class NavigationInfrastructureFixture {
    /** The stack the infrastructure owns. */
    val stack: NavBackStack<Any>? = null
}
