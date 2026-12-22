@file:OptIn(ExperimentalTestApi::class)

package com.singularity.todo.feature.notes

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextRange
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.rich.EditorSession
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.awaitTagGone
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The note editor's find bar.
 *
 * The find bar is a way of *reading* the note: it finds the words and draws
 * them over, and it must not write anything into the note. A search that
 * rewrote the note would be a search that loses work, and a search that moved
 * the caret would put the next character in the wrong place — so the bar is
 * pinned here on the two things it must not do: change the document, and move
 * the caret.
 *
 * The path exercised is the production one — the real screen, the real bar,
 * the real session.
 */
@Tag("slow")
@Tag("slow:compose")
class NoteEditorFindBarUiTest {
    @Test
    fun `the find bar counts the matches and leaves the note alone`() =
        runIsolatedComposeTest {
            val dispatched = mutableListOf<String>()
            var session: EditorSession? = null

            setContent {
                NoteEditorUnderTest({ html -> dispatched += html }) { created -> session = created }
            }
            waitForIdle()

            // The note as it was before the search.
            val before = checkNotNull(session).html

            // The bar is opened the way a person opens it: from the top bar.
            awaitTag(TestTags.NOTE_EDITOR_FIND).performClick()
            waitForIdle()

            awaitTag(TestTags.NOTE_EDITOR_FIND_FIELD).performTextInput("roadmap")
            waitForIdle()

            awaitTag(TestTags.NOTE_EDITOR_FIND_COUNT).assertTextContains("1 of 2")

            assertTrue(
                dispatched.isEmpty(),
                "a search is not an edit: $dispatched",
            )
            assertEquals(
                before,
                checkNotNull(session).html,
                "the note is the note that was written",
            )
        }

    @Test
    fun `the find bar draws the matches without moving the caret`() =
        runIsolatedComposeTest {
            var session: EditorSession? = null

            setContent {
                NoteEditorUnderTest({}) { created -> session = created }
            }
            waitForIdle()

            checkNotNull(session).select(TextRange(0, 3))
            waitForIdle()

            awaitTag(TestTags.NOTE_EDITOR_FIND).performClick()
            waitForIdle()
            awaitTag(TestTags.NOTE_EDITOR_FIND_FIELD).performTextInput("roadmap")
            waitForIdle()

            // The caret is where the person put it: the search draws over the
            // text and does not take the selection for itself.
            assertEquals(
                TextRange(0, 3),
                checkNotNull(session).selection,
                "the search did not move the caret",
            )
        }

    @Test
    fun `the find bar walks the matches and comes back to the first`() =
        runIsolatedComposeTest {
            // The bar is a way of reading the note one match at a time: the next
            // match, the one before it, and the round that starts again at the
            // first one when the last is passed.
            val dispatched = mutableListOf<String>()
            var session: EditorSession? = null

            setContent {
                NoteEditorUnderTest({ html -> dispatched += html }) { created -> session = created }
            }
            waitForIdle()

            val selected = TextRange(0, 3)
            runOnIdle { checkNotNull(session).select(selected) }
            awaitTag(TestTags.NOTE_EDITOR_FIND).performClick()
            waitForIdle()
            awaitTag(TestTags.NOTE_EDITOR_FIND_FIELD).performTextInput("roadmap")
            waitForIdle()

            awaitTag(TestTags.NOTE_EDITOR_FIND_COUNT).assertTextContains("1 of 2")

            awaitTag(TestTags.NOTE_EDITOR_FIND_NEXT).performClick()
            waitForIdle()
            awaitTag(TestTags.NOTE_EDITOR_FIND_COUNT).assertTextContains("2 of 2")

            // Past the last match the bar starts again at the first one.
            awaitTag(TestTags.NOTE_EDITOR_FIND_NEXT).performClick()
            waitForIdle()
            awaitTag(TestTags.NOTE_EDITOR_FIND_COUNT).assertTextContains("1 of 2")

            awaitTag(TestTags.NOTE_EDITOR_FIND_PREVIOUS).performClick()
            waitForIdle()
            awaitTag(TestTags.NOTE_EDITOR_FIND_COUNT).assertTextContains("2 of 2")

            assertEquals(selected, checkNotNull(session).selection)
            assertTrue(
                dispatched.isEmpty(),
                "a search is not an edit: $dispatched",
            )
        }

    @Test
    fun `the match the person is on is the one that is drawn in the accent`() =
        runIsolatedComposeTest {
            // The current match is told from the others by its colour and not
            // by its position: the caret is the person's, so the bar cannot say
            // where it is by moving it. The colour is the only thing that says
            // which match the person is on, and it has to move with the bar.
            var session: EditorSession? = null

            setContent {
                NoteEditorUnderTest({}) { created -> session = created }
            }
            waitForIdle()

            awaitTag(TestTags.NOTE_EDITOR_FIND).performClick()
            waitForIdle()
            awaitTag(TestTags.NOTE_EDITOR_FIND_FIELD).performTextInput("roadmap")
            waitForIdle()

            val first = checkNotNull(session).highlights
            assertEquals(2, first.size, "both matches are drawn: $first")
            assertTrue(
                first[0].color != first[1].color,
                "the current match is drawn in another colour: $first",
            )

            awaitTag(TestTags.NOTE_EDITOR_FIND_NEXT).performClick()
            waitForIdle()

            val second = checkNotNull(session).highlights
            assertEquals(2, second.size, "both matches are still drawn: $second")
            assertEquals(
                first.map { it.range },
                second.map { it.range },
                "the matches themselves did not move: $first / $second",
            )
            assertEquals(
                first[0].color,
                second[1].color,
                "the accent moved to the next match: $first / $second",
            )
            assertEquals(
                first[1].color,
                second[0].color,
                "the accent moved to the next match: $first / $second",
            )
        }

