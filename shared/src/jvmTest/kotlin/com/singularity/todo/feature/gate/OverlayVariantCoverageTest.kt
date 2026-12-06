package com.singularity.todo.feature.gate

import com.singularity.todo.core.ui.components.OverlayEncoding
import com.singularity.todo.core.ui.components.entryFor
import com.singularity.todo.core.ui.components.restoreEntry
import com.singularity.todo.core.ui.components.roundTripSheet
import com.singularity.todo.feature.agenda.SavedAgendaViewId
import com.singularity.todo.feature.agenda.presentation.screen.SavedAgendaDialog
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Every overlay variant the app owns, checked against the contract.
 *
 * ## What is checked, and how
 *
 * The inventory ([OverlayVariants]) is built from the hierarchies themselves:
 * every variant is an instance, and every instance is reached through a
 * `when` over the sealed hierarchy. This test compares the production codec
 * against what the contract says, and it compares the inventory against the
 * hierarchy — so a variant that is added and not covered fails here rather
 * than waiting for a person to notice.
 *
 * The rules:
 *
 * - **a variant that carries nothing is saved by the name of its class**, and
 *   a variant that carries a payload is not — a class name says which
 *   variant it was, not what it was carrying, and a payload-bearing variant
 *   saved by class name comes back as no sheet at all;
 * - **the id names the hierarchy that owns it**, so two hierarchies never
 *   answer to the same word;
 * - **an id belongs to one payload shape** — the tag's rename is written
 *   twice, from the resolved variant and from the pending one, and both
 *   carry the tag's id;
 * - **every variant comes back**, through the holder's own saver;
 * - **a payload-bearing variant does not come back by the name of its class**.
 */
@Tag("fast")
class OverlayVariantCoverageTest {
    @Test
    fun `every variant of every hierarchy is in the inventory`() {
        val covered = OverlayVariants.all.groupBy { it.hierarchy }

        OverlayVariants.hierarchies.forEach { hierarchy ->
            val variants = hierarchy.sealedSubclasses.toSet()
            val listed = covered[hierarchy]?.map { it.instance::class }?.toSet().orEmpty()

            assertEquals(
                variants,
                listed,
                "${hierarchy.simpleName} has a variant the inventory does not cover",
            )
        }
    }

    @Test
    fun `a variant that carries nothing is saved by the name of its class`() {
        OverlayVariants.all.forEach { case ->
            val carriesNothing = case.instance::class.objectInstance != null

            when (val encoding = case.codec.encode(case.instance)) {
                is OverlayEncoding.ClassName -> {
                    assertTrue(
                        carriesNothing,
                        "${case.instance::class.simpleName} carries a payload and is saved by class name",
                    )
                }

                is OverlayEncoding.Payload -> {
                    assertTrue(
                        !carriesNothing,
                        "${case.instance::class.simpleName} carries nothing and is saved by a payload",
                    )
                }
            }
        }
    }

    @Test
    fun `the encoding of a variant is the one the inventory expects`() {
        OverlayVariants.all.forEach { case ->
            val encoding = case.codec.encode(case.instance)

            if (case.variantId == null) {
                assertIs<OverlayEncoding.ClassName>(encoding, "${case.instance::class.simpleName}")
            } else {
                val payload = assertIs<OverlayEncoding.Payload>(encoding, "${case.instance::class.simpleName}")
                assertEquals(case.variantId, payload.variant.id)
            }
        }
    }

    @Test
    fun `every variant id names the hierarchy that owns it`() {
        OverlayVariants.all.forEach { case ->
            val id = case.variantId ?: return@forEach

            assertTrue(
                id.startsWith("${case.namespace}/"),
                "$id does not name the hierarchy it belongs to (${case.namespace})",
            )
        }
    }

    @Test
    fun `a variant id belongs to one hierarchy`() {
        // The same id may be written by two variants of one hierarchy — the
        // tag's rename is written by the resolved variant and by the pending
        // one — but an id that two hierarchies answer to is a collision.
        OverlayVariants.all
            .filter { it.variantId != null }
            .groupBy { it.variantId }
            .forEach { (id, cases) ->
                assertEquals(
                    1,
                    cases.map { it.namespace }.distinct().size,
                    "the id $id is answered by more than one hierarchy",
                )
            }
    }

    @Test
    fun `variants that share an id carry the same payload`() {
        OverlayVariants.all
            .filter { it.variantId != null }
            .groupBy { it.variantId }
            .forEach { (id, cases) ->
                val payloads = cases.map { payloadOf(it) }.distinct()

                assertEquals(
                    1,
                    payloads.size,
                    "the variants of $id carry different payloads: $payloads",
                )
            }
    }

    @Test
    fun `every variant comes back through the holder's saver`() {
        OverlayVariants.all.forEach { case ->
            assertEquals(
                case.restored,
                roundTripSheet(case.saver, case.instance),
                "${case.instance::class.simpleName} did not come back",
            )
        }
    }

    @Test
    fun `a variant that carries a payload does not come back by the name of its class`() {
        OverlayVariants.all
            .filter { it.variantId != null }
            .forEach { case ->
                assertNull(
                    restoreEntry(case.saver, case.instance::class.java.name),
                    "${case.instance::class.simpleName} came back by the name of its class",
                )
            }
    }

    @Test
    fun `a variant that carries nothing comes back by the name of its class`() {
        OverlayVariants.all
            .filter { it.variantId == null }
            .forEach { case ->
                assertEquals(
                    case.instance,
                    restoreEntry(case.saver, case.instance::class.java.name),
                    "${case.instance::class.simpleName} did not come back by class name",
                )
            }
    }

    @Test
    fun `a payload that is missing a required field comes back as no sheet`() {
        // The cloud restore names the archive by its ref and by its name, and
        // both are required: a payload that carries neither is not a payload
        // of that variant.
        val case = OverlayVariants.all.first { it.variantId == "backup/cloud-restore" }
        val entry = entryFor("backup/cloud-restore", buildJsonObject { put("name", "b.zip") })

        assertNull(restoreEntry(case.saver, entry))
    }

    @Test
    fun `a payload that is missing an optional field comes back with it empty`() {
        // The view's name is what the person reads, and it is optional: a
        // payload that does not carry it says "this view", not "no sheet".
        val case = OverlayVariants.all.first { it.variantId == "agenda/delete" }
        val entry = entryFor("agenda/delete", buildJsonObject { put("viewId", "view-1") })

        assertEquals(
            SavedAgendaDialog.Delete(SavedAgendaViewId("view-1"), null),
            restoreEntry(case.saver, entry),
        )
    }

    /**
     * The payload a case is saved with, or null when it carries none.
     */
    private fun payloadOf(case: OverlayVariants.Case) =
        assertNotNull(
            assertIs<OverlayEncoding.Payload>(case.codec.encode(case.instance)).variant.payload,
            "a payload-bearing variant was saved without a payload",
        )
}
