package com.singularity.todo.feature.notes.presentation.screen

import com.singularity.todo.core.ui.components.entryFor
import com.singularity.todo.core.ui.components.envelopeOf
import com.singularity.todo.core.ui.components.overlayStateSaver
import com.singularity.todo.core.ui.components.restoreEntry
import com.singularity.todo.core.ui.components.roundTripSheet
import com.singularity.todo.core.ui.components.savedEntry
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The internal-link picker saves the query the person had typed: it is their
 * own text, and it is all the sheet needs to come back as it was.
 */
@Tag("fast")
class NoteEditorSheetCodecTest {
    private val saver = overlayStateSaver(NoteEditorSheet::class, NoteEditorSheetCodec)

    @Test
    fun `the picker payload comes back intact`() {
        val sheet = NoteEditorSheet.InternalPicker("daily notes")

        assertEquals(sheet, roundTripSheet(saver, sheet))
    }

    @Test
    fun `the picker payload is written as the query and nothing else`() {
        val sheet = NoteEditorSheet.InternalPicker("daily notes")

        val envelope = envelopeOf(savedEntry(saver, sheet))

        assertEquals("notes/internal-picker", envelope.variant)
        assertEquals(setOf("query"), envelope.payload?.keys)
        assertEquals(
            "daily notes",
            envelope.payload
                ?.get("query")
                ?.jsonPrimitive
                ?.content,
        )
    }

    @Test
    fun `a picker without a query comes back as no sheet`() {
        val entry = entryFor("notes/internal-picker", buildJsonObject { put("name", "daily notes") })

        assertNull(restoreEntry(saver, entry))
    }
}
