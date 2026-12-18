package com.singularity.todo.feature.notes.domain

import com.singularity.todo.core.richtext.RichTextCodec
import com.singularity.todo.feature.notes.domain.logic.extractOutgoingLinks

/**
 * Pure HTML↔Markdown and outgoing-link conversions.
 * Lives outside the VM so HTML parsing and rich-editor construction don't pollute orchestration logic.
 * Tested in commonTest.
 *
 * This is the Notes-facing façade over the rich-text boundary: the notes domain
 * asks for HTML or for Markdown and never learns which library produces either.
 * The conversions themselves live in [RichTextCodec], the one package allowed to
 * name the editor library, so swapping the library does not reach into Notes.
 *
 * The codec lives in `core/richtext` and not in a UI package: this mapper is in
 * the domain, and the domain does not depend on the screens. The dependency runs
 * from the domain down to the engine, not up from the domain into the UI.
 *
 * ## Why a façade and not direct calls to [RichTextCodec]
 *
 * Every caller of these conversions is a Notes caller — the AI tools, the seed
 * writer, the rewrite watcher, the note editor — and each of them asks the same
 * question in the same vocabulary. The façade keeps that vocabulary stable and
 * keeps the search for "who converts markdown in this project" answerable from
 * one file. It is not an abstraction: it is a name for the Notes' own conversion
 * policy, and there is exactly one implementation of it.
 *
 * ## Platform availability
 *
 * [toHtml] and [toMarkdown] need the editor's serialiser, which is available on
 * Android and Desktop Compose. For the AI tool path (JVM), the rich-editor
 * artifact is loaded via `rich-editor-compose` on Desktop and via the Compose
 * classpath on Android (tools are JVM-only in practice — the model transport runs on the
 * server/JVM, not on Android).
 */
object NoteContentMapper {
    /**
     * Converts markdown to canonical HTML.
     * Used by [com.singularity.todo.feature.ai.tools.CreateNoteTool] to store notes
     * with the canonical `bodyHtml` representation.
     */
    fun toHtml(markdown: String): String = RichTextCodec.markdownToHtml(markdown)

    /**
     * Converts the editor's HTML back to markdown for export.
     * Used when migrating legacy notes or when the markdown representation is needed.
     */
    fun toMarkdown(html: String): String = RichTextCodec.htmlToMarkdown(html)

    /**
     * Extracts `note://...` / `task://...` URLs from the editor HTML,
     * ready for [com.singularity.todo.feature.notes.domain.port.NotesRepository.setOutgoingLinks].
     */
    fun outgoingLinkUrls(html: String): List<String> = extractOutgoingLinks(html).map { it.url }
}
