package com.singularity.todo.feature.tasks.domain.model

import com.singularity.todo.core.serialization.StableJson
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The recurrence rule is written to disk and travels in backups, so its JSON is
 * a wire format and not an implementation detail.
 *
 * The rule used to be a sealed class and is now a sealed interface. That change
 * is invisible to the bytes — the same subclasses, the same discriminator, the
 * same fields — and this test is what says so. Without it, a change to the
 * hierarchy could have taken the stored format with it, and every rule written
 * by an earlier build would have become unreadable with no error anywhere: the
 * read would fail, and the rule would simply be gone.
 */
@Tag("fast")
class RecurrenceSpecSerializationTest {
    @Test
    fun `a monthly rule is written in the format the stored rules were written in`() {
        val spec =
            RecurrenceSpec.Monthly(
                base = RecurrenceSpec.RecurrenceBase.FROM_DUE,
                dayOfMonth = 20,
            )

        val json = StableJson.encodeToString(RecurrenceSpec.serializer(), spec)

        assertEquals(
            "{\"_type\":\"com.singularity.todo.feature.tasks.domain.model.RecurrenceSpec.Monthly\"," +
                "\"base\":\"FROM_DUE\",\"dayOfMonth\":20,\"termination\":null}",
            json,
        )
    }

    @Test
    fun `an interval rule survives the round trip that reads stored rules`() {
        val spec =
            RecurrenceSpec.Interval(
                base = RecurrenceSpec.RecurrenceBase.FROM_COMPLETION,
                amount = 2,
                unit = DateTimeUnit.WEEK,
                termination = RecurrenceTermination(endDate = LocalDate(2026, 12, 31)),
            )

        val json = StableJson.encodeToString(RecurrenceSpec.serializer(), spec)

        assertEquals(spec, StableJson.decodeFromString(RecurrenceSpec.serializer(), json))
    }
}
