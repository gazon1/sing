package com.singularity.todo.feature.notes.fixture

/**
 * A file that names the editor library behind a URL.
 *
 * A URL carries a double slash, and a rule that removed comments with a
 * regular expression would read it as the start of a comment: the rest of the
 * line would go, and the fully qualified use on the next line would never be
 * read at all. This file is the sample for that door.
 *
 * See [VendorImportOutsideAdapterFixture] for why this file lives outside the
 * Kotlin source path and why its path does not mirror its package.
 */
@Suppress("unused")
class FullyQualifiedVendorUseAfterUrlFixture {
    /** A link, in a string. The double slash in it is not a comment. */
    val link: String = "https://example.com/note/1"

    /** The library's state, named in full, on the line after the URL. */
    val state: com.mohamedrejeb.richeditor.model.RichTextState =
        com.mohamedrejeb.richeditor.model
            .RichTextState()
}
