package com.singularity.todo.feature.attachments.annotation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.singularity.todo.core.attachments.AttachmentId
import com.singularity.todo.core.attachments.annotation.AnchorResolution
import com.singularity.todo.core.attachments.annotation.AttachmentAnnotation
import com.singularity.todo.core.attachments.annotation.AttachmentAnnotationId
import com.singularity.todo.core.attachments.annotation.TextRange
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.ui.IntentActions
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.components.sheet.rememberAppSheetState
import com.singularity.todo.core.ui.focus.keyboardOwnedByTextEntry
import com.singularity.todo.core.ui.preview.PreviewThemed
import com.singularity.todo.core.ui.text.SelectableText
import com.singularity.todo.core.ui.textfields.TextFieldFlush
import com.singularity.todo.core.ui.textfields.rememberBridgedTextFieldState
import com.singularity.todo.preview.PreviewFixtures
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.action_cancel
import singularity_todo.shared.generated.resources.action_delete
import singularity_todo.shared.generated.resources.action_edit
import singularity_todo.shared.generated.resources.action_save
import singularity_todo.shared.generated.resources.annotation_edit_title
import singularity_todo.shared.generated.resources.annotation_end
import singularity_todo.shared.generated.resources.annotation_new
import singularity_todo.shared.generated.resources.annotation_no_note
import singularity_todo.shared.generated.resources.annotation_note
import singularity_todo.shared.generated.resources.annotation_selected_text
import singularity_todo.shared.generated.resources.annotation_start
import singularity_todo.shared.generated.resources.annotation_text_changed
import singularity_todo.shared.generated.resources.annotations_count
import singularity_todo.shared.generated.resources.annotations_empty
import singularity_todo.shared.generated.resources.annotations_label
import singularity_todo.shared.generated.resources.annotations_title

