package com.singularity.todo.feature.notes.presentation.screen

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import com.singularity.todo.core.ui.rich.EditorHighlight
import com.singularity.todo.core.ui.rich.EditorSession
import com.singularity.todo.feature.notes.presentation.components.findMatches
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList

/**
 * The find-in-note state of the editor.
 *
 * A search is a way of reading the note, not a way of writing it: the bar
 * holds the query, the editor holds the matches, and nothing here writes into
 * the document or moves the caret. The state is its own holder because those
 * rules are the feature's, not the screen's.
 *
 * @param query the query the person typed.
 * @param session the editor the matches are drawn over.
 */
@Stable
internal class NoteFindState internal constructor(val query: TextFieldState, private val session: EditorSession) {
    /** Whether the bar is open. */
    var open by mutableStateOf(false)
        private set

    val matches: ImmutableList<TextRange> by derivedStateOf {
        findMatches(session.text, query.text.toString()).toImmutableList()
    }

    private var matchIndex by mutableIntStateOf(0)

    /** The current match, or -1 when the query has no matches. */
    val currentMatch: Int
        get() = if (matches.isEmpty()) -1 else matchIndex.coerceIn(0, matches.lastIndex)

    /** Keep the index within the new results even if the results later grow again. */
    fun reconcileMatches() {
        matchIndex = currentMatch.coerceAtLeast(0)
    }

    /** The bar opens and closes; the matches leave the text with the bar. */
    fun toggle() {
        open = !open
        if (!open) {
            session.clearHighlights()
        }
    }

    /** The bar closes and the matches leave the text. */
    fun close() {
        open = false
        session.clearHighlights()
    }

    /**
     * The current match moves one step forward or backward.
     *
     * @param delta one step forward, or one step backward.
     */
    fun step(delta: Int) {
        val count = matches.size
        if (count == 0) return
        matchIndex = (currentMatch + delta + count) % count
    }
}

/**
 * The find state of the editor, with the matches drawn over the note.
 *
 * The matches are found in the text the editor draws, read through a derived
 * state so that the bar is recomposed when the note changes under it — a
 * match that was found in the old text is not a match in the new one.
 *
 * The current match is drawn in the theme's accent and the others in a
 * quieter shade of it, so the one the person is on is the one that stands out.
 *
 * @param session the editor the matches are drawn over.
 * @return the state of the search, with the matches it found.
 */
@Composable
internal fun rememberNoteFindState(session: EditorSession): NoteFindState {
    val query = rememberTextFieldState()
    val state = remember(session) { NoteFindState(query, session) }
    val matches = state.matches
    val safeMatch = state.currentMatch
    SideEffect { state.reconcileMatches() }

    val currentMatchColor = MaterialTheme.colorScheme.tertiary
    val otherMatchColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)
    // A replacement clears highlights even when the new text has the same match ranges.
    LaunchedEffect(session, matches, safeMatch, state.open, currentMatchColor, otherMatchColor, session.highlights) {
        val highlights =
            if (!state.open) {
                emptyList()
            } else {
                matches.mapIndexed { index, range ->
                    EditorHighlight(
                        range = range,
                        color = if (index == safeMatch) currentMatchColor else otherMatchColor,
                    )
                }
            }
        if (session.highlights != highlights) {
            session.setHighlights(highlights)
        }
    }

    return state
}
