package com.singularity.todo.feature.tasks.presentation.screen

import com.singularity.todo.feature.nav.*

/**
 * A feature screen whose local function calls itself.
 *
 * A local function sees its own name in its body — the name is the file's own
 * there, and the gate must leave the file alone. The body of a function is not
 * an initializer: the name is in reach where the body is written, and a gate
 * that reads the body as an initializer would call the recursive call a use of
 * the imported symbol.
 *
 * The file is named `…Test.kt` so the component analysis files it with the test
 * population and not with the module's production code — see the sibling
 * fixture.
 */
@Suppress("unused")
fun ownScope(): Int {
    fun rememberAppNavBackStack(): Int = rememberAppNavBackStack()
    return rememberAppNavBackStack()
}
