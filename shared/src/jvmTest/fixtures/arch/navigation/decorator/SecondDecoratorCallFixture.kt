package com.singularity.todo.arch.fixture.decorator

import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator

/**
 * A second file that calls the ViewModel-store decorator.
 *
 * One call in each of two files is two call sites — the control that shows the
 * gate reading every production file and not only the first one.
 */
@Suppress("unused")
class SecondDecoratorCallFixture {
    /** The decorator this file creates. */
    val decorator = rememberViewModelStoreNavEntryDecorator<Any>()
}
