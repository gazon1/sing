package com.singularity.todo.arch.fixture.decorator

/**
 * A file that talks about the ViewModel-store decorator without calling it.
 *
 * The name appears in this KDoc, in a line comment and in a string. None of
 * them is a call: a gate that counted names would report a second source for the
 * documentation of the decorator.
 */
@Suppress("unused")
class DecoratorMentionFixture {
    /** A name in a string is not a call either. */
    val mention = "rememberViewModelStoreNavEntryDecorator()"

    // rememberViewModelStoreNavEntryDecorator() in a comment is not a call.
    private fun documentation(): String = mention
}
