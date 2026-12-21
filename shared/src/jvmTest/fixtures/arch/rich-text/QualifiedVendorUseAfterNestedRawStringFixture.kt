package com.singularity.todo.feature.tasks.fixture

/**
 * A file that names the editor library after a nested raw string.
 *
 * The raw string closes back into the template that holds it. A scanner that
 * closed it into the code instead would read the outer quote as a new string,
 * and everything after it — the use included — would be text.
 *
 * See [VendorImportOutsideAdapterFixture] for why this file lives outside the
 * Kotlin source path and why its path does not mirror its package.
 */
@Suppress("unused")
class QualifiedVendorUseAfterNestedRawStringFixture {
    /** The library's state, named in full, after a nested raw string. */
    val state =
        "${"""inner"""}" +
            com.mohamedrejeb.richeditor.model
                .RichTextState()
}
