package com.singularity.todo.feature.notes.domain.fixture

import com.singularity.todo.core.ui.rich.EditorSession

/**
 * A file that reaches for the rich-text **UI** from a domain package.
 *
 * The rule this file exists for is about the *layers*, not about the library: a
 * model may not depend on the screens. The Notes domain once imported the UI
 * package for a serialiser — a conversion that belongs to `core/richtext`, below
 * the UI — and the dependency ran the wrong way round. Nothing about that import
 * looked wrong: the library was hidden behind the adapter, so the domain named a
 * package and a conversion and stopped there.
 *
 * See [VendorImportOutsideAdapterFixture] for why this file lives outside the
 * Kotlin source path and why its path does not mirror its package.
 */
@Suppress("unused")
class RichTextUiImportedByDomainFixture {
    /** The editor's session, held by a model. */
    fun html(session: EditorSession): String = session.html
}
