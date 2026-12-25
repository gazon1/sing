package com.singularity.todo.feature.tasks.presentation.screen

import com.singularity.todo.feature.nav.*
import some.allowed.nav.rememberAppNavBackStack

/**
 * A feature screen whose `rememberAppNavBackStack` is the one it imports by name.
 *
 * The same rule as for a type: an explicit import wins over a star import, so
 * the call below reaches for `some.allowed.nav` and never for the app's own
 * stack factory.
 *
 * A gate that matches the short name against the star-imported package would
 * read the call as a call of the app's own stack factory and refuse a file that
 * breaks no rule.
 *
 * The file is named `…Test.kt` so the component analysis files it with the test
 * population and not with the module's production code — see the sibling
 * fixture.
 */
@Suppress("unused")
fun createAppNavigationStack(): Any = rememberAppNavBackStack()
