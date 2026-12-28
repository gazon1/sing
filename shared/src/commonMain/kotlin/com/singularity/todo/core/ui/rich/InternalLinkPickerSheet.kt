package com.singularity.todo.core.ui.rich

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Note
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Task
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.search.SearchMode
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.components.sheet.rememberAppSheetState
import com.singularity.todo.core.ui.focus.keyboardOwnedByTextEntry
import com.singularity.todo.core.ui.mapTestTagsAsResourceIds
import com.singularity.todo.core.ui.preview.PreviewThemed
import com.singularity.todo.core.ui.preview.noopClick
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import org.jetbrains.compose.resources.stringResource
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.link_kind_note
import singularity_todo.shared.generated.resources.link_kind_task
import singularity_todo.shared.generated.resources.link_picker_hint
import singularity_todo.shared.generated.resources.link_picker_no_results
import singularity_todo.shared.generated.resources.link_picker_placeholder
import singularity_todo.shared.generated.resources.untitled_note
import kotlin.time.Duration.Companion.milliseconds

/**
 * Generic Obsidian-style [[Note]] / [[Task]] link picker.
 *
 * The sheet is intentionally decoupled from Note and Task domain types.
 * The search runs in the [SearchMode] the surface states — the caller passes it
 * in, and the sheet asks the repository in that mode.
 * Callers provide a search function that returns [LinkResult] items — the
 * sheet only renders them. This enables reuse across features and keeps
 * `core/ui/components/` free of feature-domain imports.
 *
 * Usage in NoteEditorScreen:
 * ```kotlin
 * InternalLinkPickerSheet(
 *     onSearch = { q ->
 *         val notes = noteRepo.searchNotes(q, SearchMode.Word).first()
 *         val tasks = taskRepo.searchTasks(q, SearchMode.Word).first()
 *         notes.map { LinkResult(it.id.value, it.title, LinkKind.Note) } +
 *         tasks.map { LinkResult(it.id.value, it.title, LinkKind.Task) }
 *     },
 *     onSelected = { r -> session.richTextState.addLinkToSelection(urlFor(r)) },
 *     onDismiss = { internalLinkPickerVisible = false },
 * )
 * ```
 *
 * @param onSearch Called when the query debounces. Returns merged results.
 * @param onSelected Called with the chosen [LinkResult]. Caller handles URL
 *                   insertion and sheet dismissal.
 * @param onDismiss Called when the user dismisses the sheet.
 * @param initialQuery The query the field starts with. It is the seed, and it is
 *                   applied once: the sheet is composed fresh each time it opens,
 *                   so a caller that keeps the query elsewhere can hand its copy
 *                   back when the sheet comes back.
 * @param onQueryChange Called with the query on every edit. A caller that has to
 *                   survive the sheet being torn down — a rotation — keeps the
 *                   query here and seeds the next sheet with it.
 */
