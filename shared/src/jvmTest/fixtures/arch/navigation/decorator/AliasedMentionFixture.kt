package com.singularity.todo.arch.fixture.decorator

import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator as createStoreDecorator

/**
 * A file that talks about the aliased decorator without calling it.
 *
 * The name appears in this KDoc, in a line comment and in a string. None of
 * them is a call: the parser tells a mention from a call, whatever the call is
 * named. The reference below names the function without calling it.
 */
@Suppress("unused")
class AliasedMentionFixture {
    /** A name in a string is not a call either. */
    val mention = "createStoreDecorator()"

    /** A reference names the function without calling it. */
    val reference = ::createStoreDecorator

    // createStoreDecorator() in a comment is not a call.
    private fun documentation(): String = mention
}
