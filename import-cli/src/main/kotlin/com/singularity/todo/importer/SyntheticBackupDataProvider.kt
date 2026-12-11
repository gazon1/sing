package com.singularity.todo.importer

import net.datafaker.Faker
import java.util.Locale
import java.util.Random

/**
 * Datafaker-backed provider for the decorative (human-readable) text fields of
 * the synthetic backup generator.
 *
 * The provider owns its own seeded [Random] stream, derived deterministically
 * from the scenario seed by the orchestrator. It never touches the generator's
 * `kotlin.random.Random` stream, so reordering or adding provider calls cannot
 * change IDs, references, counts, dates, status, priority or any other domain
 * field.
 *
 * Locale is pinned to [Locale.ENGLISH] and is independent of the process/user
 * default locale.
 */
internal class SyntheticBackupDataProvider(seed: Long) {
    private val faker: Faker = Faker(Locale.ENGLISH, Random(seed))

    fun projectName(): String = faker.commerce().productName()

    fun projectDescription(): String = faker.lorem().sentence()

    fun taskTitle(): String =
        faker
            .lorem()
            .words(2)
            .joinToString(" ")
            .replaceFirstChar { it.uppercase() }

    fun taskDescription(): String = faker.lorem().words(5).joinToString(" ")

    fun tagName(): String = faker.lorem().word().lowercase()

    fun tagGroupName(): String = faker.commerce().department()

    fun noteTitle(): String = faker.book().title()

    fun noteBody(): String = faker.lorem().paragraph(2).trim() + "\n" + faker.lorem().paragraph(1).trim()

    fun checklistTitle(): String = faker.lorem().sentence().trimEnd('.')

    fun agendaViewName(): String =
        faker
            .lorem()
            .words(2)
            .joinToString(" ")
            .replaceFirstChar { it.uppercase() }

    fun savedSearchName(): String =
        faker
            .lorem()
            .words(2)
            .joinToString(" ")
            .replaceFirstChar { it.uppercase() }
}
