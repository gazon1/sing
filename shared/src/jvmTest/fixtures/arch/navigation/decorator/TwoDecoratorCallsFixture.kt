package com.singularity.todo.arch.fixture.decorator

import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator

/**
 * A file that calls the ViewModel-store decorator twice.
 *
 * One importing file, two call sites: the control that shows the gate counting
 * the calls and not the files.
 */
@Suppress("unused")
class TwoDecoratorCallsFixture {
    /** The first decorator this file creates. */
    val first = rememberViewModelStoreNavEntryDecorator<Any>()

    /** The second decorator this file creates. */
    val second = rememberViewModelStoreNavEntryDecorator<Any>()
}
