package com.singularity.todo.feature.recap.data

import com.singularity.todo.core.ids.RecapId
import com.singularity.todo.core.serialization.StableJson
import com.singularity.todo.feature.recap.domain.model.Recap
import com.singularity.todo.feature.recap.domain.model.RecapPeriod
import com.singularity.todo.feature.recap.domain.model.RecapWindow
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlin.time.Instant

/**
 * Maps between the stored row and the domain recap.
 *
 * A row whose period or whose highlights cannot be read is not mapped at all:
 * the mapper answers null, and the caller drops the row. Reading a recap whose
 * period we do not know as a day would put a week-long recap on the screen as if
 * it covered one day — a wrong answer is worse than a missing one.
 */
fun RecapEntity.toDomain(): Recap? {
    val period = RecapPeriod.fromStorageValue(period) ?: return null
    val highlights = readHighlights(highlights) ?: return null
    return Recap(
        id = RecapId.fromString(id),
        period = period,
        window =
            RecapWindow(
                start = Instant.fromEpochMilliseconds(periodStart),
                end = Instant.fromEpochMilliseconds(periodEnd),
            ),
        generatedAt = Instant.fromEpochMilliseconds(generatedAt),
        tasksCompleted = tasksCompleted,
        notesCreated = notesCreated,
        minutesTracked = minutesTracked,
        highlights = highlights,
    )
}

/** The stored form of a recap. */
fun Recap.toEntity(userId: String): RecapEntity =
    RecapEntity(
        id = id.value,
        userId = userId,
        period = period.wireName,
        periodStart = window.start.toEpochMilliseconds(),
        periodEnd = window.end.toEpochMilliseconds(),
        generatedAt = generatedAt.toEpochMilliseconds(),
        tasksCompleted = tasksCompleted,
        notesCreated = notesCreated,
        minutesTracked = minutesTracked,
        highlights = writeHighlights(highlights),
    )

private val highlightsSerializer = ListSerializer(String.serializer())

private fun writeHighlights(highlights: List<String>): String =
    StableJson.encodeToString(highlightsSerializer, highlights)

/** The stored titles, or null when the stored value is not a list of strings. */
private fun readHighlights(raw: String): List<String>? =
    runCatching { StableJson.decodeFromString(highlightsSerializer, raw) }.getOrNull()
