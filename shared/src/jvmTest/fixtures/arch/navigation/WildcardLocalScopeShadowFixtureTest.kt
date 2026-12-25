package com.singularity.todo.feature.tasks.presentation.screen

import com.singularity.todo.feature.nav.*

/**
 * A feature screen whose local declaration shadows the import where it stands.
 *
 * The class declared in this function is the file's own type *inside this
 * function*, and the use below is inside the same scope — so the name never
 * reaches for the star import, and the gate must leave the file alone.
 *
 * The file is named `…Test.kt` so the component analysis files it with the test
 * population and not with the module's production code — see the sibling
 * fixture.
 */
@Suppress("unused")
fun ownScope() {
    class Nav3State

    /** The screen's own type — the declaration shadows the import here. */
    val own: Nav3State? = null
}
