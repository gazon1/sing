package com.singularity.todo.arch.fixture.decorator

import com.example.rememberViewModelStoreNavEntryDecorator

/**
 * A file that calls a function of another package that carries the same name.
 *
 * The name is the decorator's name and the function is not the decorator: the
 * file reaches for `com.example.rememberViewModelStoreNavEntryDecorator`, and
 * a gate that matched the short name would report a second source of the
 * ViewModel-store decorator that does not exist.
 */
@Suppress("unused")
class OtherPackageDecoratorCallFixture {
    /** Another package's function — the same name, another symbol. */
    val decorator = rememberViewModelStoreNavEntryDecorator<Any>()
}
