package com.singularity.todo.feature.agenda.domain.selector

import com.singularity.todo.core.format.formatPadded
import com.singularity.todo.feature.agenda.domain.model.RelativeBucket
import com.singularity.todo.feature.agenda.domain.model.Selector
import com.singularity.todo.feature.tasks.domain.model.TaskPriority
import com.singularity.todo.feature.tasks.domain.model.TaskStatus
import com.singularity.todo.feature.tasks.domain.model.TaskWorkflowState

/** Minutes in a day: the day has 1440 of them, numbered 0..1439. */
private const val MINUTES_IN_DAY = 24 * 60

/**
 * The English description of a [Selector] — the name a saved section carries.
 *
 * A section's name is *saved data*: it is written into the stored view and read
 * back by every screen that renders that view, in whatever language the device
 * is in. So the name cannot be a localized string — a saved view would carry
 * the language it was written in, and switching the device's language would
 * leave half the view in the old one. It also cannot be a resource id: the
 * stored form has to stay readable by every version of the app that opens it.
 *
 * So this is the English rendering of the selector's meaning, and it is the
 * name a newly added section gets. What the user *reads* is the localized
 * rendering in the presentation layer, which reads the same
 * [SelectorSemantic] this reads.
 *
 * The semantics are not decided twice: [Selector.semantic] is the one
 * algorithm that reads a rule, and this file and the presentation layer are two
 * renderings of what it returns.
 *
 * @see SelectorSemantic
 * @see com.singularity.todo.feature.agenda.presentation.copy.selectorDescription
 */
val Selector.typeDescription: String
    get() = englishDescription(semantic)

/**
 * The English words for a selector's meaning.
 *
 * The dispatch is exhaustive over [SelectorSemantic] on purpose: a variant
 * without words cannot compile here. The nested whens live in their own
 * functions so this one stays readable.
 *
 * @see Selector.typeDescription
 */
@Suppress("CyclomaticComplexMethod") // dispatch table over a sealed hierarchy; every variant has words
private fun englishDescription(semantic: SelectorSemantic): String =
    when (semantic) {
        is SelectorSemantic.DateBucket -> {
            englishBucket(semantic.bucket)
        }

        is SelectorSemantic.DateRange -> {
            "Date range: ${semantic.from} – ${semantic.to}"
        }

        is SelectorSemantic.Statuses -> {
            englishStatuses(semantic)
        }

        is SelectorSemantic.Priorities -> {
            englishPriorities(semantic)
        }

        is SelectorSemantic.Tags -> {
            if (semantic.matchAll) "All tags: ${semantic.count}" else "Any tag: ${semantic.count}"
        }

        is SelectorSemantic.Projects -> {
            englishProjects(semantic.count)
        }

        is SelectorSemantic.Pinned -> {
            "Pinned"
        }

        is SelectorSemantic.Completed -> {
            "Completed"
        }

        is SelectorSemantic.Overdue -> {
            "Overdue"
        }

        is SelectorSemantic.Blocked -> {
            "Blocked"
        }

        is SelectorSemantic.WorkflowState -> {
            englishWorkflowState(semantic.state)
        }

        is SelectorSemantic.FollowUp -> {
            "Follow-ups"
        }

        is SelectorSemantic.Stagnant -> {
            "Stagnant"
        }

        is SelectorSemantic.Regexp -> {
            "Regex: ${semantic.query}"
        }

        is SelectorSemantic.AllOf -> {
            "All of (${semantic.children.size} rules)"
        }

        is SelectorSemantic.AnyOf -> {
            "Any of (${semantic.children.size} rules)"
        }

        is SelectorSemantic.Not -> {
            "Not: ${englishDescription(semantic.child)}"
        }

        is SelectorSemantic.Anything -> {
            "All tasks"
        }

        is SelectorSemantic.TimeOfDay -> {
            workBlockLabel(semantic.minStartMinutes, semantic.maxEndMinutes)
        }
    }

/** The English name of a date bucket. */
private fun englishBucket(bucket: RelativeBucket): String =
    when (bucket) {
        RelativeBucket.Overdue -> "Overdue tasks"
        RelativeBucket.Today -> "Today"
        RelativeBucket.Tomorrow -> "Tomorrow"
        RelativeBucket.ThisWeek -> "This week"
        RelativeBucket.NextWeek -> "Next week"
        RelativeBucket.ThisMonth -> "This month"
        RelativeBucket.NextMonth -> "Next month"
        RelativeBucket.Yesterday -> "Yesterday"
        RelativeBucket.NoDate -> "No date"
        RelativeBucket.Future -> "Future tasks"
    }

/** The English names of the statuses a selector matches. */
private fun englishStatuses(semantic: SelectorSemantic.Statuses): String {
    val names = semantic.statuses.map { it.statusName }.sorted()
    return when (names.size) {
        1 -> names[0]

        2 if semantic.statuses.contains(TaskStatus.Active) &&
            semantic.statuses.contains(TaskStatus.Completed) -> "All"

        else -> names.joinToString(", ")
    }
}

/** The English names of the priorities a selector matches. */
private fun englishPriorities(semantic: SelectorSemantic.Priorities): String {
    val prefix = if (semantic.atMost) "Priority: " else "Priority not: "
    val names = semantic.priorities.map { it.priorityName }.sorted()
    return prefix + names.joinToString(", ")
}

/** The English name of a project count. */
private fun englishProjects(count: Int): String =
    when (count) {
        0 -> "No project"
        1 -> "Project"
        else -> "$count projects"
    }

/** The English name of a workflow state. */
private fun englishWorkflowState(state: TaskWorkflowState): String =
    when (state) {
        TaskWorkflowState.Open -> "No state"
        TaskWorkflowState.NextUp -> "Next up"
        TaskWorkflowState.InProgress -> "In progress"
    }

/**
 * A work block as a clock range: "09:00–12:59".
 *
 * The bounds are minutes of the day, and a day has 1440 of them, numbered
 * 0..1439. The agenda preset derives each bound from the user's own
 * work-schedule minutes by moving it one minute, so a lunch break at midnight
 * makes a bound −1 and a lunch break that ends at 23:59 makes a bound 1440.
 * Neither is a minute of the day: −1 is the minute before the first one, and
 * 1440 is the midnight after the last one — "24:00" is not a clock. Both are
 * pulled into the day, and an end that would fall before its start is lifted
 * to it, so the range never reads backwards.
 */
private fun workBlockLabel(
    minStartMinutes: Int,
    maxEndMinutes: Int,
): String {
    val start = minStartMinutes.coerceIn(0, MINUTES_IN_DAY - 1)
    val end = maxEndMinutes.coerceIn(start, MINUTES_IN_DAY - 1)
    return "Work block: ${clockOf(start)}–${clockOf(end)}"
}

/** A minute of the day as a clock: `540` → "09:00". */
private fun clockOf(minute: Int): String = "${formatPadded(minute / 60)}:${formatPadded(minute % 60)}"

/** Name for [TaskStatus] display. */
private val TaskStatus.statusName: String
    get() =
        when (this) {
            TaskStatus.Active -> "Active"
            TaskStatus.Completed -> "Completed"
            TaskStatus.All -> "All"
        }

/** Name for [TaskPriority] display. */
private val TaskPriority.priorityName: String
    get() =
        when (this) {
            TaskPriority.High -> "High"
            TaskPriority.Medium -> "Medium"
            TaskPriority.Low -> "Low"
            TaskPriority.None -> "None"
            TaskPriority.Urgent -> "Urgent"
        }
