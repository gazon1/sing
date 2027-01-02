package com.singularity.todo.feature.tags

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.singularity.todo.feature.notes.components.QuickNoteCapture
import org.koin.compose.viewmodel.koinViewModel

/**
 * The tags feature's entry point into the Settings destination.
 *
 * The settings host composes this and nothing else of the tags feature: the
 * [TagsViewModel] is resolved here, so the tags feature owns the wiring of its
 * own screen (ADR
 * `2026-12-13-the-settings-host-composes-features-through-their-entry-points`).
 */
@Composable
fun TagsSettingsEntry(
    onOpenTag: (TagId) -> Unit,
    modifier: Modifier = Modifier,
) {
    val viewModel: TagsViewModel = koinViewModel()
    TagsScreen(
        viewModel = viewModel,
        onOpenTag = onOpenTag,
        modifier = modifier,
        // The tag list is where a person is looking at what they have
        // labelled, and a thought that arrives there should not have to be
        // walked to the notes list to be written down.
        quickCapture = { QuickNoteCapture() },
    )
}
