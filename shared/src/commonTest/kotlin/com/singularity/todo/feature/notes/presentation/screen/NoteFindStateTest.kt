package com.singularity.todo.feature.notes.presentation.screen

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.text.TextRange
import com.singularity.todo.core.ui.rich.EditorSession
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Tag("fast")
class NoteFindStateTest {
    private val session = EditorSession.over("<p>roadmap roadmap roadmap</p>") {}
    private val state = NoteFindState(TextFieldState("roadmap"), session)

    @Test
    fun `the search walks the matches in both directions and wraps`() {
        assertEquals(0, state.currentMatch)
        state.step(1)
        assertEquals(1, state.currentMatch)
        state.step(1)
        assertEquals(2, state.currentMatch)
        state.step(1)
        assertEquals(0, state.currentMatch)
        state.step(-1)
        assertEquals(2, state.currentMatch)
    }

    @Test
    fun `a reduced result set clamps the index and growth does not revive it`() {
        state.step(-1)
        session.replaceContent("<p>roadmap roadmap</p>")
        assertEquals(1, state.currentMatch)
        state.reconcileMatches()

        session.replaceContent("<p>roadmap roadmap roadmap</p>")
        assertEquals(1, state.currentMatch)
        state.step(1)
        assertEquals(2, state.currentMatch)
    }

    @Test
    fun `empty and missing queries have no current match and reset the index`() {
        state.step(-1)
        state.query.edit { replace(0, length, "missing") }
        assertTrue(state.matches.isEmpty())
        assertEquals(-1, state.currentMatch)
        state.step(1)
        state.reconcileMatches()

        state.query.edit { replace(0, length, "") }
        assertTrue(state.matches.isEmpty())
        assertEquals(-1, state.currentMatch)
        state.query.edit { replace(0, length, "roadmap") }
        assertEquals(0, state.currentMatch)
    }

    @Test
    fun `matches follow the query and the document without changing the selection`() {
        session.select(TextRange(1, 4))
        val html = session.html
        state.toggle()
        state.query.edit { replace(0, length, "MAP") }

        assertEquals(listOf(TextRange(4, 7), TextRange(12, 15), TextRange(20, 23)), state.matches)
        state.step(-1)
        assertEquals(2, state.currentMatch)
        assertEquals(TextRange(1, 4), session.selection)
        assertEquals(html, session.html)
        assertFalse(session.canUndo)

        state.close()
        assertFalse(state.open)
        assertTrue(session.highlights.isEmpty())
    }
}
