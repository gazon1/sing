package com.singularity.todo.feature.tasks.presentation.screen

import com.singularity.todo.feature.nav.*

/**
 * A feature screen whose local declaration names the imported function inside
 * its own initializer.
 *
 * A declaration is not in reach inside its own initializer: the name it
 * declares is not yet in scope there, so the call below reaches for the star
 * import — and the app's own stack factory is a use the gate has to refuse.
 * The compiler agrees: `val helper = helper(start)` calls the imported
 * function, and the local variable is only in reach below the declaration.
 *
 * The use below the declaration is the local one, and the gate must leave it
 * alone — so this file carries exactly one offence.
 *
 * The file is named `…Test.kt` so the component analysis files it with the test
 * population and not with the module's production code — see the sibling
 * fixture.
 */
@Suppress("unused")
fun ownScope(start: Any): Any {
    val rememberAppNavBackStack = rememberAppNavBackStack(start)
    return rememberAppNavBackStack
}
