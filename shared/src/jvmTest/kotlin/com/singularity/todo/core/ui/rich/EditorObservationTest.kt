package com.singularity.todo.core.ui.rich

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.text.ParagraphStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import com.fleeksoft.ksoup.Ksoup
import com.fleeksoft.ksoup.nodes.Document
import com.mohamedrejeb.richeditor.model.HeadingStyle
import com.mohamedrejeb.richeditor.model.RichTextState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * What the owner of a document hears when the document changes.
 *
 * The owner of a document — a ViewModel, a draft, a screen — never sees the
 * editor's state. It sees the document's HTML, and it sees it when the user
 * changes the document. This test is about that: what arrives at the owner's
 * callback, and what does not.
 *
 * The edits are made the way a keystroke makes them — through the editor
 * library, on the document the session owns — and the assertion is on the HTML
 * the owner was given. Nothing here counts emissions, reads the session's
 * snapshot fields or calls the session's flush: the observation is the
 * mechanism, and the owner's callback is the contract.
 *
 * ## Why every kind of change has to arrive
 *
 * The library announces a change by rewriting the parts of the document it keeps
 * in a snapshot state, and its HTML serialiser reads the document's model in
 * place — so the HTML can change without any snapshot state changing, and the
 * text can stay the same while the document changes. An observation that watched
 * the HTML alone would sleep through every keystroke; one that watched the text
 * alone would miss every alignment, heading and list. The tests below cover
 * both kinds, because both are documents the owner has to hear about.
 *
 * ## How the session is driven
 *
 * The session keeps the library's state private, so the test builds the state
 * itself and hands it to the session: the test holds the document and edits it,
 * while the session decides what that edit means. The observation itself is the
 * session's own — [EditorSession.dispatchEveryChange] — the same one the screen
 * runs, so a test cannot pass while the screen's path is broken.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Tag("fast")
class EditorObservationTest {
    @Test
    fun `a typed text reaches the owner`() =
        runTest {
            val owner = Owner()

            openDocument(owner, "<p>Hello</p>")
            changeDocument(owner) { it.addTextAfterSelection(" typed") }

            assertEquals(1, owner.htmls.size, "the change arrives once: ${owner.htmls}")
            val document = owner.document()
            assertEquals("Hello typed", document.body().text(), "the owner has the text the user typed")
        }

    @Test
    fun `a bold selection reaches the owner as bold`() =
        runTest {
            val owner = Owner()

            openDocument(owner, "<p>Hello</p>")
            changeDocument(owner) {
                it.selection = TextRange(0, 5)
                it.toggleSpanStyle(SpanStyle(fontWeight = FontWeight.Bold))
            }

            val document = owner.document()
            val bold = assertNotNull(document.selectFirst("b"), "the owner has no bold text: ${owner.htmls}")
            assertEquals("Hello", bold.text(), "the bold text is the text that was there")
        }

    @Test
    fun `an italic selection reaches the owner as italic`() =
        runTest {
            val owner = Owner()

            openDocument(owner, "<p>Hello</p>")
            changeDocument(owner) {
                it.selection = TextRange(0, 5)
                it.toggleSpanStyle(SpanStyle(fontStyle = FontStyle.Italic))
            }

            val document = owner.document()
            val italic =
                assertNotNull(document.selectFirst("i"), "the owner has no italic text: ${owner.htmls}")
            assertEquals("Hello", italic.text(), "the italic text is the text that was there")
        }

    @Test
    fun `an underlined selection reaches the owner as underlined`() =
        runTest {
            val owner = Owner()

            openDocument(owner, "<p>Hello</p>")
            changeDocument(owner) {
                it.selection = TextRange(0, 5)
                it.toggleSpanStyle(SpanStyle(textDecoration = TextDecoration.Underline))
            }

            val document = owner.document()
            val underlined =
                assertNotNull(document.selectFirst("u"), "the owner has no underlined text: ${owner.htmls}")
            assertEquals("Hello", underlined.text(), "the underlined text is the text that was there")
        }

