package com.singularity.todo.core.ui.rich

import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.text.ParagraphStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import com.mohamedrejeb.richeditor.model.HeadingStyle
import com.mohamedrejeb.richeditor.model.RichTextState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The session's observation: what wakes it up.
 *
 * The session watches the document and dispatches its HTML. What it watches is
 * the whole question, and it is not a detail:
 *
 * - the library's HTML serialiser reads the document's model **in place**, so the
 *   HTML changes without any snapshot state changing. A flow that watched the
 *   HTML would sleep through every keystroke — and the owner would never hear
 *   about the edit.
 * - the text alone is not enough either: an alignment, a list or a heading
 *   changes the document without changing a character of it.
 *
 * What the library announces is the state it keeps in a snapshot state: the
 * annotated string for the text and the span styles, the paragraph style at the
 * caret for an alignment, the heading, the list flags and the link flag for the
 * rest. The observation watches all of them, and this test pins that: each kind
 * of change has to wake the observation up — and the change has to reach the
 * owner as a dispatch of the document's HTML.
 *
 * The observation itself is driven the way a runtime drives it: a flow over the
 * session's observation, and the snapshot notifications that tell the flow that
 * something changed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Tag("fast")
class EditorObservationTest {
    @Test
    fun `a keystroke wakes the observation up`() =
        runTest {
            val scenario = observe("<p>Hello</p>") { it.addTextAfterSelection("typed") }

            assertTrue(scenario.wokeUp, "the keystroke woke the observation up")
            assertEquals(1, scenario.dispatched.size, "the keystroke is dispatched: ${scenario.dispatched}")
            assertTrue(
                scenario.dispatched.single().contains("typed"),
                "the dispatch carries the text: ${scenario.dispatched}",
            )
        }

    @Test
    fun `a span style wakes the observation up`() =
        runTest {
            val scenario =
                observe("<p>Hello</p>") {
                    it.selection = TextRange(0, 5)
                    it.toggleSpanStyle(SpanStyle(fontWeight = FontWeight.Bold))
                }

            assertTrue(scenario.wokeUp, "the span style woke the observation up")
            assertEquals(1, scenario.dispatched.size, "the span style is dispatched: ${scenario.dispatched}")
        }

    @Test
    fun `a list wakes the observation up`() =
        runTest {
            val scenario = observe("<p>Hello</p>") { it.toggleUnorderedList() }

            assertTrue(scenario.wokeUp, "the list woke the observation up")
            assertEquals(1, scenario.dispatched.size, "the list is dispatched: ${scenario.dispatched}")
        }

    @Test
    fun `an alignment wakes the observation up`() =
        runTest {
            val scenario =
                observe("<p>Hello</p>") {
                    it.toggleParagraphStyle(ParagraphStyle(textAlign = TextAlign.Center))
                }

            assertTrue(scenario.wokeUp, "the alignment woke the observation up")
            assertEquals(1, scenario.dispatched.size, "the alignment is dispatched: ${scenario.dispatched}")
        }

    @Test
    fun `a heading wakes the observation up`() =
        runTest {
            val scenario = observe("<p>Hello</p>") { it.setHeadingStyle(HeadingStyle.H1) }

            assertTrue(scenario.wokeUp, "the heading woke the observation up")
            assertEquals(1, scenario.dispatched.size, "the heading is dispatched: ${scenario.dispatched}")
        }

    @Test
    fun `a link wakes the observation up`() =
        runTest {
            val scenario =
                observe("<p>Hello</p>") {
                    it.selection = TextRange(0, 5)
                    it.addLinkToSelection("https://example.com")
                }

            assertTrue(scenario.wokeUp, "the link woke the observation up")
            assertEquals(1, scenario.dispatched.size, "the link is dispatched: ${scenario.dispatched}")
        }

    /**
     * One change, one session, one observation.
     *
     * The session keeps the library's state private, so the test builds the state
     * itself and edits the document the way a keystroke does — through the
     * library — while the session decides what that edit means. The observation
     * is the flow a runtime runs over the session: it watches the session and
     * flushes the document, which is what dispatches it.
     *
     * The flow is cancelled and awaited before the scenario ends. A flow that is
     * still alive when the next scenario starts takes the snapshot system's
     * attention away from it, and the next scenario would miss a change that was
     * never announced.
     */
    private suspend fun TestScope.observe(
        html: String,
        edit: (RichTextState) -> Unit,
    ): Scenario {
        val dispatched = CopyOnWriteArrayList<String>()
        val state = RichTextState()
        state.setHtml(html)
        val session = EditorSession.over(state) { dispatched += it }

        val emissions = CopyOnWriteArrayList<EditorObservation>()
        val job =
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                snapshotFlow { session.observation }.collect {
                    emissions += it
                    session.flush()
                }
            }

        // The change is applied the way a runtime applies it: in a snapshot,
        // which is what makes the announcement deterministic.
        Snapshot.withMutableSnapshot { edit(state) }
        advanceUntilIdle()
        job.cancelAndJoin()

        return Scenario(dispatched = dispatched, emissions = emissions)
    }

    /** What one scenario saw. */
    private class Scenario(val dispatched: List<String>, val emissions: List<EditorObservation>) {
        /** True when the change woke the observation up. */
        val wokeUp: Boolean get() = emissions.size > 1
    }
}
