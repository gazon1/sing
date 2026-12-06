package com.singularity.todo.feature.projects.presentation.components

import com.singularity.todo.core.serialization.StableJson
import com.singularity.todo.core.ui.components.OverlayCodec
import com.singularity.todo.core.ui.components.OverlayEncoding
import com.singularity.todo.core.ui.components.OverlayVariant
import com.singularity.todo.core.ui.components.decodePayload
import com.singularity.todo.feature.projects.domain.model.ProjectId
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * All bottom-sheet overlays for [ProjectDetailContent].
 * Defined at package level so [ProjectDetailSheetsHost] can reference it.
 */
sealed interface ActiveSheet {
    data object PickColor : ActiveSheet

    data object PickIcon : ActiveSheet

    data class PickParent(val current: ProjectId?) : ActiveSheet

    data object ConfirmDelete : ActiveSheet

    data object ConfirmArchive : ActiveSheet

    data object ConfirmClose : ActiveSheet

    data object PickReminder : ActiveSheet

    data object AddAttachment : ActiveSheet

    data object PickDueDate : ActiveSheet

    data object ShowChildren : ActiveSheet

    data object PickInheritedTagGroups : ActiveSheet
}

/**
 * The saved-state contract of [ActiveSheet]'s payload-bearing variant.
 *
 * The picker's payload is the project the sheet was opened from — the one
 * project the picker must not offer. It is an id, and null when the project
 * has no parent yet.
 */
internal object ActiveSheetCodec : OverlayCodec<ActiveSheet> {
    override fun encode(sheet: ActiveSheet): OverlayEncoding =
        when (sheet) {
            is ActiveSheet.PickParent -> {
                OverlayEncoding.Payload(
                    OverlayVariant(
                        id = "projects/pick-parent",
                        payload =
                            StableJson
                                .encodeToJsonElement(
                                    PickParentPayload.serializer(),
                                    PickParentPayload(sheet.current?.value),
                                ).jsonObject,
                    ),
                )
            }

            ActiveSheet.PickColor,
            ActiveSheet.PickIcon,
            ActiveSheet.ConfirmDelete,
            ActiveSheet.ConfirmArchive,
            ActiveSheet.ConfirmClose,
            ActiveSheet.PickReminder,
            ActiveSheet.AddAttachment,
            ActiveSheet.PickDueDate,
            ActiveSheet.ShowChildren,
            ActiveSheet.PickInheritedTagGroups,
            -> {
                OverlayEncoding.ClassName
            }
        }

    override fun decode(
        variantId: String,
        payload: JsonObject?,
    ): ActiveSheet? =
        when (variantId) {
            "projects/pick-parent" -> {
                decodePayload(payload, PickParentPayload.serializer())?.let {
                    ActiveSheet.PickParent(it.current?.let { current -> ProjectId(current) })
                }
            }

            else -> {
                null
            }
        }
}

@Serializable
private data class PickParentPayload(val current: String? = null)
