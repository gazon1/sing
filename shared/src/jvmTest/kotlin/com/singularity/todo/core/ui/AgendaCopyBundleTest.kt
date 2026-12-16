package com.singularity.todo.core.ui

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The saved-agenda editor says what it offers in the bundle's words.
 *
 * The editor offers a list of section types and describes the rule each
 * section holds. Both used to be English sentences the domain held — a
 * Russian editor listed its section types in English and described the rules
 * it had in English. The words are the bundle's now: the domain says what a
 * template *is*, the bundle says what it is called.
 *
 * The test is a claim about the **bundle** — the composable can only be as
 * translated as the resources behind it — so it reads the bundle the way the
 * production code reads it. The Compose UI tests that prove the editor renders
 * these words live in the desktop module.
 */
@Tag("fast")
class AgendaCopyBundleTest {
    @Test
    fun theSectionTypesAreNamedInBothLanguages() {
        assertCopy(
            "saved_agenda_template_active_tasks" to "Active tasks",
            "saved_agenda_template_completed_tasks" to "Completed tasks",
            "saved_agenda_template_due_today" to "Due today",
            "saved_agenda_template_overdue" to "Overdue",
            "saved_agenda_template_no_date" to "No date",
            "saved_agenda_template_this_week" to "This week",
            "saved_agenda_template_next_week" to "Next week",
            "saved_agenda_template_in_progress" to "In progress",
            "saved_agenda_template_next_up" to "Next up",
            "saved_agenda_template_no_state" to "No state",
            "saved_agenda_template_blocked" to "Blocked",
            "saved_agenda_template_follow_ups" to "Follow-ups",
            "saved_agenda_template_by_tag" to "By tag",
            "saved_agenda_template_by_project" to "By project",
            "saved_agenda_template_by_priority" to "By priority",
            "saved_agenda_template_by_status" to "By status",
            "saved_agenda_by_text_pattern" to "By text pattern",
            "saved_agenda_by_date_range" to "By date range",
        )
    }

    @Test
    fun theSelectorDescriptionsAreInTheBundle() {
        assertCopy(
            "selector_bucket_overdue" to "Overdue tasks",
            "selector_bucket_today" to "Today",
            "selector_bucket_tomorrow" to "Tomorrow",
            "selector_bucket_this_week" to "This week",
            "selector_bucket_next_week" to "Next week",
            "selector_bucket_this_month" to "This month",
            "selector_bucket_next_month" to "Next month",
            "selector_bucket_yesterday" to "Yesterday",
            "selector_bucket_no_date" to "No date",
            "selector_bucket_future" to "Future tasks",
            "selector_status_active" to "Active",
            "selector_status_completed" to "Completed",
            "selector_status_all" to "All",
            "selector_priority_high" to "High",
            "selector_priority_medium" to "Medium",
            "selector_priority_low" to "Low",
            "selector_priority_none" to "None",
            "selector_priority_urgent" to "Urgent",
            "selector_pinned" to "Pinned",
            "selector_completed" to "Completed",
            "selector_overdue" to "Overdue",
            "selector_blocked" to "Blocked",
            "selector_state_open" to "No state",
            "selector_state_next_up" to "Next up",
            "selector_state_in_progress" to "In progress",
            "selector_follow_up" to "Follow-ups",
            "selector_stagnant" to "Stagnant",
            "selector_all_tasks" to "All tasks",
        )
    }

    /** The parts of a description that carry a value carry it as a slot, not as a word. */
    @Test
    fun theDynamicPartsOfADescriptionAreSlots() {
        assertEquals("Date range: %1\$s – %2\$s", bundleString("values", "selector_date_range"))
        assertEquals("Priority: %1\$s", bundleString("values", "selector_priority"))
        assertEquals("Priority not: %1\$s", bundleString("values", "selector_priority_not"))
        assertEquals("All tags: %1\$d", bundleString("values", "selector_all_tags"))
        assertEquals("Any tag: %1\$d", bundleString("values", "selector_any_tag"))
        assertEquals("Regex: %1\$s", bundleString("values", "selector_regexp"))
        assertEquals("Not: %1\$s", bundleString("values", "selector_not"))
        assertEquals("Work block: %1\$s–%2\$s", bundleString("values", "selector_work_block"))
    }

    /** The counts in a description are plural resources, so the bundle picks the form. */
    @Test
    fun theCountedDescriptionsArePlurals() {
        assertEquals("1 project", bundlePlural("values", "selector_projects_count", "one", 1))
        assertEquals("2 projects", bundlePlural("values", "selector_projects_count", "other", 2))
        assertEquals("1 проект", bundlePlural("values-ru", "selector_projects_count", "one", 1))
        assertEquals("2 проекта", bundlePlural("values-ru", "selector_projects_count", "few", 2))
        assertEquals("5 проектов", bundlePlural("values-ru", "selector_projects_count", "many", 5))

        assertEquals("All of (1 rule)", bundlePlural("values", "selector_all_of_rules", "one", 1))
        assertEquals("Any of (2 rules)", bundlePlural("values", "selector_any_of_rules", "other", 2))
        assertEquals("Все условия (1 правило)", bundlePlural("values-ru", "selector_all_of_rules", "one", 1))
        assertEquals("Любое из условий (5 правил)", bundlePlural("values-ru", "selector_any_of_rules", "many", 5))
    }

    /** One sentence says that an action cannot be taken back, and every screen says that one. */
    @Test
    fun theWarningIsOneSentenceInBothLanguages() {
        assertEquals("This action cannot be undone.", bundleString("values", "action_cannot_be_undone"))
        assertEquals("Это действие нельзя отменить.", bundleString("values-ru", "action_cannot_be_undone"))
    }

    /** The old per-screen copy of that sentence is gone: two keys would say one thing twice. */
    @Test
    fun thePerScreenCopyOfTheWarningIsGone() {
        assertEquals("", bundleString("values", "saved_agenda_action_cannot_be_undone"))
        assertEquals("", bundleString("values-ru", "saved_agenda_action_cannot_be_undone"))
    }

    /** Every key is in the English bundle with the wording it has, and in the Russian one too. */
    private fun assertCopy(vararg copy: Pair<String, String>) {
        copy.forEach { (key, english) ->
            assertEquals(english, bundleString("values", key), "the English wording of " + key + " changed")
            val russian = bundleString("values-ru", key)
            assertTrue(russian.isNotEmpty(), key + " has no Russian text")
        }
    }
}
