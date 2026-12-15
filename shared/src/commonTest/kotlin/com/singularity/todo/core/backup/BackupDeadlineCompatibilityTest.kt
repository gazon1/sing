package com.singularity.todo.core.backup

import com.singularity.todo.core.serialization.StableJson
import kotlinx.datetime.LocalTime
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The deadline in an archive: read, kept, and never guessed at.
 *
 * The field's *meaning* changed once — it stopped being the end of a task's window and
 * became the deadline — but the stored shape did not, and it must not: an archive
 * written by an older build has to restore, and a value that is already in the archive
 * has to come back as it was.
 *
 * There is no migration here, on purpose. A stored `endDate` cannot be classified: it
 * may be a deadline the user set, or the end of a Google event that was copied into the
 * field while it meant both. The two cannot be told apart after the fact, so the value
 * is kept byte-for-byte and the ambiguity is written down in the ADR rather than
 * resolved by a guess that could delete a real deadline.
 */
@Tag("fast")
class BackupDeadlineCompatibilityTest {
    /**
     * A payload written by an older build keeps its deadline, time included.
     *
     * The old build wrote `endDate` and, for some rows, `endTime`. Both are read, and
     * neither is dropped because the field means something else now.
     */
    @Test
    fun `a payload written by an older build keeps its deadline`() {
        val text =
            """{"id":"t1","title":"A task","endDate":"2026-03-04","endTime":"18:00",""" +
                """"createdAt":1,"updatedAt":1}"""

        val dto = StableJson.decodeFromString(TaskDto.serializer(), text)

        assertEquals("2026-03-04", dto.endDate)
        assertEquals(LocalTime(18, 0), dto.endTime)
    }

    /** A payload whose row carries no deadline gets none — and none is invented. */
    @Test
    fun `a payload without a deadline gets none`() {
        val text = """{"id":"t1","title":"A task","createdAt":1,"updatedAt":1}"""

        val dto = StableJson.decodeFromString(TaskDto.serializer(), text)

        assertNull(dto.endDate)
        assertNull(dto.endTime)
    }

    /** The deadline survives a JSON round trip unchanged, time included. */
    @Test
    fun `the deadline survives a JSON round trip unchanged`() {
        val dto =
            TaskDto(
                id = "t1",
                title = "A task",
                endDate = "2026-03-04",
                endTime = LocalTime(18, 0),
                createdAt = 1,
                updatedAt = 1,
            )

        val encoded = StableJson.encodeToString(TaskDto.serializer(), dto)
        val restored = StableJson.decodeFromString(TaskDto.serializer(), encoded)

        assertEquals("2026-03-04", restored.endDate)
        assertEquals(LocalTime(18, 0), restored.endTime)
    }

    /**
     * The migration chain does not touch the deadline.
     *
     * The chain fills in the fields the first version did not carry. The deadline is not
     * one of them: a chain that wrote or cleared it would rewrite a value the user owns.
     */
    @Test
    fun `the migration chain leaves the deadline untouched`() {
        val original =
            payload(
                """{"schemaVersion":1,"tasks":[{"id":"t1","title":"A task","endDate":"2026-03-04"}],""" +
                    """"notes":[]}""",
            )

        val migrated = BackupMigrations.migrate(original, 1)

        assertEquals("2026-03-04", migrated.taskAt(0).string("endDate"))
        assertNull(migrated.taskAt(0)["endTime"], "no time is invented for a deadline that had none")
    }

    /** A payload that has a time keeps it through the migration chain too. */
    @Test
    fun `the migration chain leaves the deadline's time untouched`() {
        val row = """{"id":"t1","title":"A task","endDate":"2026-03-04","endTime":"18:00"}"""
        val original = payload("""{"schemaVersion":1,"tasks":[$row],"notes":[]}""")

        val migrated = BackupMigrations.migrate(original, 1)

        assertEquals("2026-03-04", migrated.taskAt(0).string("endDate"))
        assertEquals("18:00", migrated.taskAt(0).string("endTime"))
    }

    // ─── Helpers ───────────────────────────────────────────────────────────────

    private fun payload(text: String): JsonObject =
        kotlinx.serialization.json.Json
            .parseToJsonElement(text) as JsonObject

    /** The value of a primitive field, or null when the payload does not carry it. */
    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.content

    /** The rows at [key], or none when the payload does not carry them. */
    private fun JsonObject.array(key: String): List<JsonElement> = (this[key] as? JsonArray).orEmpty()

    private fun JsonObject.taskAt(index: Int): JsonObject = array("tasks")[index] as JsonObject
}
