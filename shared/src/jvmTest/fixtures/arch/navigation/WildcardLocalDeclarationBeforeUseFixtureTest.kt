package com.singularity.todo.feature.tasks.presentation.screen

import com.singularity.todo.feature.nav.*

/**
 * A feature screen whose local declaration stands *above* the use it hides.
 *
 * The declaration is made before the use, so at the point of the use the name
 * is the file's own — the import is shadowed there, and the gate must leave
 * the file alone.
 *
 * The file is named `…Test.kt` so the component analysis files it with the test
 * population and not with the module's production code — see the sibling
 * fixture.
 */
@Suppress("unused")
fun ownScope(): Int {
    val rememberAppNavBackStack = 0
    return rememberAppNavBackStack
}
