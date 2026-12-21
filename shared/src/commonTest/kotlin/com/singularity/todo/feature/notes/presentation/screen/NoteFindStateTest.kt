package com.singularity.todo.feature.notes.presentation.screen

import androidx.compose.foundation.text.input.TextFieldState
import com.singularity.todo.core.ui.rich.EditorSession
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The state of a search in a note.
 *
 * The search walks the matches of the note and says which one the person is
 * on. What is pinned here is the walk: it goes round, it comes back to the
 * first match when it is passed, and a note with no matches at all leaves it
 * where it was — a search with nothing to find is not a search that moves the
 * person anywhere.
 */
@Tag("fast")
class NoteFindStateTest {
    @Test
    fun `the search walks the matches and comes back to the first`() {
        val state = state()

        state.step(delta = 1, matchCount = 3)
        assertEquals(1, state.currentMatch, "the search moved to the next match")

        state.step(delta = 1, matchCount = 3)
        assertEquals(2, state.currentMatch, "the search moved to the next match")

        state.step(delta = 1, matchCount = 3)
        assertEquals(0, state.currentMatch, "the search came round to the first match")

        state.step(delta = -1, matchCount = 3)
        assertEquals(2, state.currentMatch, "the search went back to the last match")
    }

    @Test
    fun `a search with no matches leaves the person where they were`() {
        val state = state()

        state.step(delta = 1, matchCount = 0)

        assertEquals(0, state.currentMatch, "there was nowhere to move to")
    }

    @Test
    fun `a search over fewer matches does not walk past the last one`() {
        // The note was written while the search was open and it has fewer
        // matches now: the person is on a match that is not there any more. The
        // walk starts from the last match that is there — the walk goes on from
        // where the person is, and it goes round.
        val state = state()

        state.step(delta = 1, matchCount = 3)
        state.step(delta = 1, matchCount = 3)
        assertEquals(2, state.currentMatch, "the person is on the last match")

        state.step(delta = 1, matchCount = 2)
        assertEquals(0, state.currentMatch, "the walk starts from the match that is there")
        assertTrue(state.currentMatch in 0 until 2, "the match the person is on is one that is there")
    }

    @Test
    fun `a search over more matches keeps the person on a match that is there`() {
        // The other way round: the note grew while the search was open, and the
        // person is on a match that is still there. The walk goes on from it.
        val state = state()

        state.step(delta = 1, matchCount = 2)
        assertEquals(1, state.currentMatch, "the person is on the second match")

        state.step(delta = 1, matchCount = 5)
        assertEquals(2, state.currentMatch, "the walk went on from the match the person was on")
    }

    @Test
    fun `closing the search leaves the matches with it`() {
        val state = state()

        state.toggle()
        assertEquals(true, state.open, "the bar is open")

        state.close()
        assertEquals(false, state.open, "the bar is closed")
    }

    /** The state of a search over a note with no matches of its own. */
    private fun state(): NoteFindState =
        NoteFindState(
            query = TextFieldState(),
            session = EditorSession.over("<p>The roadmap</p>") {},
        )
}
