package com.singularity.todo.core.ui.rich

import com.mohamedrejeb.richeditor.model.RichTextState

/**
 * A file that names the editor library *inside* the adapter package.
 *
 * The adapter is the one place that may name the library, so this file must not
 * be an offender. Without it, a gate that flagged everything would pass.
 *
 * See [VendorImportOutsideAdapterFixture] for why this file lives outside the
 * Kotlin source path and why its path does not mirror its package.
 */
@Suppress("unused")
class VendorImportInsideAdapterFixture {
    /** The library's state, built where it is allowed. */
    val state: RichTextState = RichTextState()
}
