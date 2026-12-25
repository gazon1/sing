package com.singularity.todo.feature.tasks.presentation.screen

import com.singularity.todo.feature.nav.*

/**
 * A feature screen that declares a type whose name coincides with a forbidden
 * one.
 *
 * The declaration shadows the import: the name the file uses is its own, and a
 * gate that read the use as a use of the imported symbol would refuse a file
 * that breaks no rule at all.
 *
 * The file is named `…Test.kt` so the component analysis files it with the test
 * population and not with the module's production code — see the sibling
 * fixture.
 */
@Suppress("unused")
class Nav3State {
    /** The screen's own state — nothing to do with the app's navigation core. */
    val value: Int = 0
}

/** A use of the file's own type, not of the imported one. */
@Suppress("unused")
val localState: Nav3State = Nav3State()
