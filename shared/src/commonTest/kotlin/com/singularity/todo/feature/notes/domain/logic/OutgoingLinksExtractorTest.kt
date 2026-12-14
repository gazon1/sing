package com.singularity.todo.feature.notes.domain.logic

import androidx.compose.ui.text.TextRange
import com.singularity.todo.core.links.InternalLinkTarget
import com.singularity.todo.core.ui.rich.EditorSession
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The links a note body carries.
 *
 * The extractor reads the editor's HTML, so it is the one place that has to agree
 * with the serialiser about what a link looks like: an anchor with an `href`.
 * Everything after that — which schemes the app owns, what an identifier may be,
 * whether the same target counts twice — belongs to `InternalLinks`, and this file
 * applies its rules.
 *
 * The cases below are the ones that decide whether a backlink exists: the order
 * the links come in, the same link twice, a link to somewhere the app does not
 * own, a link with a broken identifier, and the attribute order the serialiser
 * happens to write.
 */
@Tag("fast")
class OutgoingLinksExtractorTest {
    @Test
    fun `the links come out in the order they are in`() {
        val html =
            "<p><a href=" + QUOTE + "note://n1" + QUOTE + ">One</a> " +
                "<a href=" + QUOTE + "task://t1" + QUOTE + ">Task</a> " +
                "<a href=" + QUOTE + "note://n2" + QUOTE + ">Two</a></p>"

        val links = extractOutgoingLinks(html)

        assertEquals(
            listOf(
                InternalLinkTarget("note", "n1"),
                InternalLinkTarget("task", "t1"),
                InternalLinkTarget("note", "n2"),
            ),
            links,
        )
    }

    @Test
    fun `the same link twice is one link`() {
        val html =
            "<p><a href=" + QUOTE + "note://n1" + QUOTE + ">One</a> " +
                "<a href=" + QUOTE + "note://n1" + QUOTE + ">One again</a></p>"

        assertEquals(listOf(InternalLinkTarget("note", "n1")), extractOutgoingLinks(html))
    }

    @Test
    fun `a link the app does not own is not a link`() {
        val html = "<p><a href=\"https://example.com\">Outside</a></p>"

        assertTrue(extractOutgoingLinks(html).isEmpty(), "an external link is not an internal one")
    }

    @Test
    fun `a link with a broken identifier is not a link`() {
        val html =
            "<p><a href=" + QUOTE + "note://" + QUOTE + ">No id</a> " +
                "<a href=" + QUOTE + "note://with space" + QUOTE + ">Broken</a></p>"

        assertTrue(extractOutgoingLinks(html).isEmpty(), "a link without a valid id is not a link")
    }

    @Test
    fun `the attributes around the address do not matter`() {
        val html =
            "<p><a target=" + QUOTE + "_blank" + QUOTE + " href=" + QUOTE + "note://n1" + QUOTE + ">One</a></p>"

        assertEquals(listOf(InternalLinkTarget("note", "n1")), extractOutgoingLinks(html))
    }

    @Test
    fun `a body without links has no links`() {
        assertTrue(extractOutgoingLinks("<p>Just text</p>").isEmpty())
        assertTrue(extractOutgoingLinks("").isEmpty())
    }

    @Test
    fun `the extractor reads the links the editor writes`() {
        // The extractor matches the editor's serialised shape with a pattern, and
        // a pattern is only right while the shape is the same. The shape is taken
        // from the editor itself here: the document is built and serialised by the
        // shared session — the adapter every feature uses — and the links the
        // extractor finds in that HTML are the links the user made.
        val session = EditorSession.over("<p>Roadmap</p>") { }
        session.select(TextRange(0, 7))
        session.insertLink(url = "note://n1", text = "note://n1")

        assertEquals(
            listOf(InternalLinkTarget("note", "n1")),
            extractOutgoingLinks(session.html),
            "the extractor does not read the HTML the editor writes: ${session.html}",
        )
    }

    private companion object {
        /** The quote the serialiser writes its attributes with. */
        const val QUOTE = "\""
    }
}
