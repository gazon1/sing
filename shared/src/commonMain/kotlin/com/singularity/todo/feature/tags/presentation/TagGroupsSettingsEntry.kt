package com.singularity.todo.feature.tags.presentation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.singularity.todo.feature.tags.presentation.screen.TagGroupsScreen
import com.singularity.todo.feature.tags.presentation.viewmodel.TagGroupsIntent
import com.singularity.todo.feature.tags.presentation.viewmodel.TagGroupsUiState
import com.singularity.todo.feature.tags.presentation.viewmodel.TagGroupsViewModel
import org.koin.compose.viewmodel.koinViewModel

/**
 * The tag groups' entry point into the Settings destination.
 *
 * The settings host composes this and nothing else of the tag groups: the
 * [TagGroupsViewModel] and its state live here (ADR
 * `2026-12-13-the-settings-host-composes-features-through-their-entry-points`).
 */
@Composable
fun TagGroupsSettingsEntry(modifier: Modifier = Modifier) {
    val viewModel: TagGroupsViewModel = koinViewModel()
    val state by viewModel.stateFlow.collectAsStateWithLifecycle()
    TagGroupsScreen(
        state = state,
        onDelete = { id -> viewModel.onIntent(TagGroupsIntent.Delete(id)) },
        modifier = modifier,
    )
}

/**
 * The tag groups as they render without a Koin graph — the shape the settings
 * preview shows. Public so the preview does not have to name the tag groups'
 * state type to draw them.
 */
@Composable
fun TagGroupsSettingsPreview(modifier: Modifier = Modifier) {
    TagGroupsScreen(
        state = TagGroupsUiState.Empty,
        onDelete = {},
        modifier = modifier,
    )
}
