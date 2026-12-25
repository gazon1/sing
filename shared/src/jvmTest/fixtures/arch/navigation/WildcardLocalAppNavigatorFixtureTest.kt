package com.singularity.todo.feature.tasks.presentation.screen

import com.singularity.todo.feature.nav.*

/**
 * A feature screen that reaches a *sanctioned* symbol through a star import.
 *
 * The star import is not the offence: the sanctioned cross-feature path is not
 * an offence either, whatever route it takes. A rule that refused the package
 * would refuse the architecture instead of protecting it.
 *
 * The file is named `…Test.kt` so the component analysis files it with the test
 * population and not with the module's production code — see the sibling
 * fixture.
 */
@Suppress("unused")
class WildcardLocalAppNavigatorFixtureTest {
    /** The app-level callback the screen navigates through. */
    val navigator: LocalAppNavigator? = null
}
