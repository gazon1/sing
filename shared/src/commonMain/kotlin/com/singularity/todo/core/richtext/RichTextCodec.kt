package com.singularity.todo.core.richtext

import com.mohamedrejeb.richeditor.model.RichTextState

/**
 * The conversions that need the editor's own serialiser.
 *
 * HTML is the interchange format at this boundary and Markdown is a projection of
 * it. Both conversions live here, in the one package that is allowed to name the
 * editor library, so the library stays an implementation detail: a caller asks for
 * HTML or for Markdown and never learns how the editor spells either.
 *
 * ## Why this package and not `core/ui/rich`
 *
 * A conversion is not a UI concern: the Notes domain converts a body between
 * Markdown and HTML, and a domain that has to import a **UI** package to do it
 * turns a decision about the editor's screen into a decision about the domain's
 * model. The dependency ran the wrong way — the domain reached up into the UI
 * layer for a serialiser that has nothing to do with any screen.
 *
 * So the serialiser's conversions live in `core/richtext`, below the UI and
 * beside the rest of `core`: a domain may ask this package for a projection, and
 * the UI package asks it for the same thing. Neither of them names the library —
 * only this package does, and the architecture gate says so.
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
