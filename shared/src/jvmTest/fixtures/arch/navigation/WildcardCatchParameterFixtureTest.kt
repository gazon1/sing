package com.singularity.todo.feature.tasks.presentation.screen

import com.singularity.todo.feature.nav.*

/**
 * A feature screen whose `catch` clause names a parameter the import also
 * names.
 *
 * The parameter of a catch clause is visible in the clause's body and nowhere
 * else, so the name below is the clause's own — the star import is shadowed
 * there, and the gate must leave the file alone.
 *
 * The file is named `…Test.kt` so the component analysis files it with the test
 * population and not with the module's production code — see the sibling
 * fixture.
 */
@Suppress("unused")
fun ownScope(start: Any): Any =
    try {
        start
    } catch (rememberAppNavBackStack: Exception) {
        rememberAppNavBackStack.message.orEmpty()
    }
