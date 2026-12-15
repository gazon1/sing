package com.singularity.todo.feature.agenda.presentation.copy

import androidx.compose.runtime.Composable
import com.singularity.todo.core.format.formatPadded
import com.singularity.todo.feature.agenda.domain.model.RelativeBucket
import com.singularity.todo.feature.agenda.domain.model.Selector
import com.singularity.todo.feature.agenda.domain.selector.SelectorSemantic
import com.singularity.todo.feature.agenda.domain.selector.SelectorTemplateKind
import com.singularity.todo.feature.agenda.domain.selector.semantic
import com.singularity.todo.feature.tasks.domain.model.TaskPriority
import com.singularity.todo.feature.tasks.domain.model.TaskStatus
import com.singularity.todo.feature.tasks.domain.model.TaskWorkflowState
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.saved_agenda_by_date_range
import singularity_todo.shared.generated.resources.saved_agenda_by_text_pattern
import singularity_todo.shared.generated.resources.saved_agenda_template_active_tasks
import singularity_todo.shared.generated.resources.saved_agenda_template_blocked
import singularity_todo.shared.generated.resources.saved_agenda_template_by_priority
import singularity_todo.shared.generated.resources.saved_agenda_template_by_project
import singularity_todo.shared.generated.resources.saved_agenda_template_by_status
import singularity_todo.shared.generated.resources.saved_agenda_template_by_tag
import singularity_todo.shared.generated.resources.saved_agenda_template_completed_tasks
import singularity_todo.shared.generated.resources.saved_agenda_template_due_today
import singularity_todo.shared.generated.resources.saved_agenda_template_follow_ups
import singularity_todo.shared.generated.resources.saved_agenda_template_in_progress
import singularity_todo.shared.generated.resources.saved_agenda_template_next_up
import singularity_todo.shared.generated.resources.saved_agenda_template_next_week
import singularity_todo.shared.generated.resources.saved_agenda_template_no_date
import singularity_todo.shared.generated.resources.saved_agenda_template_no_state
import singularity_todo.shared.generated.resources.saved_agenda_template_overdue
import singularity_todo.shared.generated.resources.saved_agenda_template_this_week
import singularity_todo.shared.generated.resources.selector_all_of_rules
import singularity_todo.shared.generated.resources.selector_all_tags
import singularity_todo.shared.generated.resources.selector_all_tasks
import singularity_todo.shared.generated.resources.selector_any_of_rules
import singularity_todo.shared.generated.resources.selector_any_tag
import singularity_todo.shared.generated.resources.selector_blocked
import singularity_todo.shared.generated.resources.selector_bucket_future
import singularity_todo.shared.generated.resources.selector_bucket_next_month
import singularity_todo.shared.generated.resources.selector_bucket_next_week
import singularity_todo.shared.generated.resources.selector_bucket_no_date
import singularity_todo.shared.generated.resources.selector_bucket_overdue
import singularity_todo.shared.generated.resources.selector_bucket_this_month
import singularity_todo.shared.generated.resources.selector_bucket_this_week
import singularity_todo.shared.generated.resources.selector_bucket_today
import singularity_todo.shared.generated.resources.selector_bucket_tomorrow
import singularity_todo.shared.generated.resources.selector_bucket_yesterday
import singularity_todo.shared.generated.resources.selector_completed
import singularity_todo.shared.generated.resources.selector_date_range
import singularity_todo.shared.generated.resources.selector_follow_up
import singularity_todo.shared.generated.resources.selector_no_project
import singularity_todo.shared.generated.resources.selector_not
import singularity_todo.shared.generated.resources.selector_overdue
import singularity_todo.shared.generated.resources.selector_pinned
import singularity_todo.shared.generated.resources.selector_priority
import singularity_todo.shared.generated.resources.selector_priority_high
import singularity_todo.shared.generated.resources.selector_priority_low
import singularity_todo.shared.generated.resources.selector_priority_medium
import singularity_todo.shared.generated.resources.selector_priority_none
import singularity_todo.shared.generated.resources.selector_priority_not
import singularity_todo.shared.generated.resources.selector_priority_urgent
import singularity_todo.shared.generated.resources.selector_project
import singularity_todo.shared.generated.resources.selector_projects_count
import singularity_todo.shared.generated.resources.selector_regexp
import singularity_todo.shared.generated.resources.selector_stagnant
import singularity_todo.shared.generated.resources.selector_state_in_progress
import singularity_todo.shared.generated.resources.selector_state_next_up
import singularity_todo.shared.generated.resources.selector_state_open
import singularity_todo.shared.generated.resources.selector_status_active
import singularity_todo.shared.generated.resources.selector_status_all
import singularity_todo.shared.generated.resources.selector_status_completed
import singularity_todo.shared.generated.resources.selector_work_block

/** Minutes in a day: the day has 1440 of them, numbered 0..1439. */
private const val MINUTES_IN_DAY = 24 * 60

