package com.singularity.todo.core.richtext.fixture

import com.singularity.todo.core.ui.rich.EditorSession

/**
 * A file that reaches the rich-text **UI** from the engine's own package.
 *
 * The engine is *below* the UI: it holds the conversions, and the UI holds the
 * session, the surfaces and the toolbar. "Below" is a claim about the
 * direction of the dependency, and this file is what the rule has to catch —
 * otherwise the two packages may drift into a cycle, and a conversion that
 * needed the toolbar's vocabulary would pull the screen's vocabulary into the
 * model.
 *
 * See [VendorImportOutsideAdapterFixture] for why this file lives outside the
 * Kotlin source path and why its path does not mirror its package.
 */
@Suppress("unused")
class RichTextUiImportedByEngineFixture {
    /** The editor's session, held by the engine. */
    fun html(session: EditorSession): String = session.html
}
