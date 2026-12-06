package com.singularity.todo.feature.search

import com.singularity.todo.core.ui.components.entryFor
import com.singularity.todo.core.ui.components.envelopeOf
import com.singularity.todo.core.ui.components.overlayStateSaver
import com.singularity.todo.core.ui.components.restoreEntry
import com.singularity.todo.core.ui.components.roundTripSheet
import com.singularity.todo.core.ui.components.savedEntry
import com.singularity.todo.feature.search.domain.SavedSearchId
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The rename dialog of the search screen saves the id of the saved search and
 * the name the dialog starts from — as two named fields.
 */
@Tag("fast")
class SearchDialogCodecTest {
    private val saver = overlayStateSaver(SearchDialog::class, SearchDialogCodec)

    @Test
    fun `the rename payload comes back intact`() {
        val dialog = SearchDialog.Rename(SavedSearchId("search-1") to "work")

        assertEquals(dialog, roundTripSheet(saver, dialog))
    }

    @Test
    fun `the rename is saved as the id and the name, and nothing else`() {
        val dialog = SearchDialog.Rename(SavedSearchId("search-1") to "work")

        val envelope = envelopeOf(savedEntry(saver, dialog))

        assertEquals("search/rename", envelope.variant)
        assertEquals(setOf("id", "name"), envelope.payload?.keys)
        assertEquals(
            "search-1",
            envelope.payload
                ?.get("id")
                ?.jsonPrimitive
                ?.content,
        )
        assertEquals(
            "work",
            envelope.payload
                ?.get("name")
                ?.jsonPrimitive
                ?.content,
        )
    }

    @Test
    fun `a rename without a name comes back as no sheet`() {
        val entry = entryFor("search/rename", buildJsonObject { put("id", "search-1") })

        assertNull(restoreEntry(saver, entry))
    }

    @Test
    fun `a rename of another hierarchy comes back as no sheet`() {
        val entry = entryFor("tags/rename", buildJsonObject { put("tagId", "tag-1") })

        assertNull(restoreEntry(saver, entry))
    }
}
