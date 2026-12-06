package com.singularity.todo.feature.agenda.presentation.screen

import com.singularity.todo.core.ui.components.entryFor
import com.singularity.todo.core.ui.components.envelopeOf
import com.singularity.todo.core.ui.components.overlayStateSaver
import com.singularity.todo.core.ui.components.restoreEntry
import com.singularity.todo.core.ui.components.roundTripSheet
import com.singularity.todo.core.ui.components.savedEntry
import com.singularity.todo.feature.agenda.SavedAgendaViewId
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The saved-agenda dialogs save the id of the view they act on, and — for the
 * delete dialog — the name the person reads.
 */
@Tag("fast")
class SavedAgendaDialogCodecTest {
    private val saver = overlayStateSaver(SavedAgendaDialog::class, SavedAgendaDialogCodec)

    @Test
    fun `the copy payload comes back intact`() {
        val dialog = SavedAgendaDialog.Copy(SavedAgendaViewId("view-1"))

        assertEquals(dialog, roundTripSheet(saver, dialog))
    }

    @Test
    fun `the delete payload comes back intact`() {
        val dialog = SavedAgendaDialog.Delete(SavedAgendaViewId("view-1"), "Inbox")

        assertEquals(dialog, roundTripSheet(saver, dialog))
    }

    @Test
    fun `the copy payload is written as the view id and nothing else`() {
        val dialog = SavedAgendaDialog.Copy(SavedAgendaViewId("view-1"))

        val envelope = envelopeOf(savedEntry(saver, dialog))

        assertEquals("agenda/copy", envelope.variant)
        assertEquals(setOf("viewId"), envelope.payload?.keys)
        assertEquals(
            "view-1",
            envelope.payload
                ?.get("viewId")
                ?.jsonPrimitive
                ?.content,
        )
    }

    @Test
    fun `the delete payload is written as the view id and the view name, and nothing else`() {
        val dialog = SavedAgendaDialog.Delete(SavedAgendaViewId("view-1"), "Inbox")

        val envelope = envelopeOf(savedEntry(saver, dialog))

        assertEquals("agenda/delete", envelope.variant)
        assertEquals(setOf("viewId", "viewName"), envelope.payload?.keys)
        assertEquals(
            "view-1",
            envelope.payload
                ?.get("viewId")
                ?.jsonPrimitive
                ?.content,
        )
        assertEquals(
            "Inbox",
            envelope.payload
                ?.get("viewName")
                ?.jsonPrimitive
                ?.content,
        )
    }

    @Test
    fun `a delete without a name comes back with no name`() {
        // The name is optional: a payload that does not carry it says "this
        // view", and the view's id is what the dialog acts on.
        val entry = entryFor("agenda/delete", buildJsonObject { put("viewId", "view-1") })

        assertEquals(
            SavedAgendaDialog.Delete(SavedAgendaViewId("view-1"), null),
            restoreEntry(saver, entry),
        )
    }

    @Test
    fun `a delete without a view id comes back as no sheet`() {
        val entry = entryFor("agenda/delete", buildJsonObject { put("viewName", "Inbox") })

        assertNull(restoreEntry(saver, entry))
    }
}
