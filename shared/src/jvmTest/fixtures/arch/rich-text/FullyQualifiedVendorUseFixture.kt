package com.singularity.todo.feature.tasks.fixture

/**
 * A file that names the editor library without importing it.
 *
 * The import list is not the only way in: a fully qualified use needs no import
 * at all, and a rule that watched only the imports would let it through. This
 * file is the sample for that second door.
 *
 * See [VendorImportOutsideAdapterFixture] for why this file lives outside the
 * Kotlin source path and why its path does not mirror its package.
 */
@Suppress("unused")
class FullyQualifiedVendorUseFixture {
    /** The library's state, named in full. */
    val state: com.mohamedrejeb.richeditor.model.RichTextState =
        com.mohamedrejeb.richeditor.model
            .RichTextState()
}