/**
 * The annotation entry point for a text attachment: a button that opens the list, and the
 * sheet the list lives in.
 *
 * Rendered over the loaded text by
 * [com.singularity.todo.feature.attachments.viewer.TextViewerScreen]. The ViewModel is
 * obtained per attachment through `parametersOf`, so two attachments open in two nav
 * entries do not share one panel.
 *
 * The create form takes explicit offsets and prefills the quote from them — Compose
 * Multiplatform has no supported way to read a text selection back, so this is the honest
 * shape rather than a faked one. See ADR `2026-10-07-annotation-anchor-model`.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AttachmentAnnotationPanel(
    attachmentId: AttachmentId,
    documentText: String,
    modifier: Modifier = Modifier,
    snackbarHostState: SnackbarHostState = remember { SnackbarHostState() },
) {
    val viewModel: AttachmentAnnotationViewModel =
        koinViewModel {
            parametersOf(attachmentId)
        }
    val state by viewModel.stateFlow.collectAsStateWithLifecycle()
    val onIntent = IntentActions<AttachmentAnnotationIntent> { viewModel.onIntent(it) }

    // The panel needs the file to tell a stale note from a good one, and the viewer is the
    // only thing that has read it.
    LaunchedEffect(documentText) { onIntent(AttachmentAnnotationIntent.DocumentLoaded(documentText)) }

    // A write that fails and reports nowhere is the defect class this project keeps
    // removing, so the event is surfaced rather than swallowed.
    LaunchedEffect(viewModel, snackbarHostState) {
        viewModel.events.collect { event ->
            when (event) {
                is AttachmentAnnotationUiEvent.ShowError -> snackbarHostState.showSnackbar(event.message)
            }
        }
    }

    FloatingActionButton(
        onClick = { onIntent(AttachmentAnnotationIntent.OpenSheet) },
        modifier = modifier,
    ) {
        Text(text = annotationCountLabel(state))
    }

    val content = state as? AttachmentAnnotationUiState.Content ?: return
    if (!content.sheetOpen) return

    ModalBottomSheet(
        onDismissRequest = { onIntent(AttachmentAnnotationIntent.CloseSheet) },
        sheetState = rememberAppSheetState(initialValue = SheetValue.Hidden),
    ) {
        AnnotationSheetContent(state = content, onIntent = onIntent)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AnnotationSheetContent(
    state: AttachmentAnnotationUiState.Content,
    onIntent: IntentActions<AttachmentAnnotationIntent>,
) {
    Column(modifier = Modifier.padding(horizontal = 16.dp)) {
        Text(
            pluralStringResource(Res.plurals.annotations_title, state.annotations.size, state.annotations.size),
            style = MaterialTheme.typography.titleMedium,
        )

        val draft = state.draft
        if (draft != null) {
            AnnotationEditorForm(
                draft = draft,
                onIntent = onIntent,
                modifier = Modifier.padding(vertical = 12.dp),
            )
            return@Column
        }

        Button(
            onClick = {
                // The whole document is the default selection: the user narrows it with the
                // two offset fields rather than being asked to do both at once.
                onIntent(
                    AttachmentAnnotationIntent.OpenEditor(
                        start = 0,
                        end = state.documentText.length,
                        quote = state.documentText,
                    ),
                )
            },
            modifier = Modifier.padding(vertical = 8.dp),
        ) {
            Text(stringResource(Res.string.annotation_new))
        }

        if (state.annotations.isEmpty()) {
            Text(
                stringResource(Res.string.annotations_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            return@Column
        }

        LazyColumn(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
            items(state.annotations, key = { it.annotation.id.value }) { resolved ->
                AnnotationRow(annotation = resolved, onIntent = onIntent)
            }
        }
    }
}

/** One note: the quoted words, the note itself, and the two things a user can do to it. */
@Composable
private fun AnnotationRow(
    annotation: ResolvedAnnotation,
    onIntent: IntentActions<AttachmentAnnotationIntent>,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SelectableText(
                text = "\"${annotation.annotation.range.quote.take(80)}\"",
                style = MaterialTheme.typography.bodyMedium.copy(fontStyle = FontStyle.Italic),
                modifier = Modifier.weight(1f),
            )
            if (annotation.isStale) {
                // A label, not a chip: `AssistChip` needs an onClick, and the only honest
                // handler here is none — the note is already on screen, already editable,
                // already deletable. A chip that swallowed the tap would look actionable
                // and do nothing.
                Text(
                    text = stringResource(Res.string.annotation_text_changed),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        SelectableText(
            text = annotation.annotation.note.ifBlank { stringResource(Res.string.annotation_no_note) },
            style = MaterialTheme.typography.bodyLarge,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(
                onClick = { onIntent(AttachmentAnnotationIntent.EditAnnotation(annotation.annotation.id)) },
            ) {
                Text(stringResource(Res.string.action_edit))
            }
            TextButton(
                onClick = { onIntent(AttachmentAnnotationIntent.Delete(annotation.annotation.id)) },
            ) {
                Text(stringResource(Res.string.action_delete))
            }
        }
    }
}

/**
 * The create/edit form.
 *
 * The offset fields are editable only when creating: re-anchoring an existing note is a
 * different operation from editing its words, and letting one form do both would let a note
 * edit silently move what the note points at.
 */
@Composable
private fun AnnotationEditorForm(
    draft: AnnotationDraft,
    onIntent: IntentActions<AttachmentAnnotationIntent>,
    modifier: Modifier = Modifier,
) {
    val isEditing = draft.editing != null
    // The states are created above the quote field's visibility check: a state created
    // inside the `if` would be thrown away on the first recomposition.
    //
    // The save writes the annotation from the draft, and the draft is fed by the
    // fields' pushes — the save button asks for the pushes to happen now.
    val startFlush = remember { TextFieldFlush() }
    val endFlush = remember { TextFieldFlush() }
    val quoteFlush = remember { TextFieldFlush() }
    val noteFlush = remember { TextFieldFlush() }
    val startState =
        rememberBridgedTextFieldState(
            source = draft.startSource,
            onTextChanged = { onIntent(AttachmentAnnotationIntent.DraftStartChanged(it)) },
            flush = startFlush,
        )
    val endState =
        rememberBridgedTextFieldState(
            source = draft.endSource,
            onTextChanged = { onIntent(AttachmentAnnotationIntent.DraftEndChanged(it)) },
            flush = endFlush,
        )
    val quoteState =
        rememberBridgedTextFieldState(
            source = draft.quoteSource,
            onTextChanged = { onIntent(AttachmentAnnotationIntent.DraftQuoteChanged(it)) },
            flush = quoteFlush,
        )
    val noteState =
        rememberBridgedTextFieldState(
            source = draft.noteSource,
            onTextChanged = { onIntent(AttachmentAnnotationIntent.DraftNoteChanged(it)) },
            flush = noteFlush,
        )
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val title = if (isEditing) Res.string.annotation_edit_title else Res.string.annotation_new
        Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
        AnnotationOffsetFields(
            startState = startState,
            endState = endState,
            isEditing = isEditing,
        )
        if (!isEditing) {
            OutlinedTextField(
                state = quoteState,
                label = { Text(stringResource(Res.string.annotation_selected_text)) },
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .testTag(TestTags.Annotation.QUOTE_INPUT)
                        // A field being typed into owns the keyboard: the
                        // app-wide shortcuts stand down while the caret is in it.
                        .keyboardOwnedByTextEntry(),
            )
        }
        OutlinedTextField(
            state = noteState,
            label = { Text(stringResource(Res.string.annotation_note)) },
            modifier =
                Modifier
                    .fillMaxWidth()
                    .testTag(TestTags.Annotation.NOTE_INPUT)
                    // A field being typed into owns the keyboard: the
                    // app-wide shortcuts stand down while the caret is in it.
                    .keyboardOwnedByTextEntry(),
        )
        AnnotationEditorActions(
            onSave = {
                // The fields that take part in this submit.
                //
                // The offsets are editable only while the note is created, and the quoted
                // words are shown only while it is created: an edit changes the words of
                // the note, never what it points at. A field that is not part of the form
                // does not take part in the submit — otherwise the API would allow the
                // disabled fields to send data, and the contract of the form would be
                // "four fields, of which two are ignored".
                val fieldsInSubmit =
                    if (isEditing) {
                        listOf(noteFlush)
                    } else {
                        listOf(startFlush, endFlush, quoteFlush, noteFlush)
                    }
                fieldsInSubmit.forEach { it.flush() }
                onIntent(AttachmentAnnotationIntent.SubmitEditor)
            },
            onCancel = { onIntent(AttachmentAnnotationIntent.CloseEditor) },
        )
    }
}