@OptIn(ExperimentalMaterial3Api::class, FlowPreview::class)
@Composable
fun InternalLinkPickerSheet(
    onSearch: suspend (String) -> List<LinkResult>,
    onSelected: (LinkResult) -> Unit,
    onDismiss: () -> Unit,
    initialQuery: String = "",
    onQueryChange: (String) -> Unit = {},
) {
    val sheetState = rememberAppSheetState(initialValue = SheetValue.Expanded)
    // The sheet owns the query while it is open: the field is local, seeded once
    // from the caller's copy, and every edit is handed back so the caller can
    // keep a copy that outlives the sheet.
    //
    // The seed is safe because the sheet is composed fresh each time it opens —
    // the caller decides whether the sheet is open at all. The caller's copy is
    // a copy and not an owner: nothing writes the text while the sheet is open,
    // so the field never has to take a value back.
    val queryState = rememberTextFieldState(initialText = initialQuery)
    val currentOnQueryChange by rememberUpdatedState(onQueryChange)
    LaunchedEffect(queryState) {
        snapshotFlow { queryState.text.toString() }
            .collect { text -> currentOnQueryChange(text) }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        // The sheet is a window of its own; without this the query field's tag
        // does not cross the window boundary and stays unaddressable on device.
        modifier = Modifier.mapTestTagsAsResourceIds(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // Search field
            val focusManager = LocalFocusManager.current
            OutlinedTextField(
                state = queryState,
                placeholder = { Text(stringResource(Res.string.link_picker_placeholder)) },
                leadingIcon = {
                    Icon(Icons.Default.Search, contentDescription = null)
                },
                lineLimits = TextFieldLineLimits.SingleLine,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                onKeyboardAction = { focusManager.clearFocus() },
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        // A field being typed into owns the keyboard: the
                        // app-wide shortcuts stand down while the caret is in it.
                        .keyboardOwnedByTextEntry()
                        .testTag(TestTags.INTERNAL_LINK_PICKER_QUERY),
            )

            Spacer(Modifier.height(8.dp))

            // Results
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .height(320.dp),
            ) {
                var isLoading by remember { mutableStateOf(false) }
                var shownResults by remember { mutableStateOf<List<LinkResult>>(emptyList()) }

                // Debounced search. collectLatest, not collect: a slow search must not
                // overwrite the results of a newer one.
                LaunchedEffect(queryState) {
                    snapshotFlow { queryState.text.toString() }
                        .debounce(300.milliseconds)
                        .distinctUntilChanged()
                        .filter { it.isNotBlank() }
                        .collectLatest { q ->
                            isLoading = true
                            shownResults = onSearch(q)
                            isLoading = false
                        }
                }

                when {
                    isLoading -> {
                        CircularProgressIndicator(
                            modifier = Modifier.align(Alignment.Center),
                        )
                    }

                    queryState.text.isBlank() -> {
                        Text(
                            stringResource(Res.string.link_picker_hint),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier =
                                Modifier
                                    .align(Alignment.Center)
                                    .padding(16.dp),
                        )
                    }

                    shownResults.isEmpty() -> {
                        Text(
                            stringResource(Res.string.link_picker_no_results),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier =
                                Modifier
                                    .align(Alignment.Center)
                                    .padding(16.dp),
                        )
                    }

                    else -> {
                        LazyColumn {
                            items(shownResults, key = { "${it.kind}_${it.id}" }) { result ->
                                LinkResultItem(result = result, onClick = {
                                    onSelected(result)
                                    onDismiss()
                                })
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LinkResultItem(
    result: LinkResult,
    onClick: () -> Unit,
) {
    // The name a result with no title of its own is shown under. It is read
    // here, not inside the row's lambda: a resource is read in composition.
    val untitled = stringResource(Res.string.untitled_note)
    val icon =
        when (result.kind) {
            LinkKind.Note -> Icons.AutoMirrored.Filled.Note
            LinkKind.Task -> Icons.Default.Task
        }
    androidx.compose.material3.ListItem(
        headlineContent = {
            Text(
                text = result.title.ifBlank { "($untitled)" },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        supportingContent = {
            Text(
                text =
                    when (result.kind) {
                        LinkKind.Note -> stringResource(Res.string.link_kind_note)
                        LinkKind.Task -> stringResource(Res.string.link_kind_task)
                    },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        leadingContent = {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
        },
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(horizontal = 16.dp, vertical = 4.dp),
    )
}

// ===== Preview =====

// The search field is created inside the sheet, so a preview always renders the
// "type to search" state — the results list only appears after the debounce.
@androidx.compose.ui.tooling.preview.Preview
@Composable
private fun InternalLinkPickerSheetPreview() =
    PreviewThemed(darkTheme = false) {
        val results =
            listOf(
                LinkResult("n1", "Ideas", LinkKind.Note),
                LinkResult("t1", "Buy groceries", LinkKind.Task),
            )
        InternalLinkPickerSheet(
            onSearch = { results },
            onSelected = { },
            onDismiss = noopClick,
        )
    }
