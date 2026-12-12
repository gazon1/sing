package com.singularity.todo.core.ui.components

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.graphics.Color
import com.singularity.todo.core.ui.monthAbbreviation
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

/*
 * Pure-Kotlin presentation helpers used by [core/ui/components]. No Compose
 * runtime — safe to unit-test directly from `commonTest` without Robolectric.
 *
 * Feature-specific formatters (e.g. `formatAiResult` in `feature/tasks`) live
 * next to their domain types to avoid core → feature back-references.
 */

/**
 * Returns the background and foreground colors for a due-date chip,
 * based on its visual state.
 *
 * @.compose Must be called from a @Composable context — reads [MaterialTheme.colorScheme].
 */
@Composable
@ReadOnlyComposable
internal fun dueChipColors(state: DueVisualState?): Pair<Color, Color> =
    when (state) {
        DueVisualState.Overdue -> {
            MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
        }

        DueVisualState.Today -> {
            MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
        }

        else -> {
            MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
        }
    }

/**
 * Visual state for the due-date chip on the task detail screen.
 * Used to determine background / text colour (overdue = error, today = warning, future = neutral).
 */
internal enum class DueVisualState {
    /** Past due date. */
    Overdue,

    /** Due today. */
    Today,

    /** Future date. */
    Future,
}

/**
 * Result of [DateLabels.dueChip]. Contains the display text and the visual
 * state for the chip background / tint.
 */
internal data class DueChipModel(val text: String, val state: DueVisualState)

/**
 * Formats `createdAt` and `updatedAt` timestamps for display in the task detail footer.
 *
 * - createdAt: "Created Sep 8"
 * - updatedAt: "Updated 2m ago" (relative), or "Updated Sep 8" if >7 days old
 */
internal fun formatTimestampsRelative(
    createdAt: Instant,
    updatedAt: Instant,
    now: Instant,
): TimestampsModel {
    val createdStr = formatCreatedDate(createdAt)
    val updatedStr = formatUpdatedRelative(updatedAt, now)
    return TimestampsModel(created = createdStr, updated = updatedStr)
}

internal data class TimestampsModel(val created: String, val updated: String)

private fun formatCreatedDate(instant: Instant): String {
    val local = instant.toLocalDateTime(kotlinx.datetime.TimeZone.currentSystemDefault())
    return "Created ${monthAbbreviation(local.month)} ${local.day}"
}

private fun formatUpdatedRelative(
    instant: Instant,
    now: Instant,
): String {
    val diffMs = now.toEpochMilliseconds() - instant.toEpochMilliseconds()
    val diffMinutes = diffMs / 60_000
    val diffHours = diffMinutes / 60
    val diffDays = diffHours / 24

    return when {
        diffMinutes < 1 -> {
            "Updated just now"
        }

        diffMinutes < 60 -> {
            "Updated ${diffMinutes}m ago"
        }

        diffHours < 24 -> {
            "Updated ${diffHours}h ago"
        }

        diffDays <= 7 -> {
            "Updated ${diffDays}d ago"
        }

        else -> {
            val local = instant.toLocalDateTime(kotlinx.datetime.TimeZone.currentSystemDefault())
            "Updated ${monthAbbreviation(local.month)} ${local.day}"
        }
    }
}
