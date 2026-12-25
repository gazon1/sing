package com.singularity.todo.arch.fixture.platform

import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator as createStoreDecorator

/**
 * A platform production file that calls the ViewModel-store decorator behind an
 * alias.
 *
 * It stands in for a platform root: the alias has to be resolved by the same
 * reading that reads the platform roots, and a call site in `jvmMain` behind an
 * alias is as much a second source as one in `commonMain`.
 */
@Suppress("unused")
class AliasedPlatformDecoratorCallFixture {
    /** The decorator this file creates, under another name. */
    val decorator = createStoreDecorator<Any>()
}
