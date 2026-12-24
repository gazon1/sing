package com.singularity.todo.feature.tasks.presentation.screen

import com.singularity.todo.feature.nav.*

/**
 * A feature screen whose plain constructor parameter is used as a name in a
 * member function.
 *
 * A plain constructor parameter lives in the constructor's own scope: it is not
 * a property of the class, so the member function below does not see it. The
 * name there still reaches for the star import — and the app's own stack
 * factory is a use the gate has to refuse.
 *
 * The file is named `…Test.kt` so the component analysis files it with the test
 * population and not with the module's production code — see the sibling
 * fixture.
 */
@Suppress("unused")
class WildcardConstructorParameterFixtureTest(
    @Suppress("unused") rememberAppNavBackStack: Any,
) {
    /** The member function does not see the constructor's parameter. */
    fun createStack(start: Any): Any = rememberAppNavBackStack(start)
}
