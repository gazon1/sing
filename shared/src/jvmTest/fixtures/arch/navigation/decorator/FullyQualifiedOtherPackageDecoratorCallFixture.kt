package com.singularity.todo.arch.fixture.decorator

/**
 * A file that calls another package's function by its full name.
 *
 * The path names the symbol outright, and the symbol is not the decorator: a
 * gate that matched the last segment of the path would report a second source
 * of the ViewModel-store decorator that does not exist.
 */
@Suppress("unused")
class FullyQualifiedOtherPackageDecoratorCallFixture {
    /** Another package's function, named in full. */
    val decorator = com.example.rememberViewModelStoreNavEntryDecorator<Any>()
}
