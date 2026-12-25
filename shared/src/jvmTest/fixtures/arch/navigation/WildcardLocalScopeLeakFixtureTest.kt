package com.singularity.todo.feature.tasks.presentation.screen

import com.singularity.todo.feature.nav.*

/**
 * A feature screen whose local declaration hides nothing outside its own scope.
 *
 * The class declared inside `unrelatedScope` is visible inside that function
 * and nowhere else. The use below it is outside that scope, so the name reaches
 * for the star import — and the app's own navigation state is a use the gate has
 * to refuse.
 *
 * A gate that subtracts the file's declared names from the file's uses reads
 * this file as clean: the name is declared *somewhere*, so it is never a use.
 *
 * The file is named `…Test.kt` so the component analysis files it with the test
 * population and not with the module's production code — see the sibling
 * fixture.
 */
@Suppress("unused")
fun unrelatedScope() {
    class Nav3State
}

/** The app's own navigation state, reached through the star import. */
@Suppress("unused")
fun readAppState(): Nav3State? = null