/**
 * The two offset fields, side by side.
 *
 * They are editable only while the note is created: re-anchoring an existing note is a
 * different operation from editing its words, and letting one form do both would let a note
 * edit silently move what the note points at.
 */
@Composable
private fun AnnotationOffsetFields(
    startState: TextFieldState,
    endState: TextFieldState,
    isEditing: Boolean,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            state = startState,
            label = { Text(stringResource(Res.string.annotation_start)) },
            lineLimits = TextFieldLineLimits.SingleLine,
            enabled = !isEditing,
            modifier =
                Modifier
                    .weight(1f)
                    .testTag(TestTags.Annotation.START_INPUT)
                    // A field being typed into owns the keyboard: the
                    // app-wide shortcuts stand down while the caret is in it.
                    .keyboardOwnedByTextEntry(),
        )
        OutlinedTextField(
            state = endState,
            label = { Text(stringResource(Res.string.annotation_end)) },
            lineLimits = TextFieldLineLimits.SingleLine,
            enabled = !isEditing,
            modifier =
                Modifier
                    .weight(1f)
                    .testTag(TestTags.Annotation.END_INPUT)
                    // A field being typed into owns the keyboard: the
                    // app-wide shortcuts stand down while the caret is in it.
                    .keyboardOwnedByTextEntry(),
        )
    }
}

@Composable
private fun AnnotationEditorActions(
    onSave: () -> Unit,
    onCancel: () -> Unit,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = onSave) {
            Text(stringResource(Res.string.action_save))
        }
        TextButton(onClick = onCancel) {
            Text(stringResource(Res.string.action_cancel))
        }
    }
}

/**
 * The button label doubles as the list's summary, so the count is visible before the sheet
 * opens — a button that says "Notes" tells a user with three notes nothing.
 */
@Composable
private fun annotationCountLabel(state: AttachmentAnnotationUiState): String {
    val count = (state as? AttachmentAnnotationUiState.Content)?.annotations?.size ?: return "…"
    return if (count == 0) {
        stringResource(Res.string.annotations_label)
    } else {
        pluralStringResource(Res.plurals.annotations_count, count, count)
    }
}

// ===== Preview =====

@androidx.compose.ui.tooling.preview.Preview
@Composable
private fun AnnotationSheetContentPreview() =
    PreviewThemed(darkTheme = false) {
        val attachmentId = AttachmentId.fromString("att_1")
        val fresh =
            AttachmentAnnotation(
                id = AttachmentAnnotationId.fromString("ann_1"),
                range =
                    TextRange(
                        attachmentId = attachmentId,
                        start = 0,
                        end = 5,
                        quote = "Hello",
                    ),
                note = "Greeting to reword",
                userId = UserId.anonymous,
                createdAt = PreviewFixtures.now,
                updatedAt = PreviewFixtures.now,
            )
        AnnotationSheetContent(
            state =
                AttachmentAnnotationUiState.Content(
                    annotations =
                        listOf(
                            ResolvedAnnotation(fresh, AnchorResolution.Exact(start = 0, end = 5)),
                            ResolvedAnnotation(
                                annotation =
                                    fresh.copy(
                                        id = AttachmentAnnotationId.fromString("ann_2"),
                                        range = fresh.range.copy(quote = "Goodbye", start = 6, end = 13),
                                    ),
                                resolution = AnchorResolution.Stale,
                            ),
                        ),
                    documentText = "Hello world",
                    sheetOpen = true,
                    draft = null,
                ),
            onIntent = IntentActions<AttachmentAnnotationIntent> { },
        )
    }
