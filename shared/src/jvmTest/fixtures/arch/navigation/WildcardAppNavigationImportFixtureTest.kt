package com.singularity.todo.feature.tasks.presentation.screen

import com.singularity.todo.feature.nav.*

/**
 * A feature screen that reaches the app's navigation core through a star import.
 *
 * The import names a package, not a symbol — so the import list says nothing
 * about the type the file then uses. The use is the door, and a gate that reads
 * only the imports walks straight through it.
 *
 * The file is named `…Test.kt` so the component analysis files it with the test
 * population and not with the module's production code: the star import names a
 * package that has a second home in the desktop module's tests, and a fixture
 * that exists to be wrong must not wire a component to another one.
 */
@Suppress("unused")
class WildcardAppNavigationImportFixtureTest {
    /** The app's own navigation state — the thing a screen may not hold. */
    val state: Nav3State? = null
}
