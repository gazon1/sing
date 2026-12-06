package com.singularity.todo.arch

import com.singularity.todo.feature.gate.OverlayVariants
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Every hierarchy that has a codec is covered by the overlay inventory.
 *
 * ## The defect this pins
 *
 * The inventory of overlay variants ([OverlayVariants]) lists the hierarchies it
 * covers, and that list was written by hand. A hierarchy that was added later —
 * with a codec of its own, carrying a payload of its own — could be left out of
 * the list, and every gate would stay green: the variant-level checks walk the
 * hierarchies the inventory names, so a hierarchy nobody named was never
 * checked at all.
 *
 * The variant-level check is a property of the code and cannot go stale
 * (see the decision record of 2026-12-06), but the hierarchy-level check was
 * a convention. This gate makes it a property of the tree: it reads the
 * production sources, finds every codec registration, and compares the
 * hierarchies those codecs serve with the hierarchies the inventory covers.
 *
 * ## What it reads, and why a scan
 *
 * A codec is a declaration that implements [com.singularity.todo.core.ui.components.OverlayCodec]
 * for one hierarchy, and the hierarchy is in the declaration itself:
 *
 * ```kotlin
 * internal object TagDialogCodec : OverlayCodec<TagDialog> { … }
 * ```
 *
 * So the registration is a thing the source says, and the source is what the
 * gate reads. The variants themselves are *not* read this way: the inventory
 * builds them from the sealed hierarchies, which is stronger than a scan and
 * is what the decision record says.
 *
 * ## What it does not prove
 *
 * It does not prove that a hierarchy without a codec has no payload-bearing
 * variant — such a variant is restored by the name of its class, comes back as
 * no sheet, and is a defect a reviewer has to see. Every hierarchy the app
 * owns that has no codec is made of `data object`s only, and the decision
 * record says so.
 */
@Tag("fast")
class OverlayCodecRegistrationTest {
    @Test
    fun `every hierarchy that has a codec is covered by the inventory`() {
        val registered = registeredHierarchies()
        val covered =
            OverlayVariants.hierarchies
                .map { it.simpleName }
                .toSet()

        val missing = registered.filterNot { it in covered }

        assertTrue(
            missing.isEmpty(),
            "these hierarchies have a codec but the overlay inventory does not cover them: " +
                "$missing. A payload-bearing variant of an uncovered hierarchy is restored " +
                "by the name of its class, and comes back as no sheet.",
        )
    }

    @Test
    fun `every covered hierarchy that carries a payload has a codec`() {
        val registered = registeredHierarchies()
        val carrying =
            OverlayVariants.all
                .filter { it.variantId != null }
                .map { it.hierarchy.simpleName }
                .toSet()

        val withoutCodec = carrying.filterNot { it in registered }

        assertTrue(
            withoutCodec.isEmpty(),
            "these hierarchies carry a payload but have no codec in the tree: $withoutCodec. " +
                "A payload-bearing variant without a codec is saved by the name of its class, " +
                "and comes back as no sheet.",
        )
    }

    @Test
    fun `the scan finds the codecs the tree has`() {
        // The control. Every assertion above passes trivially when the scan
        // finds nothing, which is how a source-scanning gate reports green over
        // an empty corpus.
        val registered = registeredHierarchies()

        assertTrue(
            registered.isNotEmpty(),
            "no codec registration was found in the production sources — the scan is " +
                "measuring nothing",
        )
    }

    /**
     * The hierarchies the production codecs serve, read from the declarations
     * themselves.
     *
     * The comments are stripped before the text is read, so prose that names a
     * codec is documentation and not a registration.
     */
    private fun registeredHierarchies(): Set<String> =
        SourceScan.productionSources
            .flatMap { source -> CODEC_REGISTRATION.findAll(source.text).map { it.groupValues[1] } }
            .toSet()

    private companion object {
        /** A declaration that implements the codec interface for one hierarchy. */
        val CODEC_REGISTRATION = Regex("""\b(?:object|class)\s+\w+\s*:\s*OverlayCodec<(\w+)>""")
    }
}
