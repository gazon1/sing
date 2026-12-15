package com.singularity.todo.core.ui.rich

import androidx.compose.ui.text.TextRange
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The undo and redo buttons say what the history holds.
 *
 * The toolbar's Undo and Redo are enabled by the session's `canUndo` and
 * `canRedo`, which are the library's history. A button that looks live and does
 * nothing reads as broken rather than unavailable, so the states have to follow
 * the history: nothing to undo, something to undo, nothing to undo again after the
 * undo, something to redo after it — and nothing to redo once the redo has been
 * taken.
 *
 * The edit is made through the session, because the session is what the toolbar
 * asks. One edit may take more than one step in the history — a link writes text
 * and then marks it — so the tests undo (and redo) as many steps as the history
 * holds, and say what the button says when the history is empty.
 */
@Tag("fast")
class EditorHistoryTest {
    @Test
    fun `undo is disabled with an empty history`() {
        val session = session("<p>Hello</p>")

        assertFalse(session.canUndo, "a fresh document has nothing to undo")
        assertFalse(session.canRedo, "a fresh document has nothing to redo")
    }

    @Test
    fun `undo is enabled after an edit`() {
        val session = session("<p>Hello</p>")

        edit(session)

        assertTrue(session.canUndo, "the edit is there to undo")
        assertFalse(session.canRedo, "nothing has been undone yet")
    }

    @Test
    fun `undo is disabled again after every edit is undone`() {
        val session = session("<p>Hello</p>")
        edit(session)

        undoAll(session)

        assertFalse(session.canUndo, "every edit is undone")
        assertTrue(session.canRedo, "the undone edits can be redone")
    }

    @Test
    fun `redo is enabled after an undo and disabled again after the redo`() {
        val session = session("<p>Hello</p>")
        edit(session)
        undoAll(session)

        assertTrue(session.canRedo, "the undone edits can be redone")

        redoAll(session)

        assertFalse(session.canRedo, "the redos have been taken")
        assertTrue(session.canUndo, "the redone edits can be undone again")
    }

    @Test
    fun `toolbar undo and redo availability follow history`() {
        val session = session("<p>Hello</p>")

        assertFalse(isUndoEnabled(enabled = true, canUndo = session.canUndo))
        assertFalse(isRedoEnabled(enabled = true, canRedo = session.canRedo))

        edit(session)
        assertTrue(isUndoEnabled(enabled = true, canUndo = session.canUndo))
        assertFalse(isRedoEnabled(enabled = true, canRedo = session.canRedo))

        undoAll(session)
        assertFalse(isUndoEnabled(enabled = true, canUndo = session.canUndo))
        assertTrue(isRedoEnabled(enabled = true, canRedo = session.canRedo))

        redoAll(session)
        assertTrue(isUndoEnabled(enabled = true, canUndo = session.canUndo))
        assertFalse(isRedoEnabled(enabled = true, canRedo = session.canRedo))
    }

    @Test
    fun `disabled toolbar keeps undo and redo unavailable`() {
        val session = session("<p>Hello</p>")
        edit(session)
        assertFalse(isUndoEnabled(enabled = false, canUndo = session.canUndo))
        assertFalse(isRedoEnabled(enabled = false, canRedo = session.canRedo))
    }

    /** Undoes every step the history holds. */
    private fun undoAll(session: EditorSession) {
        var steps = 0
        while (session.canUndo) {
            assertTrue(steps < STEP_LIMIT, "undo did not converge within $STEP_LIMIT steps")
            session.undo()
            steps++
        }
    }

    /** Redoes every step the history holds. */
    private fun redoAll(session: EditorSession) {
        var steps = 0
        while (session.canRedo) {
            assertTrue(steps < STEP_LIMIT, "redo did not converge within $STEP_LIMIT steps")
            session.redo()
            steps++
        }
    }

    /** An edit the history records: a link writes text into the document. */
    private fun edit(session: EditorSession) {
        session.select(TextRange(0))
        session.insertLink(url = "https://example.com", text = "https://example.com")
    }

    private fun session(html: String): EditorSession = EditorSession.over(html) { }

    private companion object {
        /** A guard: the history of one edit is a handful of steps, not thousands. */
        const val STEP_LIMIT = 100
    }
}
