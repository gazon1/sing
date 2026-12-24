package com.singularity.todo.core.ui.rich

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.stringResource
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.action_cancel
import singularity_todo.shared.generated.resources.editor_code_block_plain
import singularity_todo.shared.generated.resources.editor_code_block_title

/**
 * Asks which language a code block is written in.
 *
 * The language is part of the block: it is what the block is coloured by, and
 * it is written into the document with the block, so a block that is read later
 * — in another note, in a preview, in a Markdown export — is coloured the same
 * way. A block with no language of its own is offered too: plain code is code.
 *
 * @param onSelected the language that was chosen, or null for a plain block.
 * @param onDismiss the dialog was closed without a choice.
 */
@Suppress("FunctionSignature")
@Composable
fun CodeBlockLanguageDialog(
    onSelected: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    val focusManager = LocalFocusManager.current

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.editor_code_block_title)) },
        text = {
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState()),
            ) {
                CodeBlockLanguages.names.forEach { name ->
                    TextButton(
                        onClick = {
                            focusManager.clearFocus()
                            onSelected(name.takeIf { it != CodeBlockLanguages.PLAIN })
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text =
                                if (name == CodeBlockLanguages.PLAIN) {
                                    stringResource(Res.string.editor_code_block_plain)
                                } else {
                                    name
                                },
                        )
                    }
                }
            }
        },
        confirmButton = {},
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