    @Test
    fun `the highlights leave the text when the bar closes`() =
        runIsolatedComposeTest {
            var session: EditorSession? = null

            setContent {
                NoteEditorUnderTest({}) { created -> session = created }
            }
            waitForIdle()

            awaitTag(TestTags.NOTE_EDITOR_FIND).performClick()
            waitForIdle()
            awaitTag(TestTags.NOTE_EDITOR_FIND_FIELD).performTextInput("roadmap")
            waitForIdle()

            assertTrue(checkNotNull(session).highlights.isNotEmpty(), "the matches are drawn over the text")

            awaitTag(TestTags.NOTE_EDITOR_FIND_CLOSE).performClick()
            waitForIdle()

            assertTrue(
                checkNotNull(session).highlights.isEmpty(),
                "the highlights left with the bar: ${checkNotNull(session).highlights}",
            )
        }

    @Test
    fun `a query with no matches draws nothing`() =
        runIsolatedComposeTest {
            var session: EditorSession? = null

            setContent {
                NoteEditorUnderTest({}) { created -> session = created }
            }
            waitForIdle()

            awaitTag(TestTags.NOTE_EDITOR_FIND).performClick()
            waitForIdle()
            awaitTag(TestTags.NOTE_EDITOR_FIND_FIELD).performTextInput("river")
            waitForIdle()

            assertTrue(
                checkNotNull(session).highlights.isEmpty(),
                "there is nothing to draw over the text: ${checkNotNull(session).highlights}",
            )
            awaitTagGone(TestTags.NOTE_EDITOR_FIND_COUNT)
        }

    @Test
    fun `the matches follow the text of the note`() =
        runIsolatedComposeTest {
            // The matches are ranges in the text the editor draws, so a note that
            // is written while the bar is open has different matches — and the
            // ranges of the old text are not ranges of the new one.
            var session: EditorSession? = null

            setContent {
                NoteEditorUnderTest({}) { created -> session = created }
            }
            waitForIdle()

            awaitTag(TestTags.NOTE_EDITOR_FIND).performClick()
            waitForIdle()
            awaitTag(TestTags.NOTE_EDITOR_FIND_FIELD).performTextInput("roadmap")
            waitForIdle()

            awaitTag(TestTags.NOTE_EDITOR_FIND_COUNT).assertTextContains("1 of 2")

            awaitTag(TestTags.NOTE_EDITOR_BODY).performTextInput(" and the roadmap")
            waitForIdle()

            awaitTag(TestTags.NOTE_EDITOR_FIND_COUNT).assertTextContains("1 of 3")
            assertEquals(
                3,
                checkNotNull(session).highlights.size,
                "the matches of the new text are drawn: ${checkNotNull(session).highlights}",
            )
        }

    @Test
    fun `replacement with identical match offsets redraws the highlights`() =
        runIsolatedComposeTest {
            var created: EditorSession? = null
            val dispatched = mutableListOf<String>()
            setContent {
                NoteEditorUnderTest({ dispatched += it }) { created = it }
            }
            waitForIdle()
            val session = checkNotNull(created)

            awaitTag(TestTags.NOTE_EDITOR_FIND).performClick()
            awaitTag(TestTags.NOTE_EDITOR_FIND_FIELD).performTextInput("roadmap")
            awaitTag(TestTags.NOTE_EDITOR_FIND_NEXT).performClick()
            waitForIdle()
            val highlights = session.highlights

            runOnIdle {
                session.replaceContent("<p>The <b>roadmap</b> and the roadmap again</p>")
                session.select(TextRange(1, 3))
            }
            waitForIdle()

            assertEquals(2, highlights.size)
            assertEquals(highlights, session.highlights)
            assertEquals(TextRange(1, 3), session.selection)
            assertTrue(dispatched.isEmpty())

            runOnIdle { session.replaceContent("<p>roadmap</p>") }
            waitForIdle()
            awaitTag(TestTags.NOTE_EDITOR_FIND_COUNT).assertTextContains("1 of 1")
            assertEquals(listOf(TextRange(0, 7)), session.highlights.map { it.range })

            runOnIdle { session.replaceContent("<p>roadmap roadmap</p>") }
            waitForIdle()
            awaitTag(TestTags.NOTE_EDITOR_FIND_COUNT).assertTextContains("1 of 2")

            awaitTag(TestTags.NOTE_EDITOR_FIND_FIELD).performTextClearance()
            waitForIdle()
            awaitTagGone(TestTags.NOTE_EDITOR_FIND_COUNT)
            awaitTag(TestTags.NOTE_EDITOR_FIND_NEXT).assertIsNotEnabled()
            awaitTag(TestTags.NOTE_EDITOR_FIND_PREVIOUS).assertIsNotEnabled()
            assertTrue(session.highlights.isEmpty())
            assertTrue(dispatched.isEmpty())
        }
}
