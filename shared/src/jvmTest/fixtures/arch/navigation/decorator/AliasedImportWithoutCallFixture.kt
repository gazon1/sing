package com.singularity.todo.arch.fixture.decorator

import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator as createStoreDecorator

/**
 * A file that imports the ViewModel-store decorator behind an alias and never
 * calls it.
 *
 * An import is not a call site: the file reaches for the decorator and calls
 * nothing. The reference below is a reference — it names the function without
 * calling it — and a gate that counted imports would report a second source
 * that does not exist.
 */
@Suppress("unused")
class AliasedImportWithoutCallFixture {
    /** A reference to the decorator — the import is used, the function is not called. */
    val reference = ::createStoreDecorator
}
