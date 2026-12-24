package com.singularity.todo.feature.tasks.presentation.screen

import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey

/**
 * A feature screen that imports the Navigation 3 runtime.
 *
 * The obvious door: the type is imported by name. A gate that reads the code
 * has to refuse it.
 */
@Suppress("unused")
class ImportedNavBackStackFixture {
    /** The stack the screen holds — the thing a screen may not hold. */
    val stack: NavBackStack<NavKey>? = null
}