/**
 * The name of a section type, in the language the app is in.
 *
 * The kind is the domain's; the word is the bundle's. Every kind has a word,
 * and the mapping is exhaustive over the enum — a kind added to the domain
 * without a word here would not compile, so a new section type cannot reach the
 * picker untranslated.
 *
 * @param kind What the section is.
 */
@Composable
fun selectorTemplateLabel(kind: SelectorTemplateKind): String =
    when (kind) {
        SelectorTemplateKind.ActiveTasks -> stringResource(Res.string.saved_agenda_template_active_tasks)
        SelectorTemplateKind.CompletedTasks -> stringResource(Res.string.saved_agenda_template_completed_tasks)
        SelectorTemplateKind.DueToday -> stringResource(Res.string.saved_agenda_template_due_today)
        SelectorTemplateKind.Overdue -> stringResource(Res.string.saved_agenda_template_overdue)
        SelectorTemplateKind.NoDate -> stringResource(Res.string.saved_agenda_template_no_date)
        SelectorTemplateKind.ThisWeek -> stringResource(Res.string.saved_agenda_template_this_week)
        SelectorTemplateKind.NextWeek -> stringResource(Res.string.saved_agenda_template_next_week)
        SelectorTemplateKind.InProgress -> stringResource(Res.string.saved_agenda_template_in_progress)
        SelectorTemplateKind.NextUp -> stringResource(Res.string.saved_agenda_template_next_up)
        SelectorTemplateKind.NoState -> stringResource(Res.string.saved_agenda_template_no_state)
        SelectorTemplateKind.Blocked -> stringResource(Res.string.saved_agenda_template_blocked)
        SelectorTemplateKind.FollowUps -> stringResource(Res.string.saved_agenda_template_follow_ups)
        SelectorTemplateKind.ByTag -> stringResource(Res.string.saved_agenda_template_by_tag)
        SelectorTemplateKind.ByProject -> stringResource(Res.string.saved_agenda_template_by_project)
        SelectorTemplateKind.ByPriority -> stringResource(Res.string.saved_agenda_template_by_priority)
        SelectorTemplateKind.ByStatus -> stringResource(Res.string.saved_agenda_template_by_status)
        SelectorTemplateKind.ByTextPattern -> stringResource(Res.string.saved_agenda_by_text_pattern)
        SelectorTemplateKind.ByDateRange -> stringResource(Res.string.saved_agenda_by_date_range)
    }

/**
 * What a selector means, in the language the app is in.
 *
 * The meaning comes from the domain ([semantic]); the words come from the
 * bundle. What is *in* the text — a count, a date, a status, a pattern the user
 * typed — stays a value: the user's own words are never translated.
 *
 * @param selector The rule to describe.
 */
@Composable
fun selectorDescription(selector: Selector): String = semanticDescription(selector.semantic)

/**
 * The localized words for a selector's meaning.
 *
 * Exhaustive over [SelectorSemantic], which is exhaustive over [Selector]: a
 * selector kind that had no words would not compile here.
 */
@Suppress("CyclomaticComplexMethod") // dispatch table over a sealed hierarchy; every variant has words
@Composable
private fun semanticDescription(semantic: SelectorSemantic): String =
    when (semantic) {
        is SelectorSemantic.DateBucket -> {
            bucketDescription(semantic.bucket)
        }

        is SelectorSemantic.DateRange -> {
            stringResource(Res.string.selector_date_range, semantic.from.toString(), semantic.to.toString())
        }

        is SelectorSemantic.Statuses -> {
            statusesDescription(semantic)
        }

        is SelectorSemantic.Priorities -> {
            prioritiesDescription(semantic)
        }

        is SelectorSemantic.Tags -> {
            if (semantic.matchAll) {
                stringResource(Res.string.selector_all_tags, semantic.count)
            } else {
                stringResource(Res.string.selector_any_tag, semantic.count)
            }
        }

        is SelectorSemantic.Projects -> {
            projectsDescription(semantic.count)
        }

        is SelectorSemantic.Pinned -> {
            stringResource(Res.string.selector_pinned)
        }

        is SelectorSemantic.Completed -> {
            stringResource(Res.string.selector_completed)
        }

        is SelectorSemantic.Overdue -> {
            stringResource(Res.string.selector_overdue)
        }

        is SelectorSemantic.Blocked -> {
            stringResource(Res.string.selector_blocked)
        }

        is SelectorSemantic.WorkflowState -> {
            workflowStateDescription(semantic.state)
        }

        is SelectorSemantic.FollowUp -> {
            stringResource(Res.string.selector_follow_up)
        }

        is SelectorSemantic.Stagnant -> {
            stringResource(Res.string.selector_stagnant)
        }

        is SelectorSemantic.Regexp -> {
            stringResource(Res.string.selector_regexp, semantic.query)
        }

        is SelectorSemantic.AllOf -> {
            pluralStringResource(
                Res.plurals.selector_all_of_rules,
                semantic.children.size,
                semantic.children.size,
            )
        }

        is SelectorSemantic.AnyOf -> {
            pluralStringResource(
                Res.plurals.selector_any_of_rules,
                semantic.children.size,
                semantic.children.size,
            )
        }

        is SelectorSemantic.Not -> {
            stringResource(Res.string.selector_not, semanticDescription(semantic.child))
        }

        is SelectorSemantic.Anything -> {
            stringResource(Res.string.selector_all_tasks)
        }

        is SelectorSemantic.TimeOfDay -> {
            workBlockDescription(semantic.minStartMinutes, semantic.maxEndMinutes)
        }
    }

