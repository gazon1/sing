package com.singularity.todo.feature.tasks.fixture

/**
 * A file that names the editor library inside a string template.
 *
 * The code inside `${ }` is code, and a comment inside it may hold a brace. A
 * scanner that read that brace as the end of the interpolation would leave the
 * rest of the line in the string — and the use would walk through the gate.
 *
 * See [VendorImportOutsideAdapterFixture] for why this file lives outside the
 * Kotlin source path and why its path does not mirror its package.
 */
@Suppress("unused")
class QualifiedVendorUseInTemplateFixture {
    /** The library's state, named in full, inside a template's expression. */
    val state =
        "${
            // }
            com.mohamedrejeb.richeditor.model.RichTextState()
        }"
}
