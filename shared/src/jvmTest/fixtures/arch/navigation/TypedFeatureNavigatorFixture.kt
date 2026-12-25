package com.singularity.todo.feature.tasks.presentation.screen

import com.singularity.todo.feature.tasks.presentation.nav.TasksNavigator

/**
 * A feature screen that navigates inside its own feature.
 *
 * The sanctioned intra-feature path: the feature's own typed navigator.
 */
@Suppress("unused")
class TypedFeatureNavigatorFixture {
    /** The feature's own navigator. */
    val navigator: TasksNavigator? = null
}
