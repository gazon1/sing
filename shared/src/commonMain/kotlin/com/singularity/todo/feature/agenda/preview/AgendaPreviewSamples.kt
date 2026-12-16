@file:Suppress("MemberVisibilityCanBePrivate")

package com.singularity.todo.feature.agenda.preview

import com.singularity.todo.feature.agenda.SavedAgendaViewId
import com.singularity.todo.feature.agenda.domain.model.SavedAgendaView
import com.singularity.todo.preview.PreviewFixtures

/**
 * The sample data the Agenda previews draw.
 *
 * The builders live with the feature whose types they name, so a preview of
 * saved agenda views depends on the agenda samples and not on a list of every
 * other feature's builders as well.
 */
internal object AgendaPreviewSamples {
    /** A saved agenda view. */
    fun savedAgendaView(
        id: String = "v1",
        name: String = "My Agenda",
        sectionsJson: String = """{"title":"My Agenda","sections":[]}""",
    ): SavedAgendaView =
        SavedAgendaView(
            id = SavedAgendaViewId.fromString(id),
            userId = PreviewFixtures.userId,
            name = name,
            sectionsJson = sectionsJson,
            createdAt = PreviewFixtures.now,
            updatedAt = PreviewFixtures.now,
        )
}
