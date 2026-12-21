package com.singularity.todo.core.ui

import kotlinx.coroutines.test.runTest
import org.jetbrains.compose.resources.getPluralString
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.parallel.Isolated
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.project_see_all_tasks
import singularity_todo.shared.generated.resources.project_sub_projects_count
import singularity_todo.shared.generated.resources.project_tag_groups_count
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The project-detail counts are plural resources, not a branch on `count == 1`.
 *
 * The chip that says how many sub-projects a project has was one hardcoded
 * English sentence with a number in it, so a Russian user read a Russian
 * project in English. The rule that decides which of the Russian forms a count
 * takes is the bundle's — the app must not re-implement it in Kotlin.
 *
 * The locale is set per test rather than read from the machine, so the
 * assertions say what each language writes rather than what the box that runs
 * them happens to be set to.
 *
 * ## Why the class is isolated
 *
 * `Locale.setDefault` is global state, and the suite runs classes concurrently —
 * a test that changes the default locale without saying so would race every
 * other test in the JVM.
 */
@Tag("fast")
@Isolated
class ProjectCountsPluralTest {
    @Test
    fun englishCountsOneSubProjectAlone() =
        withLocale("en") {
            assertEquals("1 sub-project", subProjects(1))
        }

    @Test
    fun englishCountsSeveralSubProjectsTogether() =
        withLocale("en") {
            assertEquals("0 sub-projects", subProjects(0))
            assertEquals("2 sub-projects", subProjects(2))
            assertEquals("21 sub-projects", subProjects(21))
        }

    @Test
    fun englishCountsOneTagGroupAlone() =
        withLocale("en") {
            assertEquals("1 tag group", tagGroups(1))
            assertEquals("2 tag groups", tagGroups(2))
        }

    /** Russian has four forms, and the boundaries between them are the ones a hand-written rule gets wrong. */
    @Test
    fun russianCountsSubProjectsByItsOwnRules() =
        withLocale("ru") {
            assertEquals("1 подпроект", subProjects(1))
            assertEquals("2 подпроекта", subProjects(2))
            assertEquals("4 подпроекта", subProjects(4))
            assertEquals("5 подпроектов", subProjects(5))
            assertEquals("11 подпроектов", subProjects(11))
            assertEquals("21 подпроект", subProjects(21))
            assertEquals("0 подпроектов", subProjects(0))
        }

    @Test
    fun russianCountsTagGroupsByItsOwnRules() =
        withLocale("ru") {
            assertEquals("1 группа тегов", tagGroups(1))
            assertEquals("2 группы тегов", tagGroups(2))
            assertEquals("5 групп тегов", tagGroups(5))
            assertEquals("21 группа тегов", tagGroups(21))
        }

    /** The count the chip shows is the count it was given. */
    @Test
    fun theCountIsSaidAsItIsCounted() =
        withLocale("en") {
            (0..25).forEach { count ->
                assertTrue(
                    subProjects(count).startsWith(count.toString()),
                    "count " + count + " was said as " + subProjects(count),
                )
                assertTrue(
                    tagGroups(count).startsWith(count.toString()),
                    "count " + count + " was said as " + tagGroups(count),
                )
            }
        }

    /** The link to every task says its count in the bundle's plural too. */
    @Test
    fun theSeeAllLinkCountsInEnglishAndRussian() {
        withLocale("en") {
            assertEquals("See all 1 task", seeAll(1))
            assertEquals("See all 7 tasks", seeAll(7))
        }
        withLocale("ru") {
            assertEquals("Показать 1 задачу", seeAll(1))
            assertEquals("Показать 2 задачи", seeAll(2))
            assertEquals("Показать 5 задач", seeAll(5))
        }
    }

    /** The bundle holds the forms the resource reader picks between. */
    @Test
    fun theBundleHoldsEveryRussianForm() {
        assertEquals("1 подпроект", bundlePlural("values-ru", "project_sub_projects_count", "one", 1))
        assertEquals("2 подпроекта", bundlePlural("values-ru", "project_sub_projects_count", "few", 2))
        assertEquals("5 подпроектов", bundlePlural("values-ru", "project_sub_projects_count", "many", 5))
        assertEquals("1 sub-project", bundlePlural("values", "project_sub_projects_count", "one", 1))
        assertEquals("2 sub-projects", bundlePlural("values", "project_sub_projects_count", "other", 2))

        assertEquals("1 группа тегов", bundlePlural("values-ru", "project_tag_groups_count", "one", 1))
        assertEquals("2 группы тегов", bundlePlural("values-ru", "project_tag_groups_count", "few", 2))
        assertEquals("5 групп тегов", bundlePlural("values-ru", "project_tag_groups_count", "many", 5))
        assertEquals("1 tag group", bundlePlural("values", "project_tag_groups_count", "one", 1))
        assertEquals("2 tag groups", bundlePlural("values", "project_tag_groups_count", "other", 2))
    }

    /** The sub-project count as the plural resource writes it. */
    private suspend fun subProjects(count: Int): String =
        getPluralString(Res.plurals.project_sub_projects_count, count, count)

    /** The tag-group count as the plural resource writes it. */
    private suspend fun tagGroups(count: Int): String =
        getPluralString(Res.plurals.project_tag_groups_count, count, count)

    /** The count of the link to every task, as the plural resource writes it. */
    private suspend fun seeAll(count: Int): String = getPluralString(Res.plurals.project_see_all_tasks, count, count)

    /** Runs [block] with [language] as the device locale, and puts the old one back. */
    private fun withLocale(
        language: String,
        block: suspend () -> Unit,
    ) {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag(language))
            runTest { block() }
        } finally {
            Locale.setDefault(previous)
        }
    }
}
