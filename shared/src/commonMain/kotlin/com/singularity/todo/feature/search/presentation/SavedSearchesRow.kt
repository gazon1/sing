package com.singularity.todo.feature.search.presentation

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.focus.keyboardOwnedByTextEntry
import com.singularity.todo.core.ui.mapTestTagsAsResourceIds
import com.singularity.todo.core.ui.preview.PreviewThemed
import com.singularity.todo.core.ui.preview.noopClick
import com.singularity.todo.core.ui.text.SelectableText
import com.singularity.todo.core.ui.textfields.rememberAnchoredTextFieldState
import com.singularity.todo.feature.search.domain.SavedSearch
import com.singularity.todo.feature.search.domain.SavedSearchId
import com.singularity.todo.feature.search.savedSearchSuggestions
import com.singularity.todo.preview.PreviewFixtures
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList

/**
 * Horizontal row of saved search chips shown above search results.
 *
 * - Active saved search (if any) shows a filled star.
 * - Other saved searches show outlined star.
 * - "+" chip opens the save dialog via [onSaveClick].
 * - Long-press any saved search chip opens a context menu with Rename / Delete.
 *
 * The row is also the screen's suggestion surface: [query] narrows the chips to
 * the saved searches it matches (see [savedSearchSuggestions]), so the saved
 * searches that answer what is being typed stay reachable while the results are
 * on screen. The row is the suggestion surface rather than a second list under
 * the field because the same chips would otherwise appear twice.
 *
 * @param query the text in the search field. Blank offers every saved search.
 * @param savedSearches every saved search of the profile.
 * @param activeSavedSearchId the saved search the field was loaded from, if any.
 * @param onLoadSearch what a chip tap asks for.
 * @param onSaveClick what the "Save" chip asks for.
 * @param onRename what the long-press menu asks for.
 * @param onDelete what the long-press menu asks for.
 * @param modifier the modifier applied to the row.
 * @param showSuggestions when false, the suggested saved-search chips are hidden;
 *   the Save chip stays so the current query can still be saved.
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
fun SavedSearchesRow(
    savedSearches: ImmutableList<SavedSearch>,
    activeSavedSearchId: SavedSearchId?,
    onLoadSearch: (SavedSearchId) -> Unit,
    onSaveClick: () -> Unit,
    onRename: (SavedSearchId, String) -> Unit,
    onDelete: (SavedSearchId) -> Unit,
    modifier: Modifier = Modifier,
    query: String = "",
    showSuggestions: Boolean = true,
) {
    val suggestions = remember(savedSearches, query) { savedSearchSuggestions(savedSearches, query) }
    var openMenuId by remember { mutableStateOf<String?>(null) }

    fun setMenuOpen(
        id: String,
        open: Boolean,
    ) {
        // Two chips can ask in the same frame — one closes while the other opens —
        // and only the one that asked decides its own state.
        openMenuId =
            if (open) {
                id
            } else if (openMenuId == id) {
                null
            } else {
                openMenuId
            }
    }

    LaunchedEffect(suggestions, showSuggestions) {
        // A menu belongs to a chip that is on the row. The chip can leave it without
        // the person closing the menu — the row is hidden by a dismissal, or the
        // search the person deleted is the one whose menu is open — and the id would
        // survive it: the next time the row came back, the menu would be open over a
        // chip nobody pressed. The write is to local state only, and it does not
        // change either key, so this cannot feed itself.
        val menuIsStale =
            openMenuId != null &&
                (!showSuggestions || suggestions.none { it.id.raw == openMenuId })
        if (menuIsStale) openMenuId = null
    }

    LazyRow(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // "+" chip to save current search
        item {
            FilterChip(
                selected = false,
                onClick = onSaveClick,
                modifier = Modifier.testTag(TestTags.SavedSearches.SAVE_CHIP),
                label = { Text("Save") },
                leadingIcon = {
                    Icon(
                        Icons.Filled.Add,
                        contentDescription = null,
                        modifier = Modifier.size(FilterChipDefaults.IconSize),
                    )
                },
            )
        }

        if (showSuggestions) {
            // The query hid every saved search. Said in the row's own place, so the
            // screen neither draws an empty row nor a panel over the results.
            if (query.isNotBlank() && suggestions.isEmpty() && savedSearches.isNotEmpty()) {
                item {
                    // Selectable: the line explains why nothing is offered, and a
                    // person who wants to quote it can take it as it is written.
                    SelectableText(
                        text = "No saved searches match",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier =
                            Modifier
                                .testTag(TestTags.SavedSearches.NO_MATCH)
                                .padding(horizontal = 4.dp),
                    )
                }
            }

            // Saved search chips
            items(
                items = suggestions,
                key = { it.id.raw },
            ) { saved ->
                SavedSearchChipWithMenu(
                    saved = saved,
                    isActive = saved.id == activeSavedSearchId,
                    menuExpanded = openMenuId == saved.id.raw,
                    onMenuExpandedChange = { expanded -> setMenuOpen(saved.id.raw, expanded) },
                    onClick = { onLoadSearch(saved.id) },
                    onRename = { newName -> onRename(saved.id, newName) },
                    onDelete = { onDelete(saved.id) },
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun SavedSearchChipWithMenu(
    saved: SavedSearch,
    isActive: Boolean,
    menuExpanded: Boolean,
    onMenuExpandedChange: (Boolean) -> Unit,
    onClick: () -> Unit,
    onRename: (String) -> Unit,
    onDelete: () -> Unit,
) {
    // Anchored, not seeded: the chip lives as long as the list does, and the saved
    // name can change underneath it — the rename is applied elsewhere, the list is
    // refreshed, the name comes back from a sync. A one-way seed would leave the
    // field showing the old name; the anchored shape follows the value.
    val renameState = rememberAnchoredTextFieldState(saved.name)

    Box {
        FilterChip(
            selected = isActive,
            onClick = onClick,
            label = { SavedSearchChipLabel(saved) },
            leadingIcon = {
                Icon(
                    imageVector = if (isActive) Icons.Filled.Star else Icons.Outlined.Star,
                    contentDescription = null,
                    modifier = Modifier.size(FilterChipDefaults.IconSize),
                )
            },
            modifier =
                Modifier
                    .testTag(TestTags.SavedSearches.chip(saved.name))
                    .combinedClickable(
                        role = Role.Button,
                        onClick = onClick,
                        onLongClick = { onMenuExpandedChange(true) },
                    ),
        )

        DropdownMenu(
            expanded = menuExpanded,
            onDismissRequest = { onMenuExpandedChange(false) },
            // Renders in its own popup window — mapTestTagsAsResourceIds required
            // so Maestro id: selectors can find items inside the menu.
            modifier = Modifier.mapTestTagsAsResourceIds(),
        ) {
            // Rename row with inline text field. The menu is a popup, so the
            // desktop harness presses these through `clickTagFirst` — a popup is
            // composed in two windows while it animates.
            DropdownMenuItem(
                text = {
                    Column(
                        verticalArrangement =
                            androidx.compose.foundation.layout.Arrangement
                                .spacedBy(4.dp),
                    ) {
                        Text("Rename", style = MaterialTheme.typography.bodyMedium)
                        OutlinedTextField(
                            state = renameState,
                            lineLimits = TextFieldLineLimits.SingleLine,
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    // A field being typed into owns the keyboard: the
                                    // app-wide shortcuts stand down while the caret is in it.
                                    .keyboardOwnedByTextEntry(),
                        )
                        TextButton(
                            onClick = {
                                val renamed = renameState.text.toString()
                                if (renamed.isNotBlank()) {
                                    onRename(renamed)
                                    renameState.setTextAndPlaceCursorAtEnd(saved.name)
                                }
                                onMenuExpandedChange(false)
                            },
                            modifier =
                                Modifier
                                    .align(androidx.compose.ui.Alignment.End)
                                    .testTag(TestTags.SavedSearches.SEARCH_MENU_RENAME_BUTTON),
                        ) {
                            Text("Rename")
                        }
                    }
                },
                onClick = noopClick,
                leadingIcon = {},
                modifier = Modifier.testTag(TestTags.SavedSearches.SEARCH_MENU_RENAME),
            )
            // Desktop gap: DropdownMenu renders in a separate layer that the desktop
            // Compose test API cannot reach. These tags are for Android/Maestro.
            DropdownMenuItem(
                text = { Text("Delete", color = MaterialTheme.colorScheme.error) },
                onClick = {
                    onDelete()
                    onMenuExpandedChange(false)
                },
                leadingIcon = {},
                modifier = Modifier.testTag(TestTags.SavedSearches.SEARCH_MENU_DELETE),
            )
        }
    }
}

/**
 * The chip's two lines: the name, and the query it stores.
 *
 * The name is what the saved search is called; the query is what it does. A
 * search whose name says nothing about its query — "Work", "Friday" — is hard
 * to pick from a row of chips without it.
 */
