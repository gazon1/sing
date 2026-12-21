package com.singularity.todo.feature.notes.domain.fixture

/**
 * A file that reaches the rich-text **UI** from a domain package, without an
 * import.
 *
 * The import list is not the only way into a package: a fully qualified use
 * needs no import at all. A rule that watched only the imports would let this
 * file through — the same second door the vendor rule has to watch, and the
 * same door a rule about a *package* has to watch as well.
 *
 * See [VendorImportOutsideAdapterFixture] for why this file lives outside the
 * Kotlin source path and why its path does not mirror its package.
 */
@Suppress("unused")
class RichTextUiUsedByQualifiedNameInDomainFixture {
    /** The editor's session, named in full, from a model. */
    fun html(session: com.singularity.todo.core.ui.rich.EditorSession): String = session.html
}
