package com.singularity.todo.core.ui

import com.singularity.todo.core.ui.components.DateLabels
import java.io.File
import kotlin.test.assertTrue

/**
 * The text a Compose resource bundle gives a key, in one language.
 *
 * A test that says "this label is translated" is a claim about the **bundle**:
 * the composable can only be as translated as the resources behind it, and the
 * bundle is a file the build feeds into the resource cache. Reading it says the
 * same thing without touching the process locale — setting the default locale
 * would be a global, order-dependent change to every test in the module.
 *
 * One owner for that read: two tests that each parse the XML separately are two
 * parsers that drift apart.
 *
 * @param language The bundle directory under `composeResources` — `values`,
 *   `values-ru`, and so on.
 * @param key The resource key, e.g. `agenda_save_current`.
 * @param trim whether surrounding whitespace is dropped. A separator such as the
 *   recurrence weekday joiner is a value whose trailing space is the point, so a
 *   test that owns that value asks for it untrimmed.
 *
 * The XML entities are decoded, because the value a device reads is the decoded
 * one: `&quot;` is a quote, not five characters. The order matters — `&amp;` is
 * decoded last, or it would decode the ampersands the other entities are
 * written with.
 */
fun bundleString(
    language: String,
    key: String,
    trim: Boolean = true,
): String {
    val bundle = File(repositoryRoot(), "shared/src/commonMain/composeResources/$language/strings.xml")
    assertTrue(bundle.isFile, "expected the resource bundle at ${bundle.path}")
    val value =
        Regex("""<string\s+name="$key"\s*>(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
            .find(bundle.readText())
            ?.groupValues
            ?.get(1)
            .orEmpty()
    val decoded = decodeEntities(value)
    return if (trim) decoded.trim() else decoded
}

/** The five XML entities, decoded the way a parser decodes them. */
private fun decodeEntities(value: String): String =
    value
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&amp;", "&")

/**
 * The text a Compose resource bundle gives a plural key, in one language.
 *
 * The forms of a plural key live in a `<plurals>` block, one `<item>` per
 * quantity the language has, so a test that wants the form a count of three
 * takes has to say which form it takes.
 *
 * @param language The bundle directory under `composeResources` — `values`,
 *   `values-ru`, and so on.
 * @param key The resource key, e.g. `recurrence_every_days`.
 * @param quantity The plural form: `one`, `few`, `many`, `other`.
 * @param count The number the form is written for; it fills the `%1$d` slot,
 *   so the result reads as the sentence a device would show.
 */
fun bundlePlural(
    language: String,
    key: String,
    quantity: String,
    count: Int,
): String {
    val bundle = File(repositoryRoot(), "shared/src/commonMain/composeResources/$language/strings.xml")
    assertTrue(bundle.isFile, "expected the resource bundle at ${bundle.path}")
    val forms =
        Regex("""<plurals\s+name="$key"\s*>(.*?)</plurals>""", RegexOption.DOT_MATCHES_ALL)
            .find(bundle.readText())
            ?.groupValues
            ?.get(1)
            .orEmpty()
    return Regex("""<item\s+quantity="$quantity"\s*>(.*?)</item>""", RegexOption.DOT_MATCHES_ALL)
        .find(forms)
        ?.groupValues
        ?.get(1)
        ?.trim()
        ?.replace("%1\$d", count.toString())
        .orEmpty()
}

/**
 * The entries of a Compose resource bundle's string array, in one language.
 *
 * The month and weekday names are arrays rather than separate keys because
 * their order is part of what they mean: the formatter reads them by position,
 * so a bundle that lists them in another order is a bundle that means another
 * thing. Reading the array keeps the order in the test's hands.
 *
 * @param language The bundle directory under `composeResources` — `values`,
 *   `values-ru`, and so on.
 * @param key The resource key, e.g. `month_short`.
 */
fun bundleArray(
    language: String,
    key: String,
): List<String> {
    val bundle = File(repositoryRoot(), "shared/src/commonMain/composeResources/$language/strings.xml")
    assertTrue(bundle.isFile, "expected the resource bundle at ${bundle.path}")
    val array =
        Regex("""<string-array\s+name="$key"\s*>(.*?)</string-array>""", RegexOption.DOT_MATCHES_ALL)
            .find(bundle.readText())
            ?.groupValues
            ?.get(1)
            .orEmpty()
    return Regex("""<item\s*>(.*?)</item>""", RegexOption.DOT_MATCHES_ALL)
        .findAll(array)
        .map { it.groupValues[1].trim() }
        .toList()
}

/**
 * The date labels a bundle holds, in one language.
 *
 * The production labels are read from the bundle by a composable, so a test
 * that wants to know what a Russian device reads has to read the bundle the
 * way the production code reads it — through the same names, in the same
 * order, with the same patterns. This is that read, without a composition.
 *
 * @param language The bundle directory under `composeResources` — `values`,
 *   `values-ru`, and so on.
 */
fun bundleDateLabels(language: String): DateLabels =
    DateLabels(
        shortMonths = bundleArray(language, "month_short"),
        fullMonths = bundleArray(language, "month_full"),
        shortWeekdays = bundleArray(language, "weekday_short"),
        today = bundleString(language, "date_today"),
        tomorrow = bundleString(language, "date_tomorrow"),
        yesterday = bundleString(language, "date_yesterday"),
        dueDatePattern = bundleString(language, "date_pattern_due"),
        dueDateTimePattern = bundleString(language, "date_pattern_due_time"),
        shortDatePattern = bundleString(language, "date_pattern_short"),
        shortDateYearPattern = bundleString(language, "date_pattern_short_year"),
        monthYearPattern = bundleString(language, "date_pattern_month_year"),
        chipTimePattern = bundleString(language, "date_pattern_chip_time"),
        // Untrimmed: the space after the comma is the point of the separator,
        // the same way the recurrence separator keeps its trailing space.
        listSeparator = bundleString(language, "date_list_separator", trim = false),
    )

/**
 * The checkout root, found by walking up from the working directory.
 *
 * The JVM does not start at a fixed depth — Gradle starts it in the module's own
 * directory — so the marker is a file only the root has.
 */
fun repositoryRoot(): File =
    generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
        .firstOrNull { File(it, "settings.gradle.kts").isFile }
        ?: error("could not find the repository root from ${System.getProperty("user.dir")}")
