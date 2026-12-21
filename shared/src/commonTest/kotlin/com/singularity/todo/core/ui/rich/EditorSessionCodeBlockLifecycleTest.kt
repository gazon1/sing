package com.singularity.todo.core.ui.rich

import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The life of a code block in the session.
 *
 * A block is a structural change: it is a paragraph of its own in the
 * document, and a paragraph can change without the words changing. These tests
 * are about the owner hearing about it — an insertion, an undo and a redo each
 * reach the owner once, and the owner is never left with the document of an
 * earlier moment.
 *
 * The path taken here is the production one: the session watches the document
 * and dispatches every change of it, so the owner hears about a change the
 * moment it happens, without anybody asking for it.
 */
@Tag("fast")
class EditorSessionCodeBlockLifecycleTest {
    @Test
    fun `an empty block and its undo and its redo reach the owner`() =
        runTest {
            val dispatched = mutableListOf<String>()
            val session = EditorSession.over("<p>Before</p>") { dispatched += it }

            backgroundScope.launch { session.dispatchEveryChange() }
            advanceUntilIdle()

            assertEquals(0, dispatched.size, "the load is not an edit: $dispatched")

            session.select(TextRange(0, 0))
            session.insertCodeBlock(language = "kotlin")
            advanceUntilIdle()

            assertEquals(1, dispatched.size, "the block reaches the owner once: $dispatched")
            assertTrue(dispatched.last().contains("<pre"), "the empty block reaches the owner: $dispatched")
            assertFalse(
                dispatched.last().contains(MARK),
                "the mark of the insertion is not in the document: $dispatched",
            )

            session.undo()
            advanceUntilIdle()

            assertEquals(2, dispatched.size, "the undo reaches the owner once: $dispatched")
            assertFalse(dispatched.last().contains("<pre"), "the undo takes the block away: $dispatched")

            session.redo()
            advanceUntilIdle()

            assertEquals(3, dispatched.size, "the redo reaches the owner once: $dispatched")
            assertTrue(dispatched.last().contains("<pre"), "the redo puts the block back: $dispatched")
        }

    @Test
    fun `a block of code and its undo and its redo reach the owner`() =
        runTest {
            val dispatched = mutableListOf<String>()
            val session = EditorSession.over("<p>Before</p>") { dispatched += it }

            backgroundScope.launch { session.dispatchEveryChange() }
            advanceUntilIdle()

            session.select(TextRange(0, 0))
            session.insertCodeBlock(language = "kotlin", code = "val x = 1")
            advanceUntilIdle()

            assertEquals(1, dispatched.size, "the block reaches the owner once: $dispatched")
            assertTrue(dispatched.last().contains("val x = 1"), "the block reaches the owner: $dispatched")

            session.undo()
            advanceUntilIdle()

            assertEquals(2, dispatched.size, "the undo reaches the owner once: $dispatched")
            assertFalse(dispatched.last().contains("<pre"), "the undo takes the block away: $dispatched")

            session.redo()
            advanceUntilIdle()

            assertEquals(3, dispatched.size, "the redo reaches the owner once: $dispatched")
            assertTrue(dispatched.last().contains("<pre"), "the redo puts the block back: $dispatched")
        }

    @Test
    fun `a block whose code holds the mark of the insertion reaches the owner once`() =
        runTest {
            // The code of a block is the code the person wrote, and it may hold
            // the mark of the insertion itself. The mark of the insertion is
            // found in the text of the document, so a mark that is in the code
            // is found there first — and the mark taken out of it is characters
            // of the person's own code.
            val dispatched = mutableListOf<String>()
            val session = EditorSession.over("<p>Before</p>") { dispatched += it }

            backgroundScope.launch { session.dispatchEveryChange() }
            advanceUntilIdle()

            assertEquals(0, dispatched.size, "the load is not an edit: $dispatched")

            session.select(TextRange(0, 0))
            session.insertCodeBlock(language = "kotlin", code = "a\u200B\u200Bb")
            advanceUntilIdle()

            assertEquals(1, dispatched.size, "the block reaches the owner once: $dispatched")
            assertTrue(dispatched.last().contains("<pre"), "the block reaches the owner: $dispatched")
            assertTrue(
                dispatched.last().contains("a\u200B\u200Bb"),
                "the code of the block reaches the owner whole: $dispatched",
            )
        }

    @Test
    fun `the undo takes away a block whose code holds the mark and the redo puts it back`() =
        runTest {
            val dispatched = mutableListOf<String>()
            val session = EditorSession.over("<p>Before</p>") { dispatched += it }

            backgroundScope.launch { session.dispatchEveryChange() }
            advanceUntilIdle()

            session.select(TextRange(0, 0))
            session.insertCodeBlock(language = "kotlin", code = "a\u200B\u200Bb")
            advanceUntilIdle()

            assertEquals(1, dispatched.size, "the block reaches the owner once: $dispatched")
            val written = dispatched.last()

            session.undo()
            advanceUntilIdle()

            assertEquals(2, dispatched.size, "the undo reaches the owner once: $dispatched")
            assertFalse(dispatched.last().contains("<pre"), "the undo takes the block away: $dispatched")

            session.redo()
            advanceUntilIdle()

            assertEquals(3, dispatched.size, "the redo reaches the owner once: $dispatched")
            assertEquals(
                written,
                dispatched.last(),
                "the redo brings the block back as it was: $dispatched",
            )
            assertTrue(
                dispatched.last().contains("a\u200B\u200Bb"),
                "the code of the block comes back whole: $dispatched",
            )
        }

    @Test
    fun `a change of the document that leaves the words alone reaches the owner`() =
        runTest {
            val dispatched = mutableListOf<String>()
            val session = EditorSession.over("<p>Before</p>") { dispatched += it }

            backgroundScope.launch { session.dispatchEveryChange() }
            advanceUntilIdle()

            // A change of the shape of the document, not of its words.
            session.select(TextRange(0, 6))
            session.apply(EditorAction.Bold)
            advanceUntilIdle()

            assertEquals(1, dispatched.size, "the change reaches the owner once: $dispatched")
            assertTrue(dispatched.last().contains("<b>"), "the owner has the bold text: $dispatched")
        }

    private companion object {
        /** The mark the insertion leaves in the document while it is being made. */
        const val MARK = '\u200B'
    }
}
