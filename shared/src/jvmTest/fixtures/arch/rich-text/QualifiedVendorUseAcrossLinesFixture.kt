package com.singularity.todo.feature.tasks.fixture

/**
 * A file that names the editor library across a line break.
 *
 * Kotlin lets a qualified name span lines: the dot may sit on the next line.
 * A rule that looked for the package as one contiguous string would read this
 * file as one that names nothing — and the use would walk through the gate.
 *
 * See [VendorImportOutsideAdapterFixture] for why this file lives outside the
 * Kotlin source path and why its path does not mirror its package.
 */
@Suppress("unused")
class QualifiedVendorUseAcrossLinesFixture {
    /** The library's state, named in full, with the dot on the next line. */
    val state =
        com.mohamedrejeb
            .richeditor.model
            .RichTextState()
}
