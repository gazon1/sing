package com.singularity.todo.feature.notes.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.singularity.todo.feature.nav.AppDestination
import com.singularity.todo.feature.nav.LocalAppNavigator
import com.singularity.todo.feature.notes.domain.port.NotesRepository
import org.koin.compose.koinInject

/**
 * The quick capture of a note, wired the way the app wires it.
 *
 * [QuickNoteCaptureRow] is the capture without the wiring: it takes the
 * repository and says what to do with the note it wrote. This is that capture
 * with the wiring the app has: the repository comes from the graph, and the
 * note that was made opens where it was written — in the notes graph, on the
 * preview of the new note.
 *
 * A surface that is not the notes list draws this one composable and says
 * nothing else about notes: where the note is written and where it opens are
 * the notes feature's business, and a surface that had to know them would know
 * too much.
 *
 * @param modifier the modifier of the row.
 */
@Composable
fun QuickNoteCapture(modifier: Modifier = Modifier) {
    val notes: NotesRepository = koinInject()
    val appNav = LocalAppNavigator.current
    QuickNoteCaptureRow(
        notes = notes,
        onCreated = { id ->
            appNav.navigate(
                AppDestination.NotesGraph(AppDestination.NotesStartRoute.Preview(id)),
            )
        },
        modifier = modifier,
    )
}
