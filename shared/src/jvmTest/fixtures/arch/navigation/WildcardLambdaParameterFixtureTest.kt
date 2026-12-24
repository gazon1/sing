package com.singularity.todo.feature.tasks.presentation.screen

import com.singularity.todo.feature.nav.*

/**
 * A feature screen whose lambda names a parameter the import also names.
 *
 * A lambda parameter is visible in the lambda's body and nowhere else, so the
 * name below is the lambda's own — the star import is shadowed there, and the
 * gate must leave the file alone.
 *
 * The file is named `…Test.kt` so the component analysis files it with the test
 * population and not with the module's production code — see the sibling
 * fixture.
 */
@Suppress("unused")
fun ownScope(start: Any): Any {
    val mapper: (Any) -> Any = { rememberAppNavBackStack: (Any) -> Any ->
        rememberAppNavBackStack(start)
    }
    return mapper(start)
}
