package com.singularity.todo.core.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Description
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.ui.preview.PreviewThemed
import com.singularity.todo.core.ui.preview.noopClick
import com.singularity.todo.core.ui.text.SelectableText
import com.singularity.todo.core.ui.text.UnselectableContent
import org.jetbrains.compose.resources.stringResource
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.action_create_note
import singularity_todo.shared.generated.resources.action_create_task
import singularity_todo.shared.generated.resources.empty_no_notes
import singularity_todo.shared.generated.resources.empty_no_notes_subtitle
import singularity_todo.shared.generated.resources.empty_no_results
import singularity_todo.shared.generated.resources.empty_no_tasks
import singularity_todo.shared.generated.resources.empty_no_tasks_subtitle
import singularity_todo.shared.generated.resources.empty_nothing_here
import singularity_todo.shared.generated.resources.empty_try_different_search

/**
 * Type alias for the `actions` slot in [EmptyState] — allows callers to pass
 * trailing action buttons as a composable lambda with [ColumnScope] access.
 */
typealias EmptyStateActions = @Composable ColumnScope.() -> Unit

/**
 * Centered "nothing here" placeholder used by empty list branches.
 *
 * @param title    Primary message displayed in [MaterialTheme.typography.titleMedium].
 * @param subtitle Optional secondary message in [MaterialTheme.typography.bodyMedium].
 * @param icon     Optional illustration drawn above the title. `null` (the default)
 *   renders the text-only form. Material 3 empty states carry an icon or an
 *   illustration, so a screen that has one passes it here.
 * @param iconContentDescription Description announced for the [icon]. `null` (the
 *   default) makes the icon decorative — the right choice when the icon only repeats
 *   what the title already says. Give it a description only when the icon carries
 *   meaning the title does not.
 * @param actions  Optional composable slot — e.g. a CTA button. `null` (the default)
 *   renders no action and no extra spacing below the subtitle. Placed below the
 *   subtitle with [Spacer] spacing when non-null.
 * @param modifier Standard Compose modifier.
 * @param testTag  Optional test tag applied to the title text for UI automation.
 */
@Composable
fun EmptyState(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    icon: ImageVector? = null,
    iconContentDescription: String? = null,
    actions: EmptyStateActions? = null,
    testTag: String? = null,
) {
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            icon?.let { vector ->
                Icon(
                    imageVector = vector,
                    contentDescription = iconContentDescription,
                    modifier = Modifier.size(40.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(16.dp))
            }
            SelectableText(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                modifier =
                    Modifier.then(
                        if (testTag != null) Modifier.testTag(testTag) else Modifier,
                    ),
            )
            subtitle?.let {
                SelectableText(
                    text = it,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            // `actions != null` is a real presence check, unlike the previous
            // `actions !== {}`: that compared two distinct lambda objects by
            // reference and was true unconditionally, so the 24.dp spacer
            // rendered even when the caller passed no actions at all.
            if (actions != null) {
                Spacer(Modifier.height(24.dp))
                // The action keeps its own gesture: a long press meant for the
                // button must not start a text selection.
                UnselectableContent { actions() }
            }
        }
    }
}

/**
 * Conditional composable — renders [content] when [condition] is true, otherwise renders nothing.
 * Use instead of `if (cond) { content() }` at the top level of a Composable body.
 */
@Composable
inline fun If(
    condition: Boolean,
    content: @Composable () -> Unit,
) {
    if (condition) content()
}

@Preview
@Composable
private fun EmptyStateLightPreview() =
    PreviewThemed(darkTheme = false) {
        EmptyState(
            title = stringResource(Res.string.empty_no_tasks),
            subtitle = stringResource(Res.string.empty_no_tasks_subtitle),
        )
    }

@Preview
@Composable
private fun EmptyStateDarkPreview() =
    PreviewThemed(darkTheme = true) {
        EmptyState(
            title = stringResource(Res.string.empty_no_results),
            subtitle = stringResource(Res.string.empty_try_different_search),
        )
    }

@Preview
@Composable
private fun EmptyStateNoSubtitlePreview() =
    PreviewThemed(darkTheme = false) {
        EmptyState(title = stringResource(Res.string.empty_nothing_here))
    }

@Preview
@Composable
private fun EmptyStateWithActionsPreview() =
    PreviewThemed(darkTheme = false) {
        EmptyState(
            title = stringResource(Res.string.empty_no_notes),
            subtitle = stringResource(Res.string.empty_no_notes_subtitle),
            icon = Icons.Filled.Description,
            actions = {
                FilledTonalButton(onClick = noopClick) {
                    Text(stringResource(Res.string.action_create_note))
                }
            },
        )
    }

@Preview
@Composable
private fun EmptyStateWithActionsDarkPreview() =
    PreviewThemed(darkTheme = true) {
        EmptyState(
            title = stringResource(Res.string.empty_no_tasks),
            subtitle = stringResource(Res.string.empty_no_tasks_subtitle),
            actions = {
                FilledTonalButton(onClick = noopClick) {
                    Text(stringResource(Res.string.action_create_task))
                }
            },
        )
    }

@Preview
@Composable
private fun LoadingIndicatorLightPreview() =
    PreviewThemed(darkTheme = false) {
        LoadingIndicator()
    }

@Preview
@Composable
private fun LoadingIndicatorDarkPreview() =
    PreviewThemed(darkTheme = true) {
        LoadingIndicator()
    }
