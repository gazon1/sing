package com.singularity.todo.core.ui.rich

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import com.singularity.todo.core.ui.focus.keyboardOwnedByTextEntry
import com.singularity.todo.core.ui.preview.PreviewThemed
import com.singularity.todo.core.ui.preview.noopClick
import org.jetbrains.compose.resources.stringResource
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.action_cancel
import singularity_todo.shared.generated.resources.action_insert
import singularity_todo.shared.generated.resources.link_dialog_title
import singularity_todo.shared.generated.resources.link_dialog_url

@Suppress("FunctionSignature")
@Composable
fun LinkUrlDialog(
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val focusManager = LocalFocusManager.current
    val urlState = rememberTextFieldState()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.link_dialog_title)) },
        text = {
            OutlinedTextField(
                state = urlState,
                label = { Text(stringResource(Res.string.link_dialog_url)) },
                placeholder = { Text("https://example.com") },
                lineLimits = TextFieldLineLimits.SingleLine,
                keyboardOptions =
                    KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        imeAction = ImeAction.Done,
                    ),
                onKeyboardAction = {
                    focusManager.clearFocus()
                    val url = urlState.text.toString()
                    if (url.isNotBlank()) onConfirm(url.trim())
                },
                modifier =
                    Modifier
                        .fillMaxWidth()
                        // A field being typed into owns the keyboard: the
                        // app-wide shortcuts stand down while the caret is in it.
                        .keyboardOwnedByTextEntry(),
            )
        },
        confirmButton = {
            TextButton(
                onClick = {
                    focusManager.clearFocus()
                    val url = urlState.text.toString()
                    if (url.isNotBlank()) onConfirm(url.trim())
                },
                enabled = urlState.text.isNotBlank(),
            ) {
                Text(stringResource(Res.string.action_insert))
            }
        },
        dismissButton = {
            TextButton(onClick = {
                focusManager.clearFocus()
                onDismiss()
            }) {
                Text(stringResource(Res.string.action_cancel))
            }
        },
    )
}

// ===== Preview =====

@androidx.compose.ui.tooling.preview.Preview
@Composable
private fun LinkUrlDialogPreview() =
    PreviewThemed(darkTheme = false) {
        LinkUrlDialog(
            onConfirm = { },
            onDismiss = noopClick,
        )
    }