@Composable
private fun SavedSearchChipLabel(saved: SavedSearch) {
    Column {
        Text(saved.name, maxLines = 1)
        if (saved.queryString.isNotBlank() && saved.queryString != saved.name) {
            Text(
                text = saved.queryString,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 200.dp),
            )
        }
    }
}

// ===== Preview =====

@androidx.compose.ui.tooling.preview.Preview
@Composable
private fun SavedSearchesRowPreview() =
    PreviewThemed(darkTheme = false) {
        SavedSearchesRow(
            savedSearches =
                listOf(
                    previewSavedSearch("s1", "Overdue", "is:overdue"),
                    previewSavedSearch("s2", "Due this week", "due:7d"),
                    previewSavedSearch("s3", "Work", "tag:work"),
                ).toImmutableList(),
            activeSavedSearchId = SavedSearchId.fromString("s1"),
            onLoadSearch = { },
            onSaveClick = noopClick,
            onRename = { _, _ -> },
            onDelete = { },
        )
    }

@androidx.compose.ui.tooling.preview.Preview
@Composable
private fun SavedSearchesRowEmptyPreview() =
    PreviewThemed(darkTheme = false) {
        SavedSearchesRow(
            savedSearches = persistentListOf(),
            activeSavedSearchId = null,
            onLoadSearch = { },
            onSaveClick = noopClick,
            onRename = { _, _ -> },
            onDelete = { },
        )
    }

private fun previewSavedSearch(
    id: String,
    name: String,
    query: String,
) = SavedSearch(
    id = SavedSearchId.fromString(id),
    userId = UserId.anonymous,
    name = name,
    queryString = query,
    createdAt = PreviewFixtures.now,
    updatedAt = PreviewFixtures.now,
)
