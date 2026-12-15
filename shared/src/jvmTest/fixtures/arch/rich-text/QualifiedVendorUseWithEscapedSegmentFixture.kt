package com.singularity.todo.feature.tasks.fixture

/**
 * A file that names the editor library through an escaped package segment.
 *
 * Kotlin lets an identifier be written in backticks, and a package segment is
 * an identifier: `com.`mohamedrejeb`.richeditor` names the same package as
 * `com.mohamedrejeb.richeditor`. A rule that compared the spelling would read
 * the escaped one as a different package — and let the use through.
 *
 * See [VendorImportOutsideAdapterFixture] for why this file lives outside the
 * Kotlin source path and why its path does not mirror its package.
 */
@Suppress("unused")
class QualifiedVendorUseWithEscapedSegmentFixture {
    /** The library's state, named in full, through an escaped segment. */
    val state =
        com.`mohamedrejeb`.richeditor.model
            .RichTextState()
}
