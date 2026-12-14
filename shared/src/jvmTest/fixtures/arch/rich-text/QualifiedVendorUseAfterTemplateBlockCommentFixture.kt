package com.singularity.todo.feature.tasks.fixture

/**
 * A file that names the editor library after a block comment inside a template.
 *
 * A block comment may hold a brace, and a brace in a comment is not the end of
 * the interpolation. A scanner that read it as one would leave the rest of the
 * line in the string — and the use would walk through the gate.
 *
 * See [VendorImportOutsideAdapterFixture] for why this file lives outside the
 * Kotlin source path and why its path does not mirror its package.
 */
@Suppress("unused")
class QualifiedVendorUseAfterTemplateBlockCommentFixture {
    /** The library's state, named in full, after a comment that holds a brace. */
    val state =
        "${
            /*
             * }
             */
            com.mohamedrejeb.richeditor.model.RichTextState()
        }"
}
