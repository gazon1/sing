package com.singularity.todo.feature.notes

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import com.singularity.todo.core.ui.rich.EditorSession
import com.singularity.todo.core.ui.rich.rememberRichTextSession

/**
 * The note editor's session, over the shared rich-text session.
 *
 * The shared session owns the mechanics — the state, the baseline, the observation
 * of changes and the dispatch. What is left here is the note's own reconciliation:
 * a rewrite from outside the editor replaces the content the editor shows.
 *
 * A fresh session is created for each note id, so switching notes never shows the
 * previous note's text or history.
 */
@Composable
fun rememberEditorSession(
    state: EditorState.Editing,
    onBodyChange: (html: String) -> Unit,
): EditorSession {
    val onBodyChangeState = rememberUpdatedState(onBodyChange)

    val session =
        rememberRichTextSession(key = state.id, initialHtml = state.bodySource.text) { html ->
            onBodyChangeState.value(html)
        }

    // The note was rewritten from outside: take the content it now holds.
    //
    // The revision is the editor's signal that the content it shows was replaced
    // rather than typed — a proposal applied to the note, a sync from another
    // device. Without it the editor would keep the old text, and the next
    // keystroke would dispatch that old text over the new one.
    //
    // The count travels with the body, in a `Revisioned`: the first revision is the
    // load itself, which the session already has, and the guard is there so the
    // content is not set twice on the first composition. The body's own count is
    // what says so — the title's count belongs to the title, and a rewrite of the
    // title alone has nothing to do with the content of the body.
    LaunchedEffect(state.id, state.bodySource.revision) {
        if (state.bodySource.revision == 0L) return@LaunchedEffect
        session.replaceContent(state.bodySource.text)
    }

    return session
}
