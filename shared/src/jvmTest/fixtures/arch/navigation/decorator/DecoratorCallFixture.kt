package com.singularity.todo.arch.fixture.decorator

import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator

/**
 * A file that calls the ViewModel-store decorator once.
 *
 * The one call a source is allowed — the control that shows what a single call
 * looks like to the gate.
 */
@Suppress("unused")
class DecoratorCallFixture {
    /** The decorator this file creates. */
    val decorator = rememberViewModelStoreNavEntryDecorator<Any>()
}
