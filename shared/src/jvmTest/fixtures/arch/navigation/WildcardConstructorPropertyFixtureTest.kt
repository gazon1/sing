package com.singularity.todo.feature.tasks.presentation.screen

import com.singularity.todo.feature.nav.*

/**
 * A feature screen whose constructor *property* is used as a name in a member
 * function.
 *
 * A `val` constructor parameter is a property of the class: the whole class
 * sees it, the member function included. The name there is the file's own, and
 * the gate must leave the file alone.
 *
 * The file is named `…Test.kt` so the component analysis files it with the test
 * population and not with the module's production code — see the sibling
 * fixture.
 */
@Suppress("unused")
class WildcardConstructorPropertyFixtureTest(
    @Suppress("unused") val rememberAppNavBackStack: Any,
) {
    /** The member function sees the class's own property. */
    fun read(): Any = rememberAppNavBackStack
}
