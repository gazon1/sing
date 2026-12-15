package com.singularity.todo.feature.notes.fixture

import com.mohamedrejeb.richeditor.model.RichTextState as VendorState

/**
 * A file that names the editor library behind an **alias**.
 *
 * An aliased import is an import, and the alias changes nothing about what the
 * file reaches for: `VendorState` is the library's state, under another name. A
 * rule that read the import list by name only would either miss the alias or
 * read the alias and stop — and the library would walk through the gate under a
 * short name.
 *
 * See [VendorImportOutsideAdapterFixture] for why this file lives outside the
 * Kotlin source path and why its path does not mirror its package.
 */
@Suppress("unused")
class AliasVendorImportOutsideAdapterFixture {
    /** The library's state, under an alias. */
    val state: VendorState = VendorState()
}
