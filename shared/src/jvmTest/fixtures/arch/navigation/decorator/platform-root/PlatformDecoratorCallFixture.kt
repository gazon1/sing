package com.singularity.todo.arch.fixture.platform

import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator

/**
 * A platform production file that calls the ViewModel-store decorator.
 *
 * It stands in for a platform root: the platform sources are read the same way
 * the shared ones are, and a call site in `jvmMain` is as much a second source
 * as one in `commonMain`.
 */
@Suppress("unused")
class PlatformDecoratorCallFixture {
    /** The decorator this file creates. */
    val decorator = rememberViewModelStoreNavEntryDecorator<Any>()
}
