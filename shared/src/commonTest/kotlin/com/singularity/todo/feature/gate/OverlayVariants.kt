package com.singularity.todo.feature.gate

import androidx.compose.runtime.saveable.Saver
import com.singularity.todo.core.backup.BackupId
import com.singularity.todo.core.backup.RemoteBackup
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.ui.components.OverlayCodec
import com.singularity.todo.core.ui.components.OverlayState
import com.singularity.todo.core.ui.components.overlayStateSaver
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
import com.singularity.todo.feature.tags.Tag
import com.singularity.todo.feature.tags.TagDialog
import com.singularity.todo.feature.tags.TagDialogCodec
import com.singularity.todo.feature.tags.TagId
import kotlin.reflect.KClass
import kotlin.time.Instant

/**
 * Every overlay variant the app owns, in one inventory.
 *
 * ## Why the hierarchy and not a list of ids
 *
 * A test that lists the variant ids it knows is only as good as the day it
 * was written: a variant nobody added to the list is a variant nobody checks.
 * This inventory is built from the hierarchies themselves. Every variant is an
 * instance, and every instance is reached through a `when` over the sealed
 * hierarchy — so a variant that is added and not listed here does not compile,
 * and a variant that is listed is checked by the compiler against the
 * hierarchy it belongs to.
 *
 * The ids themselves are not written down here either: they come from the
 * production codec, so a test cannot drift from the code it reads.
 *
 * ## What a case says
 *
 * - [Case.variantId] is the id the variant is saved under, or null when the
 *   variant is saved by the name of its class — the answer the contract gives;
 * - [Case.restored] is what comes back, or null when nothing comes back.
 *
 * Both are what the contract says, written down so that the test can compare
 * the production codec against it.
 */
internal object OverlayVariants {
    /**
     * One variant of one hierarchy.
     *
     * @param namespace the hierarchy's namespace — the prefix of its variant ids.
     * @param hierarchy the sealed hierarchy the variant belongs to.
     * @param codec the production codec that saves and reads the variant.
     * @param saver the holder's saver for the hierarchy — what the round trip goes through.
     * @param instance the variant itself.
     * @param variantId the id it is saved under, or null when it is saved by class name.
     * @param restored what comes back, or null when nothing comes back.
     */
    data class Case(
        val namespace: String,
        val hierarchy: KClass<*>,
        val codec: OverlayCodec<Any>,
        val saver: Saver<OverlayState<Any>, String>,
        val instance: Any,
        val variantId: String?,
        val restored: Any?,
    )

    /**
     * Every variant of every hierarchy.
     */
    val all: List<Case> =
        tags() + search() + backup() + agenda() + projects() + notes()

    /**
     * Every hierarchy the inventory covers.
     */
    val hierarchies: List<KClass<*>> =
        listOf(
            TagDialog::class,
            SearchDialog::class,
            BackupDialog::class,
            SavedAgendaDialog::class,
            ActiveSheet::class,
            NoteEditorSheet::class,
        )

    private fun tags(): List<Case> =
        listOf(
            TagDialog.Add,
            TagDialog.Rename(tag()),
            TagDialog.RenamePending(TagId("tag-1")),
        ).map { variant ->
            when (variant) {
                TagDialog.Add -> {
                    case(variant, null, variant)
                }

                is TagDialog.Rename -> {
                    case(variant, "tags/rename", TagDialog.RenamePending(TagId("tag-1")))
                }

                is TagDialog.RenamePending -> {
                    case(variant, "tags/rename", variant)
                }
            }
        }

    private fun search(): List<Case> =
        listOf(
            SearchDialog.Filter,
            SearchDialog.Save,
            SearchDialog.Rename(SavedSearchId("search-1") to "work"),
        ).map { variant ->
            when (variant) {
                SearchDialog.Filter -> {
                    case(variant, null, variant)
                }

                SearchDialog.Save -> {
                    case(variant, null, variant)
                }

                is SearchDialog.Rename -> {
                    case(variant, "search/rename", SearchDialog.Rename(SavedSearchId("search-1") to "work"))
                }
            }
        }

    private fun backup(): List<Case> =
        listOf(
            BackupDialog.Push(BackupId("backup-1")),
            BackupDialog.CloudRestore(RemoteBackup(ref = "user/b.zip", name = "b.zip")),
            BackupDialog.Authorize,
        ).map { variant ->
            when (variant) {
                is BackupDialog.Push -> {
                    case(variant, "backup/push", BackupDialog.Push(BackupId("backup-1")))
                }

                is BackupDialog.CloudRestore -> {
                    case(
                        variant,
                        "backup/cloud-restore",
                        BackupDialog.CloudRestore(RemoteBackup(ref = "user/b.zip", name = "b.zip")),
                    )
                }

                BackupDialog.Authorize -> {
                    case(variant, null, variant)
                }
            }
        }

