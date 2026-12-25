package com.singularity.todo.arch.fixture.decorator

import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator

/**
 * A file whose own function hides the import where the call stands.
 *
 * The class declares a member of the same name, and the member is visible
 * inside the class — so the call below is a call of the file's own function.
 * The import is there, but the file never reaches through it.
 */
@Suppress("unused")
class LocalShadowDecoratorCallFixture {
    /** The file's own function — it hides the import where the call stands. */
    fun rememberViewModelStoreNavEntryDecorator(): Any = Any()

    /** The file's own function, called. */
    val decorator = rememberViewModelStoreNavEntryDecorator()
}
