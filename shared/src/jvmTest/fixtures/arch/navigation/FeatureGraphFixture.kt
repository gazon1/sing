package com.singularity.todo.feature.tasks.presentation.nav

import androidx.navigation3.runtime.NavBackStack

/**
 * A feature's own graph.
 *
 * A graph is navigation infrastructure: it owns the stack it navigates, and the
 * feature's typed navigator is how a screen reaches it.
 */
@Suppress("unused")
class FeatureGraphFixture {
    /** The stack the graph owns. */
    val stack: NavBackStack<Any>? = null
}
