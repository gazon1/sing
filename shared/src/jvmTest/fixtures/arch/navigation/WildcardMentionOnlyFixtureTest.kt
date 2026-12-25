package com.singularity.todo.feature.tasks.presentation.screen

import com.singularity.todo.feature.nav.*

/**
 * A feature screen that *mentions* the app's navigation state without using it.
 *
 * A KDoc that names a type is not a use of it, and a string that holds the name
 * is not a use either — the parser knows the difference, and a scanner that
 * removed comments with a regular expression would not.
 *
 * The file is named `…Test.kt` so the component analysis files it with the test
 * population and not with the module's production code — see the sibling
 * fixture.
 */
@Suppress("unused")
class WildcardMentionOnlyFixtureTest {
    /** The name of the type — a mention in prose, not a use. */
    val typeName: String = "Nav3State"

    /** The prose that names the type: `Nav3State` is mentioned, never used. */
    val prose: String = "the screen never reads a Nav3State"
}
