package com.singularity.todo.feature.agenda.presentation.screen

import com.singularity.todo.core.ui.components.entryFor
import com.singularity.todo.core.ui.components.overlayStateSaver
import com.singularity.todo.core.ui.components.restoreEntry
import com.singularity.todo.core.ui.components.roundTripSheet
import com.singularity.todo.feature.agenda.SavedAgendaViewId
import kotlinx.serialization.json.buildJsonObject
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
