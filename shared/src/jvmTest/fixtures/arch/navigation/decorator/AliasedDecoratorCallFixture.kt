package com.singularity.todo.arch.fixture.decorator

import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator as createStoreDecorator

/**
 * A file that calls the ViewModel-store decorator behind an alias.
 *
 * The alias renames the call, not the function: the file reaches for the same
 * decorator as any other file. A gate that reads the name the call is written
 * under sees a function it does not know, and misses the second call site.
 */
@Suppress("unused")
class AliasedDecoratorCallFixture {
    /** The decorator this file creates, under another name. */
    val decorator = createStoreDecorator<Any>()
}
