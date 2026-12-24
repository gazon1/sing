package com.singularity.todo.arch.fixture.decorator

/**
 * A file that calls the ViewModel-store decorator by its full name.
 *
 * The call needs no import, so a gate that counted the imports would report
 * nothing at all here.
 */
@Suppress("unused")
class FullyQualifiedDecoratorCallFixture {
    /** The decorator this file creates, named in full. */
    val decorator =
        androidx.lifecycle.viewmodel.navigation3
            .rememberViewModelStoreNavEntryDecorator<Any>()
}
