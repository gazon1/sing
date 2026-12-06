package com.singularity.todo.feature.projects.presentation.components

import com.singularity.todo.core.ui.components.entryFor
import com.singularity.todo.core.ui.components.overlayStateSaver
import com.singularity.todo.core.ui.components.restoreEntry
import com.singularity.todo.core.ui.components.roundTripSheet
import com.singularity.todo.feature.projects.domain.model.ProjectId
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The parent picker saves the project it was opened from — the one project it
 * must not offer — and nothing else.
 */
@Tag("fast")
class ActiveSheetCodecTest {
    private val saver = overlayStateSaver(ActiveSheet::class, ActiveSheetCodec)

    @Test
    fun `the pick-parent payload comes back intact`() {
        val sheet = ActiveSheet.PickParent(ProjectId("project-1"))

        assertEquals(sheet, roundTripSheet(saver, sheet))
    }

    @Test
    fun `a project without a parent comes back as no parent`() {
        val sheet = ActiveSheet.PickParent(null)

        assertEquals(sheet, roundTripSheet(saver, sheet))
    }

    @Test
    fun `a pick-parent without a project comes back with no project`() {
        // The project is what the picker must not offer, and it is optional:
        // a payload that does not carry it says "no project", not "no sheet".
        val entry = entryFor("projects/pick-parent", buildJsonObject { put("name", "project-1") })

        assertEquals(ActiveSheet.PickParent(null), restoreEntry(saver, entry))
    }
}
