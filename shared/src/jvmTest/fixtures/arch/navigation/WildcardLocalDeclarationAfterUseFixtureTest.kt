package com.singularity.todo.feature.tasks.presentation.screen

import com.singularity.todo.feature.nav.*

/**
 * A feature screen whose local declaration stands *below* the use it hides.
 *
 * A declaration of a block is visible from the point it is made to the end of
 * the block — not above it. The call below stands above the declaration, so at
 * that point the name still reaches for the star import, and the app's own
 * stack factory is a use the gate has to refuse.
 *
 * A gate that reads a block's declarations without their order calls the file
 * clean: the name is declared *somewhere* in the block, so it is never a use.
 *
 * The file is named `…Test.kt` so the component analysis files it with the test
 * population and not with the module's production code — see the sibling
 * fixture.
 */
@Suppress("unused")
fun createAppNavigationStack(start: Any): Any {
    val stack = rememberAppNavBackStack(start)
    val rememberAppNavBackStack = 0
    return stack
}