/** The localized name of a date bucket. */
@Composable
private fun bucketDescription(bucket: RelativeBucket): String =
    when (bucket) {
        RelativeBucket.Overdue -> stringResource(Res.string.selector_bucket_overdue)
        RelativeBucket.Today -> stringResource(Res.string.selector_bucket_today)
        RelativeBucket.Tomorrow -> stringResource(Res.string.selector_bucket_tomorrow)
        RelativeBucket.ThisWeek -> stringResource(Res.string.selector_bucket_this_week)
        RelativeBucket.NextWeek -> stringResource(Res.string.selector_bucket_next_week)
        RelativeBucket.ThisMonth -> stringResource(Res.string.selector_bucket_this_month)
        RelativeBucket.NextMonth -> stringResource(Res.string.selector_bucket_next_month)
        RelativeBucket.Yesterday -> stringResource(Res.string.selector_bucket_yesterday)
        RelativeBucket.NoDate -> stringResource(Res.string.selector_bucket_no_date)
        RelativeBucket.Future -> stringResource(Res.string.selector_bucket_future)
    }

/** The localized names of the statuses a selector matches. */
@Composable
private fun statusesDescription(semantic: SelectorSemantic.Statuses): String {
    val names = semantic.statuses.map { selectorStatusLabel(it) }.sorted()
    return when (names.size) {
        1 -> names[0]

        2 if semantic.statuses.contains(TaskStatus.Active) &&
            semantic.statuses.contains(TaskStatus.Completed) -> stringResource(Res.string.selector_status_all)

        else -> names.joinToString(", ")
    }
}

/** The localized names of the priorities a selector matches. */
@Composable
private fun prioritiesDescription(semantic: SelectorSemantic.Priorities): String {
    val names = semantic.priorities.map { selectorPriorityLabel(it) }.sorted()
    val joined = names.joinToString(", ")
    return if (semantic.atMost) {
        stringResource(Res.string.selector_priority, joined)
    } else {
        stringResource(Res.string.selector_priority_not, joined)
    }
}

/** The localized name of a project count. */
@Composable
private fun projectsDescription(count: Int): String =
    when (count) {
        0 -> stringResource(Res.string.selector_no_project)
        1 -> stringResource(Res.string.selector_project)
        else -> pluralStringResource(Res.plurals.selector_projects_count, count, count)
    }

/** The localized name of a workflow state. */
@Composable
private fun workflowStateDescription(state: TaskWorkflowState): String =
    when (state) {
        TaskWorkflowState.Open -> stringResource(Res.string.selector_state_open)
        TaskWorkflowState.NextUp -> stringResource(Res.string.selector_state_next_up)
        TaskWorkflowState.InProgress -> stringResource(Res.string.selector_state_in_progress)
    }

/** The localized name of a work block. */
@Composable
private fun workBlockDescription(
    minStartMinutes: Int,
    maxEndMinutes: Int,
): String {
    val start = minStartMinutes.coerceIn(0, MINUTES_IN_DAY - 1)
    val end = maxEndMinutes.coerceIn(start, MINUTES_IN_DAY - 1)
    return stringResource(Res.string.selector_work_block, clockOf(start), clockOf(end))
}

/** The localized name of a task status. */
@Composable
fun selectorStatusLabel(status: TaskStatus): String =
    when (status) {
        TaskStatus.Active -> stringResource(Res.string.selector_status_active)
        TaskStatus.Completed -> stringResource(Res.string.selector_status_completed)
        TaskStatus.All -> stringResource(Res.string.selector_status_all)
    }

/** The localized name of a task priority. */
@Composable
fun selectorPriorityLabel(priority: TaskPriority): String =
    when (priority) {
        TaskPriority.High -> stringResource(Res.string.selector_priority_high)
        TaskPriority.Medium -> stringResource(Res.string.selector_priority_medium)
        TaskPriority.Low -> stringResource(Res.string.selector_priority_low)
        TaskPriority.None -> stringResource(Res.string.selector_priority_none)
        TaskPriority.Urgent -> stringResource(Res.string.selector_priority_urgent)
    }

/** A minute of the day as a clock: `540` → "09:00". */
private fun clockOf(minute: Int): String = "${formatPadded(minute / 60)}:${formatPadded(minute % 60)}"
