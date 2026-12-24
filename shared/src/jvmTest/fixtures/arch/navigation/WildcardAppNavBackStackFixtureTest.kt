package com.singularity.todo.feature.tasks.presentation.screen

import com.singularity.todo.feature.nav.*

/**
 * A feature screen that reaches the app's navigation core through a star import
 * and calls the app's own stack factory by its short name.
 *
 * The function is forbidden by name, and the star import hides the name the
 * import list would have carried.
 *
 * The file is named `…Test.kt` so the component analysis files it with the test
 * population and not with the module's production code — see the sibling
 * fixture.
 */
@Suppress("unused")
fun createAppNavigationStack(): Any = rememberAppNavBackStack()
