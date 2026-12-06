package com.singularity.todo.feature.tags

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.ui.components.entryFor
import com.singularity.todo.core.ui.components.envelopeOf
import com.singularity.todo.core.ui.components.overlayStateSaver
import com.singularity.todo.core.ui.components.restoreEntry
import com.singularity.todo.core.ui.components.roundTripSheet
import com.singularity.todo.core.ui.components.savedEntry
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Instant
import org.junit.jupiter.api.Tag as JunitTag

/**
 * A restored rename names the tag and nothing else.
 *
 * The tag itself is read from the loaded list when the composition is back, so
 * what the holder saves is the id — and what it restores is a rename that
 * still has to be resolved.
 */
@JunitTag("fast")
class TagDialogCodecTest {
    private val saver = overlayStateSaver(TagDialog::class, TagDialogCodec)

    @Test
    fun `a rename comes back as a rename that names the tag`() {
        val restored = roundTripSheet(saver, TagDialog.Rename(tag("tag-1")))

        assertEquals(TagDialog.RenamePending(TagId("tag-1")), restored)
    }

    @Test
    fun `the rename saves the tag id and nothing of the tag`() {
        val envelope = envelopeOf(savedEntry(saver, TagDialog.Rename(tag("tag-1"))))

        assertEquals("tags/rename", envelope.variant)
        assertEquals(setOf("tagId"), envelope.payload?.keys)
        assertEquals(
            "tag-1",
            envelope.payload
                ?.get("tagId")
                ?.jsonPrimitive
                ?.content,
        )
    }

    @Test
    fun `a rename without a tag id comes back as no sheet`() {
        val entry = entryFor("tags/rename", buildJsonObject { put("name", "work") })

        assertNull(restoreEntry(saver, entry))
    }

    @Test
    fun `a rename whose tag id is not a string comes back as no sheet`() {
        val entry = entryFor("tags/rename", buildJsonObject { put("tagId", 42) })

        assertNull(restoreEntry(saver, entry))
    }

    @Test
    fun `a rename of another hierarchy comes back as no sheet`() {
        val entry = entryFor("search/rename", buildJsonObject { put("id", "search-1") })

        assertNull(restoreEntry(saver, entry))
    }

    private fun tag(id: String): Tag {
        val epoch = Instant.fromEpochMilliseconds(0)
        return Tag(
            id = TagId(id),
            name = "work",
            color = 0xFFE91E63.toInt(),
            createdAt = epoch,
            updatedAt = epoch,
            userId = UserId("test-user"),
        )
    }
}
