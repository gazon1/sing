package com.singularity.todo.feature.tasks.presentation.screen

import com.singularity.todo.feature.nav.*
import some.allowed.types.Nav3State

/**
 * A feature screen whose `Nav3State` is the one it imports by name.
 *
 * In Kotlin an explicit import wins over a star import: the star brings every
 * member of `com.singularity.todo.feature.nav` with it, and the explicit import
 * takes the name `Nav3State` for itself. So the type below is the one of
 * `some.allowed.types` — the file never reaches for the app's navigation core.
 *
 * A gate that matches the short name against the star-imported package would
 * read the use as a use of the app's own state and refuse a file that breaks no
 * rule.
 *
 * The file is named `…Test.kt` so the component analysis files it with the test
 * population and not with the module's production code — see the sibling
 * fixture.
 */
@Suppress("unused")
class WildcardExplicitImportTypeOverrideFixtureTest {
    /** The explicitly imported type — the name belongs to it, not to the star. */
    val state: Nav3State? = null
}
