package com.singularity.todo.core.ui.components

import androidx.compose.runtime.Composable
import org.jetbrains.compose.resources.stringResource
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.discard_changes_discard
import singularity_todo.shared.generated.resources.discard_changes_keep_editing
import singularity_todo.shared.generated.resources.discard_changes_message
import singularity_todo.shared.generated.resources.discard_changes_title

/**
 * Confirmation dialog shown when the user tries to navigate away from an unsaved edit.
 *
 * @param onDiscard          Called when the user confirms discarding.
 * @param onKeepEditing     Called when the user chooses to keep editing.
 * @param title              Dialog title text.
 * @param text               Dialog body text.
 * @param discardButtonText  Label for the confirm/discard button.
 * @param keepEditingButtonText Label for the cancel/keep-editing button.
 */
@Composable
fun DiscardChangesDialog(
    onDiscard: () -> Unit,
    onKeepEditing: () -> Unit,
    title: String? = null,
    text: String? = null,
    discardButtonText: String? = null,
    keepEditingButtonText: String? = null,
) = ConfirmActionDialog(
    title = title ?: stringResource(Res.string.discard_changes_title),
    text = text ?: stringResource(Res.string.discard_changes_message),
    confirmButtonText = discardButtonText ?: stringResource(Res.string.discard_changes_discard),
    onConfirm = onDiscard,
    onDismiss = onKeepEditing,
    dismissButtonText = keepEditingButtonText ?: stringResource(Res.string.discard_changes_keep_editing),
)
