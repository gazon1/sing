package com.singularity.todo.feature.tags.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.focus.keyboardOwnedByTextEntry
import com.singularity.todo.core.ui.mapTestTagsAsResourceIds
import com.singularity.todo.core.ui.preview.PreviewThemed
import com.singularity.todo.core.ui.preview.noopClick
import com.singularity.todo.core.ui.touchTarget
import com.singularity.todo.feature.projects.presentation.theme.ProjectColorPalette

/**
 * Dialog for creating or renaming a tag. Shows a name input and a colour picker.
 *
 * One dialog serves both flows rather than there being a near-identical
 * `RenameTagDialog`. The only differences are the title, the confirm label and
 * the initial values, so splitting them would guarantee the two drift.
 *
 * ## What survives a rebuild
 *
 * The name is a saveable field and the colour is a saveable piece of state, so a
 * rebuild of the composition brings both back: a person who picked a colour and
 * then had the screen rebuilt finds the colour they picked, not the colour the tag
 * had before. A plain `remember` would lose the pick and quietly put back the old
 * colour — and the person would save the wrong colour without being told.
 *
 * @param initialName pre-filled text field; empty for create.
 * @param initialColor pre-selected swatch. Falls back to the first palette
 *   entry when [initialColor] is 0 (transparent — not a valid stored tag).
 * @param confirmLabel button caption — "Create" or "Save".
 */
@OptIn(ExperimentalLayoutApi::class)
@Suppress("FunctionSignature")
@Composable
fun AddTagDialog(
    onConfirm: (name: String, color: Int) -> Unit,
    onDismiss: () -> Unit,
    title: String = "New Tag",
    initialName: String = "",
    initialColor: Int = 0,
    confirmLabel: String = "Create",
) {
    val nameState = rememberTextFieldState(initialName)
    var selectedColor by rememberSaveable {
        mutableStateOf(if (initialColor != 0) initialColor else ProjectColorPalette.all.first())
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        // A dialog is its own Android window, so the app-root
        // testTagsAsResourceId never reaches it. Without this the tags on the
        // swatches are invisible to Maestro.
        modifier = Modifier.mapTestTagsAsResourceIds(),
        title = { Text(title) },
        text = {
            Column {
                OutlinedTextField(
                    state = nameState,
                    label = { Text("Name") },
                    lineLimits = TextFieldLineLimits.SingleLine,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            // A field being typed into owns the keyboard: the
                            // app-wide shortcuts stand down while the caret is in it.
                            .keyboardOwnedByTextEntry(),
                )

                Spacer(modifier = Modifier.height(16.dp))

                Text(
                    text = "Color",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Spacer(modifier = Modifier.height(8.dp))

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ProjectColorPalette.all.forEach { color ->
                        Box(
                            modifier =
                                Modifier
                                    .testTag(TestTags.tagColorSwatch(color))
                                    .mapTestTagsAsResourceIds()
                                    .touchTarget()
                                    .size(36.dp)
                                    .clip(CircleShape)
                                    .background(Color(color))
                                    .clickable(role = Role.Button) { selectedColor = color },
                        ) {
                            if (color == selectedColor) {
                                Icon(
                                    imageVector = Icons.Filled.Check,
                                    contentDescription = null,
                                    tint = Color.White,
                                    modifier =
                                        Modifier
                                            .testTag(TestTags.tagColorSelected(color))
                                            .mapTestTagsAsResourceIds()
                                            .size(36.dp)
                                            .padding(6.dp),
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(nameState.text.toString().trim(), selectedColor) },
                enabled = nameState.text.isNotBlank(),
            ) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

// ===== Preview =====

@androidx.compose.ui.tooling.preview.Preview
@Composable
private fun AddTagDialogCreatePreview() =
    PreviewThemed(darkTheme = false) {
        AddTagDialog(
            onConfirm = { _, _ -> },
            onDismiss = noopClick,
        )
    }

@androidx.compose.ui.tooling.preview.Preview
@Composable
private fun AddTagDialogRenamePreview() =
    PreviewThemed(darkTheme = true) {
        AddTagDialog(
            onConfirm = { _, _ -> },
            onDismiss = noopClick,
            title = "Rename Tag",
            initialName = "work",
            initialColor = 0xFFE91E63.toInt(),
            confirmLabel = "Save",
        )
    }
