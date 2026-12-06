package com.singularity.todo.arch

import com.singularity.todo.feature.gate.OverlayVariants
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Every hierarchy that has a codec is covered by the overlay inventory,
 * and every hierarchy that carries a payload has a codec.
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
 * ## The second gap, and what closes it
 *
 * The comparison above runs the other way round too: a hierarchy that carries
 * a payload has to have a codec, or its payload-bearing variants are saved by
 * the name of their class and come back as no sheet. But the hierarchies that
 * check used came from the inventory — so a hierarchy that carried a payload and
 * had no codec at all was in neither list, and nothing noticed.
 *
 * So the payload-bearing hierarchies are read out of the sources instead: every
 * hierarchy the app holds through the holder, and the variants of that
 * hierarchy that carry fields. A `data object` carries none — it comes back by
 * the name of its class — and a variant with fields needs a codec to come back.
 *
 * ## The third gap, and what closes it
 *
 * A codec in the tree is not a codec in use. The holder takes its codec as an
 * argument, and a holder created without one falls back to saving the sheet by
 * the name of its class — so a payload-bearing sheet whose holder forgot
 * the codec is saved by class name and comes back as no sheet, while every
 * codec test still passes.
 *
 * So the gate reads the holder calls too: for every payload-bearing hierarchy
 * there is a production call that creates its holder, and every such call
 * names the codec of that hierarchy.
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
 * A holder call that names no hierarchy is refused by the gate rather than
 * skipped: `rememberOverlayState()` with the type left to the compiler says
 * nothing about what it holds, so the gate cannot check what codec it passes —
 * and a payload-bearing hierarchy held that way would be saved by the name of
 * its class. And a variant that carries its payload through a secondary
 * constructor only is read as carrying none.
 *
 * The codec has to be named in the holder's arguments. A codec passed through
 * a variable is not seen, and the hierarchy is then reported as held without
 * a codec — the gate fails closed on a reading it cannot make.
 *
 * ## Where the reading lives, and how it is known to work
 *
 * The reading is [OverlayCodecScan], and it reads the SYNTAX TREE of the
 * sources — the compiler's own parser, not a regular expression over the
 * text. A text scan cannot tell a call from a mention, so it cannot say which
 * codec a holder really passes: the text of the arguments names one, and the
 * argument that is really there may be another. The tree holds the expression,
 * and the gate reads it.
 *
 * The reading is a thing of its own because a gate that is only ever pointed at
 * the tree cannot show that it finds anything: a reading that matches nothing
 * reports green. The fixtures in [OverlayCodecScanFixtureTest] point the same
 * reading at sources with a defect written into them and say that the defect
 * is found.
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

    /**
     * One codec per hierarchy.
     *
     * The map of codecs keeps one codec per hierarchy and drops the rest, so
     * a second codec for the same hierarchy would be invisible — and the
     * holder that names one of them is what decides which one is used.
     */
    @Test
    fun `no hierarchy is served by two codecs`() {
        val duplicated = OverlayCodecScan.duplicatedCodecs(OverlayCodecScan.productionSources)

        assertTrue(
            duplicated.isEmpty(),
            "these hierarchies are served by more than one codec: $duplicated. Only the " +
                "codec the holder names is used, and the other one is dead weight.",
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

    /**
     * The same rule, read from the sources rather than from the inventory.
     *
     * A hierarchy nobody named is a hierarchy nobody checks, so the
     * payload-bearing hierarchies are found where they live: in the
     * production declarations. A hierarchy the app holds as an overlay, with a
     * variant that carries fields, needs a codec — whether or not anybody
     * wrote it down.
     */
    @Test
    fun `every overlay hierarchy that carries a payload has a codec`() {
        val withoutCodec = OverlayCodecScan.hierarchiesWithoutCodec(OverlayCodecScan.productionSources)

        assertTrue(
            withoutCodec.isEmpty(),
            "these overlay hierarchies carry a payload but have no codec in the tree: " +
                "$withoutCodec. A payload-bearing variant without a codec is saved by the " +
                "name of its class, and comes back as no sheet.",
        )
    }

    /**
     * A codec in the tree is not a codec in use.
     *
     * The holder takes the codec as an argument, and a holder created without
     * one falls back to saving the sheet by the name of its class. So a
     * payload-bearing hierarchy whose holder forgot the codec is saved by class
     * name and comes back as no sheet — while every codec test still passes,
     * because the codec itself is fine.
     *
     * The gate reads the holder calls: every production call that creates a
     * holder of a payload-bearing hierarchy has to name that hierarchy's
     * codec.
     */
    @Test
    fun `every production holder of a payload hierarchy passes its codec`() {
        val withoutHolder = OverlayCodecScan.hierarchiesWithoutHolder(OverlayCodecScan.productionSources)
        val withoutCodec = OverlayCodecScan.holdersWithoutTheirCodec(OverlayCodecScan.productionSources)

        assertTrue(
            withoutHolder.isEmpty(),
            "these payload-bearing overlay hierarchies have no production holder call: " +
                "$withoutHolder. A hierarchy nobody holds is a hierarchy nothing restores.",
        )
        assertTrue(
            withoutCodec.isEmpty(),
            "these production holders of a payload-bearing hierarchy do not pass its codec: " +
                "$withoutCodec. A holder without a codec saves the sheet by the name of its " +
                "class, and it comes back as no sheet.",
        )
    }

    /**
     * A holder call that names no hierarchy cannot be checked.
     *
     * The gate reads the holder calls of a payload-bearing hierarchy and looks
     * at the codec they pass. A call that names no hierarchy — `rememberOverlayState()`
     * with the type left to the compiler — says nothing about what it holds, so
     * the gate cannot see whether it passes a codec. Left alone it is a hole: a
     * payload-bearing hierarchy held that way would be saved by the name of its
     * class and come back as no sheet, and every other gate would stay green.
     *
     * So the gate refuses it: a holder call has to name the hierarchy it holds.
     */
    @Test
    fun `every production holder call names the hierarchy it holds`() {
        val unnamed = OverlayCodecScan.unnamedHolderCalls(OverlayCodecScan.productionSources)

        assertTrue(
            unnamed.isEmpty(),
            "these production holder calls do not name the hierarchy they hold: " +
                "$unnamed. The gate cannot check what codec such a call passes, so a " +
                "payload-bearing hierarchy held that way would be saved by the name of " +
                "its class and come back as no sheet. Name the hierarchy: " +
                "rememberOverlayState<Hierarchy>(codec = ...).",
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

    @Test
    fun `the scan finds the overlay hierarchies the tree has`() {
        // The control for the second scan: the hierarchies it reads must not
        // be empty either, or the rule above passes over nothing.
        val hierarchies = OverlayCodecScan.overlayHierarchies(OverlayCodecScan.productionSources)

        assertTrue(
            hierarchies.isNotEmpty(),
            "no overlay hierarchy was found in the production sources — the scan is " +
                "measuring nothing",
        )
    }

    @Test
    fun `the scan finds the payload-bearing overlay hierarchies the tree has`() {
        val carrying = OverlayCodecScan.payloadCarryingHierarchies(OverlayCodecScan.productionSources)

        assertTrue(
            carrying.isNotEmpty(),
            "no payload-bearing overlay hierarchy was found in the production sources — " +
                "the scan is measuring nothing",
        )
    }

    /**
     * The hierarchies the production codecs serve, read from the declarations
     * themselves.
     *
     * A registration is a declaration, so prose that names a codec is
     * documentation and not a registration.
     */
    private fun registeredHierarchies(): Set<String> =
        OverlayCodecScan.codecsByHierarchy(OverlayCodecScan.productionSources).keys
}
