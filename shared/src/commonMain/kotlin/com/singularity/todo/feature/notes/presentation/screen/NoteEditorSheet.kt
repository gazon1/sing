package com.singularity.todo.feature.notes.presentation.screen

import com.singularity.todo.core.serialization.StableJson
import com.singularity.todo.core.ui.components.OverlayCodec
import com.singularity.todo.core.ui.components.OverlayEncoding
import com.singularity.todo.core.ui.components.OverlayVariant
import com.singularity.todo.core.ui.components.decodePayload
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * Discriminates the currently shown overlays in [NoteEditorScreenContent].
 *
 * The editor shows one overlay at a time, and they are not all link entries:
 * [External] shows the URL-entry dialog, [InternalPicker] the search sheet for
 * an internal link, and [AiAction] the AI action sheet.
 */
sealed class NoteEditorSheet {
    data object External : NoteEditorSheet()

    data class InternalPicker(val query: String = "") : NoteEditorSheet()

    data object AiAction : NoteEditorSheet()

    /** The dialog that asks which language a code block is written in. */
    data object CodeBlock : NoteEditorSheet()
}

/**
 * The saved-state contract of [NoteEditorSheet]'s payload-bearing variant.
 *
 * The picker's payload is the query the person had typed: it is their own
 * text, and it is the only thing the sheet needs to come back as it was.
 */
internal object NoteEditorSheetCodec : OverlayCodec<NoteEditorSheet> {
    override fun encode(sheet: NoteEditorSheet): OverlayEncoding =
        when (sheet) {
            is NoteEditorSheet.InternalPicker -> {
                OverlayEncoding.Payload(
                    OverlayVariant(
                        id = "notes/internal-picker",
                        payload =
                            StableJson
                                .encodeToJsonElement(
                                    InternalPickerPayload.serializer(),
                                    InternalPickerPayload(sheet.query),
                                ).jsonObject,
                    ),
                )
            }

            NoteEditorSheet.External,
            NoteEditorSheet.AiAction,
            NoteEditorSheet.CodeBlock,
            -> {
                OverlayEncoding.ClassName
            }
        }

    override fun decode(
        variantId: String,
        payload: JsonObject?,
    ): NoteEditorSheet? =
        when (variantId) {
            "notes/internal-picker" -> {
                decodePayload(payload, InternalPickerPayload.serializer())?.let {
                    NoteEditorSheet.InternalPicker(it.query)
                }
            }

            else -> {
                null
            }
        }
}

@Serializable
private data class InternalPickerPayload(val query: String)
