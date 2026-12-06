package com.singularity.todo.core.ui.components

import androidx.compose.runtime.saveable.SaverScope
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The holder's contract for a sheet that carries a payload.
 *
 * The holder writes such a sheet by a stable variant id and a payload the
 * codec defines, and it reads it back — or it shows no sheet at all. Every
 * way of being unable to read it is pinned here: an unknown variant, a version
 * this build does not know, a malformed entry, a payload with a field missing,
 * and an entry that belongs to another hierarchy.
 *
 * The singleton sheet is pinned too: it keeps coming back by the name of its
 * class, the way it always has.
 */
@Tag("fast")
class OverlayStateCodecTest {
    private sealed interface Sheet {
        data object PickColor : Sheet

        data class Rename(val id: String, val name: String) : Sheet
    }

    /**
     * The id of a variant names the hierarchy it belongs to, so that two
     * hierarchies never answer to the same word.
     */
    private object SheetCodec : OverlayCodec<Sheet> {
        override fun encode(sheet: Sheet): OverlayVariant? =
            when (sheet) {
                is Sheet.Rename -> {
                    OverlayVariant(
                        id = "demo/rename",
                        payload =
                            buildJsonObject {
                                put("id", sheet.id)
                                put("name", sheet.name)
                            },
                    )
                }

                Sheet.PickColor -> {
                    null
                }
            }

        override fun decode(
            variantId: String,
            payload: JsonObject?,
        ): Sheet? {
            if (variantId != "demo/rename") return null
            val id = payload?.stringField("id") ?: return null
            val name = payload?.stringField("name") ?: return null
            return Sheet.Rename(id, name)
        }
    }

    /**
     * Another hierarchy, with a variant of the same name and an id of its own.
     */
    private sealed interface OtherSheet {
        data class Rename(val id: String, val name: String) : OtherSheet
    }

    private object OtherSheetCodec : OverlayCodec<OtherSheet> {
        override fun encode(sheet: OtherSheet): OverlayVariant? =
            when (sheet) {
                is OtherSheet.Rename -> {
                    OverlayVariant(
                        id = "other/rename",
                        payload =
                            buildJsonObject {
                                put("id", sheet.id)
                                put("name", sheet.name)
                            },
                    )
                }
            }

        override fun decode(
            variantId: String,
            payload: JsonObject?,
        ): OtherSheet? {
            if (variantId != "other/rename") return null
            val id = payload?.stringField("id") ?: return null
            val name = payload?.stringField("name") ?: return null
            return OtherSheet.Rename(id, name)
        }
    }

    private fun saver() = overlayStateSaver(Sheet::class, SheetCodec)

    private fun otherSaver() = overlayStateSaver(OtherSheet::class, OtherSheetCodec)

    @Test
    fun `a payload-bearing sheet comes back with its payload`() {
        assertEquals(
            Sheet.Rename("id-1", "work"),
            roundTripSheet(saver(), Sheet.Rename("id-1", "work")),
        )
    }

    @Test
    fun `a sheet that carries no payload still comes back by its class name`() {
        assertEquals(Sheet.PickColor, roundTripSheet(saver(), Sheet.PickColor))
    }

    @Test
    fun `no sheet stays no sheet`() {
        val saver = saver()
        val state = OverlayState<Sheet>()

        assertNull(with(saver) { SaverScope { true }.save(state) })
    }

    @Test
    fun `a variant no codec knows comes back as no sheet`() {
        assertNull(restoreEntry(saver(), entryFor("no-such-variant")))
    }

    @Test
    fun `a version this build does not know comes back as no sheet`() {
        val entry =
            entryFor(
                variant = "demo/rename",
                payload =
                    buildJsonObject {
                        put("id", "id-1")
                        put("name", "work")
                    },
                version = OVERLAY_FORMAT_VERSION + 1,
            )

        assertNull(restoreEntry(saver(), entry))
    }

    @Test
    fun `a malformed entry comes back as no sheet`() {
        assertNull(restoreEntry(saver(), OVERLAY_ENTRY_MARKER + "{not json"))
    }

    @Test
    fun `a payload with a field missing comes back as no sheet`() {
        val entry = entryFor("demo/rename", buildJsonObject { put("id", "id-1") })

        assertNull(restoreEntry(saver(), entry))
    }

    @Test
    fun `a payload too large to save is not saved at all`() {
        val state =
            OverlayState<Sheet>().apply {
                show(Sheet.Rename("id-1", "x".repeat(OVERLAY_ENTRY_MAX_LENGTH)))
            }

        assertNull(with(saver()) { SaverScope { true }.save(state) })
    }

    @Test
    fun `the limit counts characters, not bytes`() {
        // A character that takes two bytes in UTF-8 is still one character:
        // the entry travels as a string, and the platform counts the string in
        // the characters it stores.
        val state =
            OverlayState<Sheet>().apply {
                show(Sheet.Rename("id-1", "é".repeat(3000)))
            }

        val saved = with(saver()) { SaverScope { true }.save(state) }

        assertNotNull(saved)
    }

    @Test
    fun `the saved entry names the variant and the hierarchy it belongs to`() {
        val saved =
            with(saver()) {
                SaverScope { true }.save(OverlayState<Sheet>().apply { show(Sheet.Rename("id-1", "work")) })
            }

        assertTrue(checkNotNull(saved).contains("demo/rename"))
    }

    @Test
    fun `an entry of another hierarchy comes back as no sheet`() {
        val saved =
            with(saver()) {
                SaverScope { true }.save(OverlayState<Sheet>().apply { show(Sheet.Rename("id-1", "work")) })
            }

        assertNull(restoreEntry(otherSaver(), checkNotNull(saved)))
    }
}

private fun JsonObject.stringField(name: String): String? =
    runCatching { this[name]?.jsonPrimitive?.content }.getOrNull()