    @Test
    fun `a heading reaches the owner as a heading`() =
        runTest {
            val owner = Owner()

            openDocument(owner, "<p>Hello</p>")
            changeDocument(owner) { it.setHeadingStyle(HeadingStyle.H1) }

            val document = owner.document()
            val heading =
                assertNotNull(document.selectFirst("h1"), "the owner has no heading: ${owner.htmls}")
            assertEquals("Hello", heading.text(), "the heading holds the text that was there")
        }

    @Test
    fun `a list reaches the owner as a list`() =
        runTest {
            val owner = Owner()

            openDocument(owner, "<p>Hello</p>")
            changeDocument(owner) { it.toggleUnorderedList() }

            val document = owner.document()
            val item =
                assertNotNull(document.selectFirst("ul li"), "the owner has no list: ${owner.htmls}")
            assertEquals("Hello", item.text(), "the list item holds the text that was there")
        }

    @Test
    fun `an alignment reaches the owner as an alignment`() =
        runTest {
            val owner = Owner()

            openDocument(owner, "<p>Hello</p>")
            changeDocument(owner) {
                it.toggleParagraphStyle(ParagraphStyle(textAlign = TextAlign.Center))
            }

            val document = owner.document()
            val paragraph =
                assertNotNull(document.selectFirst("p"), "the owner has no paragraph: ${owner.htmls}")
            assertTrue(
                paragraph.attr("style").contains("center"),
                "the alignment reached the owner: ${owner.htmls}",
            )
            assertEquals("Hello", paragraph.text(), "the alignment left the text alone")
        }

    @Test
    fun `a link reaches the owner with its address and its text`() =
        runTest {
            val owner = Owner()

            openDocument(owner, "<p>Hello</p>")
            changeDocument(owner) {
                it.selection = TextRange(0, 5)
                it.addLinkToSelection(url = "note://n1")
            }

            val document = owner.document()
            val link = assertNotNull(document.selectFirst("a"), "the owner has no link: ${owner.htmls}")
            assertEquals("note://n1", link.attr("href"), "the owner has the address of the link")
            assertEquals("Hello", link.text(), "the owner has the text the link shows")
        }

    @Test
    fun `a document that did not change reaches the owner once`() =
        runTest {
            val owner = Owner()

            openDocument(owner, "<p>Hello</p>")
            changeDocument(owner) { it.addTextAfterSelection(" typed") }
            // The same document is looked at again and nothing changed: the owner
            // must not hear about a change that did not change the document.
            changeDocument(owner) { }

            assertEquals(1, owner.htmls.size, "the change arrives once: ${owner.htmls}")
        }

    /**
     * The owner of a document: the callback the session dispatches to.
     *
     * The HTML it was given is kept as it arrived — the owner stores what it was
     * told, and does not go back to the editor for the current state.
     */
    private class Owner {
        /** The HTML the owner was given, in the order it arrived. */
        val htmls: MutableList<String> = CopyOnWriteArrayList()

        /** The document the session owns. The owner does not see it. */
        lateinit var state: RichTextState

        /** The session over that document. */
        lateinit var session: EditorSession

        /** The document as the owner parses it. */
        fun document(): Document = Ksoup.parse(htmls.last())
    }

    /**
     * Opens the document and starts the observation.
     *
     * The session is created over a document the test holds, so that the edit
     * can be made the way a keystroke makes it — through the library. The
     * observation is the session's own, the one the screen runs.
     */
    private suspend fun TestScope.openDocument(
        owner: Owner,
        html: String,
    ) {
        owner.state = RichTextState().apply { setHtml(html) }
        owner.session = EditorSession.over(owner.state) { owner.htmls += it }

        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            owner.session.dispatchEveryChange()
        }
    }

    /**
     * Changes the document and lets the observation run.
     *
     * The change is applied the way a runtime applies it: in a snapshot, which
     * is what makes the announcement deterministic.
     */
    private fun TestScope.changeDocument(
        owner: Owner,
        edit: (RichTextState) -> Unit,
    ) {
        Snapshot.withMutableSnapshot { edit(owner.state) }
        advanceUntilIdle()
    }
}
