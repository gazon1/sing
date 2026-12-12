package com.singularity.todo.feature.notes.fixture

/**
 * A file that reaches for the session's own state.
 *
 * The library's type is not the only way to break the boundary: a session that
 * handed its state out — as a property, however it was spelled — would let a
 * feature write to the document behind the session's back, and the session's
 * baseline would no longer mean what it says. The gate watches the name of that
 * state as well as the library's type.
 *
 * See [VendorImportOutsideAdapterFixture] for why this file lives outside the
 * Kotlin source path and why its path does not mirror its package.
 */
@Suppress("unused")
class StateSeamOutsideAdapterFixture {
    /** The document, taken from the session instead of asked for. */
    fun read(session: com.singularity.todo.core.ui.rich.EditorSession): String = session.richTextState.toHtml()
}
