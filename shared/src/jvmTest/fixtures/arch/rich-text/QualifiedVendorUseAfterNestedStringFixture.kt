package com.singularity.todo.feature.tasks.fixture

/**
 * A file that names the editor library after a nested string.
 *
 * The expression in a template may hold a string of its own, and the string
 * closes back into the template. A scanner that closed it into the code instead
 * would read the outer quote as a new string, and everything after it — the use
 * included — would be text.
 *
 * See [VendorImportOutsideAdapterFixture] for why this file lives outside the
 * Kotlin source path and why its path does not mirror its package.
 */
@Suppress("unused")
class QualifiedVendorUseAfterNestedStringFixture {
    /** The library's state, named in full, after a nested string. */
    val state =
        "${"inner"}" +
            com.mohamedrejeb.richeditor.model
                .RichTextState()
}
