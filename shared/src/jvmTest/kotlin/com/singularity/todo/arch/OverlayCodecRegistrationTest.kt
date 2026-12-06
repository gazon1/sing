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

    /**
     * The same rule, read from the sources rather than from the inventory.
     *
     * A hierarchy nobody named is a hierarchy nobody checks, so the
     * payload-bearing hierarchies are found where they live: in the
     * production declarations. A hierarchy the app holds as an overlay, with
     * a variant that carries fields, needs a codec — whether or not anybody
     * wrote it down.
     */
    @Test
    fun `every overlay hierarchy that carries a payload has a codec`() {
        val registered = registeredHierarchies()
        val carrying = payloadCarryingHierarchies()

        val withoutCodec = carrying.filterNot { it in registered }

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
        val codecs = codecsByHierarchy()
        val carrying = payloadCarryingHierarchies()

        val withoutHolder = carrying.filter { holderCalls(it).isEmpty() }
        val withoutCodec =
            carrying.flatMap { hierarchy ->
                val codec = codecs[hierarchy] ?: return@flatMap emptyList()
                holderCalls(hierarchy)
                    .filterNot { codec in it.arguments }
                    .map { hierarchy + " in " + it.file }
            }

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
        val unnamed =
            SourceScan.productionSources.flatMap { source ->
                UNNAMED_HOLDER_CALL.findAll(source.text).mapNotNull { match ->
                    // The declaration of the factory itself is not a call.
                    val before = source.text.substring(0, match.range.first).trimEnd()
                    if (FACTORY_DECLARATION.containsMatchIn(before)) return@mapNotNull null
                    source.file.name
                }
            }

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
        val hierarchies = overlayHierarchies()

        assertTrue(
            hierarchies.isNotEmpty(),
            "no overlay hierarchy was found in the production sources — the scan is " +
                "measuring nothing",
        )
    }

    @Test
    fun `the scan finds the payload-bearing overlay hierarchies the tree has`() {
        val carrying = payloadCarryingHierarchies()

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
     * The comments are stripped before the text is read, so prose that names a
     * codec is documentation and not a registration.
     */
    private fun registeredHierarchies(): Set<String> = codecsByHierarchy().keys

    /**
     * The codec each hierarchy is served by, by the name of the codec.
     *
     * The declaration says both: the object that implements the codec, and the
     * hierarchy it serves. The name matters too — it is what the holder's call
     * has to name for the codec to be in use.
     */
    private fun codecsByHierarchy(): Map<String, String> =
        SourceScan.productionSources
            .flatMap { source ->
                CODEC_REGISTRATION.findAll(source.text).map { it.groupValues[2] to it.groupValues[1] }
            }.toMap()

    /**
     * Every production call that creates a holder of [hierarchy].
     *
     * The call is found by the type argument it names, and the arguments are
     * read to the matching parenthesis — so what is checked is what the call
     * really passes, not what the line looks like.
     */
    private fun holderCalls(hierarchy: String): List<HolderCall> =
        SourceScan.productionSources
            .flatMap { source ->
                HOLDER_CALL
                    .findAll(source.text)
                    .filter { it.groupValues[1] == hierarchy }
                    .mapNotNull { match ->
                        val close = SourceScan.closingParen(source.text, match.range.last)
                        if (close < 0) return@mapNotNull null
                        HolderCall(source.file.name, source.text.substring(match.range.last + 1, close))
                    }
            }.toList()

    /** One production holder call: the file it is in, and its arguments. */
    private data class HolderCall(val file: String, val arguments: String)

    /**
     * The hierarchies the app holds as overlays.
     *
     * A hierarchy is held when it is the type argument of the holder, and it is
     * a hierarchy when the sources declare it sealed. The holder's own type
     * parameter is not sealed, so it does not pass.
     */
    private fun overlayHierarchies(): Set<String> {
        val sealed = mutableSetOf<String>()
        val held = mutableSetOf<String>()

        SourceScan.productionSources.forEach { source ->
            sealed += SEALED_DECLARATION.findAll(source.text).map { it.groupValues[1] }
            held += HELD_AS_OVERLAY.findAll(source.text).map { it.groupValues[1] }
        }

        return held intersect sealed
    }

    /**
     * The overlay hierarchies whose variants carry a payload.
     *
     * A variant carries a payload when it is a class with fields. A `data object`
     * has no fields, so the variant that comes back by the name of its class is
     * the whole of it — and needs no codec.
     */
    private fun payloadCarryingHierarchies(): Set<String> =
        overlayHierarchies()
            .filterTo(mutableSetOf()) { hierarchy ->
                declarations.any { declaration ->
                    hierarchy in declaration.supertypes && declaration.carriesPayload
                }
            }

    /**
     * Every class declaration in the production sources, with the supertypes
     * it declares and whether it carries a payload.
     */
    private val declarations: List<Declaration> by lazy {
        SourceScan.productionSources.flatMap { source -> declarationsIn(source.text) }
    }

    /**
     * The declarations of one source, read as text.
     *
     * A declaration is a class or an object at the start of a line, with its
     * modifiers in front of it. The supertypes are what follows the colon; the
     * payload is the primary constructor's parameter list, if there is one.
     */
    private fun declarationsIn(source: String): List<Declaration> =
        DECLARATION
            .findAll(source)
            .mapNotNull { match ->
                val name = match.groupValues[1]
                var index = skipSpaces(source, match.range.last + 1)
                var carriesPayload = false

                if (index < source.length && source[index] == '(') {
                    val close = SourceScan.closingParen(source, index)
                    if (close < 0) return@mapNotNull null
                    carriesPayload = source.substring(index + 1, close).isNotBlank()
                    index = skipSpaces(source, close + 1)
                }

                if (index >= source.length || source[index] != ':') return@mapNotNull null

                var end = index
                while (end < source.length && source[end] != '{' && source[end] != '\n') end++

                val supertypes =
                    source
                        .substring(index + 1, end)
                        .split(',')
                        .map {
                            it
                                .trim()
                                .substringBefore('<')
                                .substringBefore('(')
                                .trim()
                        }.filter { it.isNotEmpty() }
                        .toSet()

                Declaration(name, carriesPayload, supertypes)
            }.toList()

    /** The index of the next character that is not a space or a tab. */
    private fun skipSpaces(
        source: String,
        index: Int,
    ): Int {
        var i = index
        while (i < source.length && (source[i] == ' ' || source[i] == '\t')) i++
        return i
    }

    /**
     * One class declaration: its name, whether it carries a payload, and the
     * supertypes it declares.
     */
    private data class Declaration(val name: String, val carriesPayload: Boolean, val supertypes: Set<String>)

    private companion object {
        /** A declaration that implements the codec interface for one hierarchy. */
        val CODEC_REGISTRATION = Regex("""\b(?:object|class)\s+(\w+)\s*:\s*OverlayCodec<(\w+)>""")

        /** A production call that creates a holder of a named hierarchy. */
        val HOLDER_CALL = Regex("""\brememberOverlayState<(\w+)>\s*\(""")

        /** A production call that creates a holder without naming its hierarchy. */
        val UNNAMED_HOLDER_CALL = Regex("""\brememberOverlayState\s*\(""")

        /** The end of the declaration of the holder factory, which is not a call. */
        val FACTORY_DECLARATION = Regex("""fun\s+(?:<[^>]*>\s*)?$""")

        /** A sealed hierarchy of overlay variants. */
        val SEALED_DECLARATION =
            Regex("""(?m)^[ \t]*(?:(?:public|private|internal|protected)\s+)*sealed\s+(?:class|interface)\s+(\w+)""")

        /** A hierarchy held as an overlay: the type argument of the holder. */
        val HELD_AS_OVERLAY = Regex("""\b(?:OverlayState|rememberOverlayState)<(\w+)>""")

        /** A class or object declaration, with its modifiers in front of it. */
        val DECLARATION =
            Regex(
                """(?m)^[ \t]*(?:(?:public|private|internal|protected|expect|actual|abstract|open|final|sealed|data|value|inline|external)\s+)*(?:class|object|interface)\s+(\w+)""",
            )
    }
}
