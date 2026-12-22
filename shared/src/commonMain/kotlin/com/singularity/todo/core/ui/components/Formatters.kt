package com.singularity.todo.core.ui.components

/*
 * Pure-Kotlin presentation helpers used by [core/ui/components]. No Compose
 * runtime — safe to unit-test directly from `commonTest` without Robolectric.
 *
 * Feature-specific formatters (e.g. `formatAiResult` in `feature/tasks`) live
 * next to their domain types to avoid core → feature back-references.
 */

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
