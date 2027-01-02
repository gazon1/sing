package com.singularity.todo.feature.notes.components

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.focus.keyboardOwnedByTextEntry
import org.jetbrains.compose.resources.stringResource
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.notes_quick_add

/**
 * The one-line row that captures a note's title and hands it back.
 *
 * The row is the *capture*, not the creation: it holds the words the person
 * typed and gives them to [onSubmit], and what a note becomes out of those
 * words is the caller's business — a plain note, a note attached to a project,
 * a note attached to a task. The capture is therefore one component with one
 * meaning, and it can sit on any surface that has a note to write.
 *
 * The submission is the keyboard's Done action. There is no button: the row is
 * a single field, and the field's own Done key is the way out of it. A blank
 * row is not a submission — nothing is handed back, and the text stays as it
 * was, because a row that ate the word the person typed to check it is a row
 * that lost it.
 *
 * After a submission the row empties itself and gives the focus back — the
 * rule of the screen, written down in
 * `docs/decisions/2026-12-24-desktop-primary-input-focus-policy.md`: the notes
 * quick-add row's `clearFocus()` is a *user action* (a submission), not the
 * screen taking the focus.
 *
 * @param onSubmit called with the trimmed title when a non-blank row is
 *   submitted. The caller owns what the note becomes.
 * @param modifier the modifier of the row.
 * @param placeholder the hint the empty row shows. The default is the app's
 *   own wording for a quick note.
 * @param testTag the tag the field is drawn with — the address a test types
 *   into.
 */
@Composable
fun NoteQuickAddRow(
    onSubmit: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    testTag: String = TestTags.NOTES_QUICK_ADD_INPUT,
) {
    val hint = placeholder ?: stringResource(Res.string.notes_quick_add)
    val textState = rememberTextFieldState()
    val focusManager = LocalFocusManager.current

    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedTextField(
            state = textState,
            placeholder = { Text(hint) },
            modifier =
                Modifier
                    .fillMaxWidth()
                    .testTag(testTag)
                    // A field being typed into owns the keyboard: the
                    // app-wide shortcuts stand down while the caret is in it.
                    .keyboardOwnedByTextEntry(),
            lineLimits = TextFieldLineLimits.SingleLine,
            leadingIcon = {
                Icon(Icons.Default.Add, contentDescription = null)
            },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            onKeyboardAction = {
                val text = textState.text.toString()
                if (text.isNotBlank()) {
                    onSubmit(text.trim())
                    textState.clearText()
                    focusManager.clearFocus()
                }
            },
        )
    }
}
