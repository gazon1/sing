package com.singularity.todo.feature.notes.domain.fixture

import com.singularity.todo.core.ui.rich.EditorSession as Session

/**
 * A file that reaches for the rich-text **UI** from a domain package, behind an
 * alias.
 *
 * The rule this file exists for is about the *layers*, and an alias does not
 * change the layer: the alias names the same package the plain import names,
 * and a model that reaches for the screens under a short name reaches for the
 * screens all the same.
 *
 * See [VendorImportOutsideAdapterFixture] for why this file lives outside the
 * Kotlin source path and why its path does not mirror its package.
 */
@Suppress("unused")
class AliasRichTextUiImportedByDomainFixture {
    /** The editor's session, held by a model under an alias. */
    fun html(session: Session): String = session.html
}