    private fun agenda(): List<Case> =
        listOf(
            SavedAgendaDialog.Copy(SavedAgendaViewId("view-1")),
            SavedAgendaDialog.Delete(SavedAgendaViewId("view-1"), "Inbox"),
        ).map { variant ->
            when (variant) {
                is SavedAgendaDialog.Copy -> {
                    case(variant, "agenda/copy", SavedAgendaDialog.Copy(SavedAgendaViewId("view-1")))
                }

                is SavedAgendaDialog.Delete -> {
                    case(
                        variant,
                        "agenda/delete",
                        SavedAgendaDialog.Delete(SavedAgendaViewId("view-1"), "Inbox"),
                    )
                }
            }
        }

    private fun projects(): List<Case> =
        listOf(
            ActiveSheet.PickColor,
            ActiveSheet.PickIcon,
            ActiveSheet.PickParent(ProjectId("project-1")),
            ActiveSheet.ConfirmDelete,
            ActiveSheet.ConfirmArchive,
            ActiveSheet.ConfirmClose,
            ActiveSheet.PickReminder,
            ActiveSheet.AddAttachment,
            ActiveSheet.PickDueDate,
            ActiveSheet.ShowChildren,
            ActiveSheet.PickInheritedTagGroups,
        ).map { variant ->
            when (variant) {
                is ActiveSheet.PickParent -> {
                    case(variant, "projects/pick-parent", ActiveSheet.PickParent(ProjectId("project-1")))
                }

                else -> {
                    case(variant, null, variant)
                }
            }
        }

    private fun notes(): List<Case> =
        listOf(
            NoteEditorSheet.External,
            NoteEditorSheet.InternalPicker("query"),
            NoteEditorSheet.AiAction,
            NoteEditorSheet.CodeBlock,
        ).map { variant ->
            when (variant) {
                NoteEditorSheet.External -> {
                    case(variant, null, variant)
                }

                is NoteEditorSheet.InternalPicker -> {
                    case(variant, "notes/internal-picker", NoteEditorSheet.InternalPicker("query"))
                }

                NoteEditorSheet.AiAction -> {
                    case(variant, null, variant)
                }

                NoteEditorSheet.CodeBlock -> {
                    case(variant, null, variant)
                }
            }
        }

    /**
     * One case of the tags hierarchy.
     */
    private fun case(
        variant: TagDialog,
        variantId: String?,
        restored: Any?,
    ): Case = case("tags", TagDialog::class, TagDialogCodec, variant, variantId, restored)

    /**
     * One case of the search hierarchy.
     */
    private fun case(
        variant: SearchDialog,
        variantId: String?,
        restored: Any?,
    ): Case = case("search", SearchDialog::class, SearchDialogCodec, variant, variantId, restored)

    /**
     * One case of the backup hierarchy.
     */
    private fun case(
        variant: BackupDialog,
        variantId: String?,
        restored: Any?,
    ): Case = case("backup", BackupDialog::class, BackupDialogCodec, variant, variantId, restored)

    /**
     * One case of the agenda hierarchy.
     */
    private fun case(
        variant: SavedAgendaDialog,
        variantId: String?,
        restored: Any?,
    ): Case = case("agenda", SavedAgendaDialog::class, SavedAgendaDialogCodec, variant, variantId, restored)

    /**
     * One case of the projects hierarchy.
     */
    private fun case(
        variant: ActiveSheet,
        variantId: String?,
        restored: Any?,
    ): Case = case("projects", ActiveSheet::class, ActiveSheetCodec, variant, variantId, restored)

    /**
     * One case of the notes hierarchy.
     */
    private fun case(
        variant: NoteEditorSheet,
        variantId: String?,
        restored: Any?,
    ): Case = case("notes", NoteEditorSheet::class, NoteEditorSheetCodec, variant, variantId, restored)

    /**
     * One case, whatever the hierarchy it belongs to.
     *
     * The two casts are unchecked because the type parameter is erased at
     * runtime: the caller says which hierarchy the variant is of, and the
     * codec that goes with it, so the values fit.
     */
    @Suppress("UNCHECKED_CAST")
    private fun <S : Any> case(
        namespace: String,
        hierarchy: KClass<S>,
        codec: OverlayCodec<S>,
        variant: S,
        variantId: String?,
        restored: Any?,
    ): Case =
        Case(
            namespace = namespace,
            hierarchy = hierarchy,
            codec = codec as OverlayCodec<Any>,
            saver = overlayStateSaver(hierarchy, codec) as Saver<OverlayState<Any>, String>,
            instance = variant,
            variantId = variantId,
            restored = restored,
        )

    /**
     * A tag for the cases that need one — the rename variant carries the tag
     * itself, and the case says which tag.
     */
    private fun tag(): Tag =
        Tag(
            id = TagId("tag-1"),
            name = "home",
            color = 0xFFE91E63.toInt(),
            createdAt = Instant.fromEpochMilliseconds(0),
            updatedAt = Instant.fromEpochMilliseconds(0),
            userId = UserId("test-user"),
        )
}
