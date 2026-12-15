package com.singularity.todo.feature.statistics

import com.singularity.todo.core.ui.assertLocalizedPlural
import com.singularity.todo.core.ui.assertLocalizedString
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * The statistics dashboard's labels are translated strings, and not literals.
 *
 * The tabs, the counts and the states each query can be in come from
 * `Res.string`. The names of tasks, projects and saved views are the user's
 * data and stay out of the bundle; the counts themselves are numbers the
 * dashboard measures, not copy.
 *
 * @see com.singularity.todo.core.ui.assertLocalizedString
 */
@Tag("fast")
class StatisticsStringsResourceTest {
    @Test
    fun `every statistics label is defined, and translated for russian`() {
        LABELS.forEach { (key, english) -> assertLocalizedString(key, english) }
    }

    @Test
    fun `the counted labels are plurals in both locales`() {
        assertLocalizedPlural(
            key = "statistics_last_days",
            english =
                mapOf(
                    "one" to "Last %1\$d day",
                    "other" to "Last %1\$d days",
                ),
            russian =
                mapOf(
                    "one" to "Последний %1\$d день",
                    "few" to "Последние %1\$d дня",
                    "many" to "Последние %1\$d дней",
                    "other" to "Последние %1\$d дней",
                ),
        )
        assertLocalizedPlural(
            key = "statistics_range_days",
            english =
                mapOf(
                    "one" to "%1\$d day",
                    "other" to "%1\$d days",
                ),
            russian =
                mapOf(
                    "one" to "%1\$d день",
                    "few" to "%1\$d дня",
                    "many" to "%1\$d дней",
                    "other" to "%1\$d дней",
                ),
        )
        assertLocalizedPlural(
            key = "statistics_days_count",
            english =
                mapOf(
                    "one" to "%1\$d day",
                    "other" to "%1\$d days",
                ),
            russian =
                mapOf(
                    "one" to "%1\$d день",
                    "few" to "%1\$d дня",
                    "many" to "%1\$d дней",
                    "other" to "%1\$d дней",
                ),
        )
        assertLocalizedPlural(
            key = "statistics_items_not_shown",
            english =
                mapOf(
                    "one" to "%1\$d item is not shown right now",
                    "other" to "%1\$d items are not shown right now",
                ),
            russian =
                mapOf(
                    "one" to "%1\$d элемент сейчас не показан",
                    "few" to "%1\$d элемента сейчас не показаны",
                    "many" to "%1\$d элементов сейчас не показаны",
                    "other" to "%1\$d элемента сейчас не показаны",
                ),
        )
    }

    private companion object {
        /** The labels the dashboard wears, and their English text. */
        val LABELS: List<Pair<String, String>> =
            listOf(
                "statistics_title" to "Statistics",
                "agenda_saved_views" to "Saved views",
                "statistics_tab_tasks" to "Tasks",
                "statistics_tab_time" to "Time",
                "statistics_tab_health" to "Health",
                "statistics_loading" to "Loading…",
                "statistics_completed" to "Completed",
                "overdue_label" to "Overdue",
                "statistics_avg_per_day" to "Avg/Day",
                "statistics_nothing_recorded" to "Nothing recorded yet",
                "statistics_by_project" to "By project",
                "statistics_more_projects" to "+%1\$d more",
                "statistics_no_time_entries" to "No time entries in the last %1\$d days",
                "statistics_task_health_unavailable" to "Task health unavailable",
                "statistics_open_tasks" to "Open tasks",
                "statistics_bucket_blocked" to "Blocked",
                "statistics_bucket_stagnant" to "Not touched in a while",
                "statistics_bucket_fine" to "On track",
                "statistics_bucket_overdue_hint" to "Past the due date and still open",
                "statistics_bucket_blocked_hint" to "Waiting on something that is not finished",
                "statistics_bucket_stagnant_hint" to "Undated, and idle past your staleness threshold",
                "statistics_bucket_fine_hint" to "No overdue, blocked or stagnation condition",
                "statistics_median_untouched" to "Median time untouched: %1\$s",
                "statistics_under_a_day" to "under a day",
                "statistics_completion_rate" to "Completion rate: %1\$s",
                "statistics_completion_rate_empty" to "Completion rate: nothing created yet",
                "statistics_attention_unavailable" to "The attention list is unavailable",
                "statistics_nothing_needs_attention" to "Nothing needs attention right now",
                "statistics_needs_attention" to "Needs attention",
                "statistics_set_aside" to "Set aside for now",
                "statistics_and_more" to "and %1\$d more",
            )
    }
}
