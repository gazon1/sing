package com.singularity.todo.feature.gate

import com.singularity.todo.core.backup.BackupId
import com.singularity.todo.core.backup.RemoteBackup
import com.singularity.todo.core.ui.components.OverlayEncoding
import com.singularity.todo.feature.agenda.SavedAgendaViewId
import com.singularity.todo.feature.agenda.presentation.screen.SavedAgendaDialog
import com.singularity.todo.feature.agenda.presentation.screen.SavedAgendaDialogCodec
import com.singularity.todo.feature.backup.BackupDialog
import com.singularity.todo.feature.backup.BackupDialogCodec
import com.singularity.todo.feature.notes.presentation.screen.NoteEditorSheet
import com.singularity.todo.feature.notes.presentation.screen.NoteEditorSheetCodec
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.projects.presentation.components.ActiveSheet
import com.singularity.todo.feature.projects.presentation.components.ActiveSheetCodec
import com.singularity.todo.feature.search.SearchDialog
import com.singularity.todo.feature.search.SearchDialogCodec
import com.singularity.todo.feature.search.domain.SavedSearchId
import com.singularity.todo.feature.tags.TagDialog
import com.singularity.todo.feature.tags.TagDialogCodec
import com.singularity.todo.feature.tags.TagId
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every overlay hierarchy names its variants after itself.
 *
 * A saved entry says which variant it was and what it carried, and nothing
 * else: the envelope carries no hierarchy of its own. Two hierarchies that
 * answer to the same variant id would read each other's entries, so the id is
 * namespaced by the hierarchy that owns it.
 */
@Tag("fast")
class OverlayVariantIdTest {
    @Test
    fun `no two overlay hierarchies share a variant id`() {
        val ids = hierarchies.flatMap { it.ids }

        assertEquals(ids.size, ids.toSet().size, "two hierarchies share a variant id: $ids")
    }

    @Test
    fun `every variant id names the hierarchy it belongs to`() {
        hierarchies.forEach { hierarchy ->
            hierarchy.ids.forEach { id ->
                assertTrue(
                    id.startsWith("${hierarchy.namespace}/"),
                    "$id does not name the hierarchy it belongs to",
                )
            }
        }
    }

    private class Hierarchy(val namespace: String, val ids: List<String>)

    /**
     * The id a variant is saved under, or null when it is saved by the name of
     * its class — a variant that carries no payload has no id.
     */
    private fun variantId(encoding: OverlayEncoding): String? = (encoding as? OverlayEncoding.Payload)?.variant?.id

    private val hierarchies =
        listOf(
            Hierarchy(
                "tags",
                listOfNotNull(variantId(TagDialogCodec.encode(TagDialog.RenamePending(TagId("tag-1"))))),
            ),
            Hierarchy(
                "search",
                listOfNotNull(
                    variantId(
                        SearchDialogCodec.encode(SearchDialog.Rename(SavedSearchId("search-1") to "work")),
                    ),
                ),
            ),
            Hierarchy(
                "backup",
                listOfNotNull(
                    variantId(BackupDialogCodec.encode(BackupDialog.Push(BackupId("backup-1")))),
                    variantId(
                        BackupDialogCodec.encode(
                            BackupDialog.CloudRestore(RemoteBackup(ref = "user/b.zip", name = "b.zip")),
                        ),
                    ),
                ),
            ),
            Hierarchy(
                "agenda",
                listOfNotNull(
                    variantId(SavedAgendaDialogCodec.encode(SavedAgendaDialog.Copy(SavedAgendaViewId("view-1")))),
                    variantId(
                        SavedAgendaDialogCodec.encode(SavedAgendaDialog.Delete(SavedAgendaViewId("view-1"), "Inbox")),
                    ),
                ),
            ),
            Hierarchy(
                "projects",
                listOfNotNull(variantId(ActiveSheetCodec.encode(ActiveSheet.PickParent(ProjectId("project-1"))))),
            ),
            Hierarchy(
                "notes",
                listOfNotNull(variantId(NoteEditorSheetCodec.encode(NoteEditorSheet.InternalPicker("query")))),
            ),
        )
}
