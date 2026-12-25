package com.singularity.todo.feature.tasks.presentation.screen

import androidx.navigation3.runtime.NavBackStack as Stack

/**
 * A feature screen that imports the Navigation 3 runtime behind an alias.
 *
 * An aliased import is an import: the alias changes the name the file calls the
 * type by, not the type the file reaches for.
 */
@Suppress("unused")
class AliasedNavBackStackFixture {
    /** The stack the screen holds, under another name. */
    val stack: Stack<Any>? = null
}
