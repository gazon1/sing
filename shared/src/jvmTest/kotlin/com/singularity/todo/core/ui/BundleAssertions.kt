package com.singularity.todo.core.ui

import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Asserts that a key is a translated string, and not a literal in the code.
 *
 * The claim "this label is translated" is a claim about the **bundle**: the
 * composable can only be as translated as the resources behind it. Reading the
 * two files the build feeds into the resource cache says the same thing
 * without touching the process locale, and it fails on exactly the mistakes
 * worth catching — a key missing from a bundle, or carrying the English word.
 *
 * @param key The resource key, e.g. `annotation_new`.
 * @param english The English wording this test owns.
 */
fun assertLocalizedString(
    key: String,
    english: String,
) {
    val default = bundleString("values", key)
    assertTrue(
        default.isNotEmpty(),
        "values/strings.xml must define the `$key` label",
    )
    assertEquals(
        english,
        default,
        "the default bundle's `$key` label changed; this test owns the English wording",
    )

    val russian = bundleString("values-ru", key)
    assertTrue(russian.isNotEmpty(), "values-ru/strings.xml must translate the `$key` label")
    assertNotEquals(
        english,
        russian,
        "the Russian bundle carries the English `$key` label, so a Russian device reads English",
    )
    assertTrue(
        russian.any { it in 'а'..'я' || it == 'ё' || it == 'Ё' },
        "the Russian `$key` label '$russian' has no Cyrillic in it",
    )
}

/**
 * Asserts that a plural key has the forms the two locales count with.
 *
 * A count is not a number with a suffix: English has two forms and Russian has
 * three, so a bundle that carries only the English pair makes a Russian reader
 * count "2 дня" as "2 дней". Each form is read from the bundle it belongs
 * to, so a form that is missing is a form that is missing.
 *
 * @param key The resource key, e.g. `statistics_range_days`.
 * @param english The English forms, by plural quantity.
 * @param russian The Russian forms, by plural quantity.
 * @param count The count the forms are written for; it fills the `%1$d` slot.
 */
fun assertLocalizedPlural(
    key: String,
    english: Map<String, String>,
    russian: Map<String, String>,
    count: Int = 1,
) {
    english.forEach { (quantity, text) ->
        assertEquals(
            text.replace("%1\$d", count.toString()),
            bundlePlural("values", key, quantity, count),
            "the default bundle's `$key` '$quantity' form changed; this test owns the English wording",
        )
    }
    russian.forEach { (quantity, text) ->
        val translated = bundlePlural("values-ru", key, quantity, count)
        assertTrue(
            translated.isNotEmpty(),
            "values-ru/strings.xml must translate the `$key` '$quantity' form",
        )
        assertEquals(
            text.replace("%1\$d", count.toString()),
            translated,
            "the Russian bundle's `$key` '$quantity' form changed; this test owns the wording",
        )
        assertTrue(
            translated.any { it in 'а'..'я' || it == 'ё' || it == 'Ё' },
            "the Russian `$key` '$quantity' form '$translated' has no Cyrillic in it",
        )
    }
}

/**
 * Asserts that a plural key is written for the counts a reader counts with.
 *
 * A bundle that carries the four Russian forms is not yet a bundle that counts:
 * a form that is never chosen is a form nobody reads, and a form chosen for the
 * wrong count is the sentence "Аннотации (1)" a Russian reader sees. This walks
 * the counts — 0, 1, 2, 5, 21 — resolves the form each language takes for that
 * count, and asserts the bundle's own form for it.
 *
 * @param key The resource key, e.g. `annotations_title`.
 * @param english The English forms, by plural quantity.
 * @param russian The Russian forms, by plural quantity.
 * @param counts The counts to walk.
 */
fun assertLocalizedPluralCounts(
    key: String,
    english: Map<String, String>,
    russian: Map<String, String>,
    counts: List<Int>,
) {
    counts.forEach { count ->
        val englishQuantity = quantityFor("values", count)
        assertEquals(
            english.getValue(englishQuantity).replace("%1\$d", count.toString()),
            bundlePlural("values", key, englishQuantity, count),
            "the default bundle's `$key` form for $count changed; this test owns the English wording",
        )

        val russianQuantity = quantityFor("values-ru", count)
        assertEquals(
            russian.getValue(russianQuantity).replace("%1\$d", count.toString()),
            bundlePlural("values-ru", key, russianQuantity, count),
            "the Russian bundle's `$key` form for $count changed; this test owns the wording",
        )
    }
}

/**
 * The plural form a language takes for a count.
 *
 * The rules are the CLDR ones the platform counts with: English has two forms
 * and Russian has three, chosen by the last digit and the last two digits.
 */
private fun quantityFor(
    language: String,
    count: Int,
): String =
    if (language == "values-ru") {
        when {
            count % 10 == 1 && count % 100 != 11 -> "one"
            count % 10 in 2..4 && count % 100 !in 12..14 -> "few"
            count % 10 == 0 || count % 10 in 5..9 || count % 100 in 11..14 -> "many"
            else -> "other"
        }
    } else {
        if (count == 1) "one" else "other"
    }
