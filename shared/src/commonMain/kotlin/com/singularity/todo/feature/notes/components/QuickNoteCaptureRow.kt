package com.singularity.todo.feature.notes.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.error.toMessage
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.feature.notes.NoteId
import com.singularity.todo.feature.notes.domain.port.NotesRepository
import kotlinx.coroutines.launch

/**
 * The quick capture of a note, on a surface that is not the notes list.
 *
 * The notes list has its own quick-add row, and this is the same capture with
 * one thing added: the note it makes is *opened* when it is made. On the notes
 * list the editor opens from inside the notes graph; from a list of tasks, a
 * list of projects or a list of tags, the note is opened through the app's own
 * navigation — the caller says where the note goes with [onCreated].
 *
 * The note is a plain note: it belongs to no task and to no project, because a
 * list has no single subject to attach it to. What the capture makes is a note
 * with a title, and the person who wrote it decides afterwards what it is for.
 *
 * A failed write is *said*: the row shows what went wrong instead of swallowing
 * the failure — a capture that silently does nothing reads as a capture that
 * worked and lost the note.
 *
 * @param notes the repository the note is written through.
 * @param onCreated called with the id of the note that was created. The caller
 *   decides where the note opens.
 * @param modifier the modifier of the row.
 * @param placeholder the hint the empty row shows. The default is the app's own
 *   wording for a quick note.
 * @param testTag the tag the field is drawn with — the address a test types into.
 */
@Composable
fun QuickNoteCaptureRow(
    notes: NotesRepository,
    onCreated: (NoteId) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    testTag: String = TestTags.QUICK_NOTE_CAPTURE_INPUT,
) {
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf<String?>(null) }

    Column(modifier = modifier) {
        NoteQuickAddRow(
            onSubmit = { title ->
                error = null
                scope.launch {
                    notes
                        .createNoteWithTitle(title)
                        .onSuccess { onCreated(it) }
                        .onFailure { error = it.toMessage("Create note failed") }
                }
            },
            placeholder = placeholder,
            testTag = testTag,
        )
        error?.let { message ->
            Text(
                text = message,
                color = MaterialTheme.colorScheme.error,
                modifier =
                    Modifier
                        .padding(horizontal = 16.dp)
                        .testTag(TestTags.QUICK_NOTE_CAPTURE_ERROR),
            )
        }
    }
}
