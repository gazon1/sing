package com.singularity.todo.core.ui.rich

import com.mohamedrejeb.richeditor.model.RichTextState

/**
 * The conversions that need the editor's own serialiser.
 *
 * HTML is the interchange format at this boundary and Markdown is a projection of
 * it. Both conversions live here, in the one package that is allowed to name the
 * editor library, so the library stays an implementation detail: a caller asks for
 * HTML or for Markdown and never learns how the editor spells either.
 *
 * Plain text is not here. It is a lossy projection of the HTML, and it is computed
 * with plain string work — without the editor at all — so that a list row does not
 * pay for a serialiser it does not need.
 *
 * There is no interface in front of this object: there is one implementation, and a
 * port with one implementation is an indirection without a second use case. The
 * boundary that matters is the package, and the architecture gate holds it.
 */
object RichTextCodec {
    /** Markdown → the editor's canonical HTML. */
    fun markdownToHtml(markdown: String): String = RichTextState().apply { setMarkdown(markdown) }.toHtml()

    /** The editor's canonical HTML → Markdown. */
    fun htmlToMarkdown(html: String): String = RichTextState().apply { setHtml(html) }.toMarkdown()
}
