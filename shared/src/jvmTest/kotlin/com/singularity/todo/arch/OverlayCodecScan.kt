package com.singularity.todo.arch

/**
 * The reading of the Kotlin sources behind the overlay codec gates.
 *
 * ## Why the reading is a thing of its own
 *
 * The gate that uses this reads the production tree and reports the defects
 * it finds there. A rule that is only ever pointed at the tree cannot show
 * that it finds anything at all: a parser that matches nothing reports green,
 * and the tree is the one corpus the rule is allowed to see.
 *
 * So the reading takes the sources it is given. The gate hands it the
 * production sources; the fixtures hand it sources with a defect written into
 * them, and say that the defect is found.
 *
 * ## What the rules are
 *
 * - a payload-bearing overlay hierarchy with no codec — the variant comes back
 *   by the name of its class, and comes back as no sheet;
 * - a production holder of such a hierarchy that does not pass its codec —
 *   the same outcome, one step further out;
 * - a payload-bearing hierarchy nobody holds — a hierarchy nothing restores;
 * - a holder call that names no hierarchy — the gate cannot check what codec
 *   such a call passes, so it refuses the call rather than skipping it.
 */
internal object OverlayCodecScan {
    /**
     * The codec each hierarchy is served by, by the name of the codec.
     *
     * The declaration says both: the object that implements the codec, and the
     * hierarchy it serves. The name matters too — it is what the holder's call
     * has to name for the codec to be in use.
     */
    fun codecsByHierarchy(sources: List<SourceScan.StrippedSource>): Map<String, String> =
        sources
            .flatMap { source ->
                CODEC_REGISTRATION.findAll(source.text).map { it.groupValues[2] to it.groupValues[1] }
            }.toMap()

    /**
     * Every call that creates a holder of [hierarchy].
     *
     * The call is found by the type argument it names, and the arguments are
     * read to the matching parenthesis — so what is checked is what the call
     * really passes, not what the line looks like.
     */
    fun holderCalls(
        sources: List<SourceScan.StrippedSource>,
        hierarchy: String,
    ): List<HolderCall> =
        sources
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

    /** One holder call: the file it is in, and its arguments. */
    data class HolderCall(val file: String, val arguments: String)

    /**
     * The hierarchies the app holds as overlays.
     *
     * A hierarchy is held when it is the type argument of the holder, and it is
     * a hierarchy when the sources declare it sealed. The holder's own type
     * parameter is not sealed, so it does not pass.
     */
    fun overlayHierarchies(sources: List<SourceScan.StrippedSource>): Set<String> {
        val sealed = mutableSetOf<String>()
        val held = mutableSetOf<String>()

        sources.forEach { source ->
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
    fun payloadCarryingHierarchies(sources: List<SourceScan.StrippedSource>): Set<String> {
        val declarations = declarations(sources)
        return overlayHierarchies(sources)
            .filterTo(mutableSetOf()) { hierarchy ->
                declarations.any { declaration ->
                    hierarchy in declaration.supertypes && declaration.carriesPayload
                }
            }
    }

    /** Every class declaration in the sources, with the supertypes it declares. */
    fun declarations(sources: List<SourceScan.StrippedSource>): List<Declaration> =
        sources.flatMap { source -> declarationsIn(source.text) }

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
    data class Declaration(val name: String, val carriesPayload: Boolean, val supertypes: Set<String>)

    /** The payload-bearing hierarchies that have no codec. */
    fun hierarchiesWithoutCodec(sources: List<SourceScan.StrippedSource>): Set<String> {
        val registered = codecsByHierarchy(sources)
        return payloadCarryingHierarchies(sources).filterNot { it in registered }.toSet()
    }

    /** The payload-bearing hierarchies nobody holds. */
    fun hierarchiesWithoutHolder(sources: List<SourceScan.StrippedSource>): Set<String> =
        payloadCarryingHierarchies(sources)
            .filter { hierarchy -> holderCalls(sources, hierarchy).isEmpty() }
            .toSet()

    /** The holders of a payload-bearing hierarchy that do not pass its codec. */
    fun holdersWithoutTheirCodec(sources: List<SourceScan.StrippedSource>): List<String> {
        val codecs = codecsByHierarchy(sources)
        return payloadCarryingHierarchies(sources)
            .flatMap { hierarchy ->
                val codec = codecs[hierarchy] ?: return@flatMap emptyList()
                holderCalls(sources, hierarchy)
                    .filterNot { codec in it.arguments }
                    .map { hierarchy + " in " + it.file }
            }
    }

    /**
     * The holder calls that name no hierarchy.
     *
     * The declaration of the factory itself is not a call, and is left out.
     */
    fun unnamedHolderCalls(sources: List<SourceScan.StrippedSource>): List<String> =
        sources.flatMap { source ->
            UNNAMED_HOLDER_CALL.findAll(source.text).mapNotNull { match ->
                // The declaration of the factory itself is not a call.
                val before = source.text.substring(0, match.range.first).trimEnd()
                if (FACTORY_DECLARATION.containsMatchIn(before)) return@mapNotNull null
                source.file.name
            }
        }

    /** A declaration that implements the codec interface for one hierarchy. */
    private val CODEC_REGISTRATION = Regex("""\b(?:object|class)\s+(\w+)\s*:\s*OverlayCodec<(\w+)>""")

    /** A call that creates a holder of a named hierarchy. */
    private val HOLDER_CALL = Regex("""\brememberOverlayState<(\w+)>\s*\(""")

    /** A call that creates a holder without naming its hierarchy. */
    private val UNNAMED_HOLDER_CALL = Regex("""\brememberOverlayState\s*\(""")

    /** The end of the declaration of the holder factory, which is not a call. */
    private val FACTORY_DECLARATION = Regex("""fun\s+(?:<[^>]*>\s*)?$""")

    /** A sealed hierarchy of overlay variants. */
    private val SEALED_DECLARATION =
        Regex("""(?m)^[ \t]*(?:(?:public|private|internal|protected)\s+)*sealed\s+(?:class|interface)\s+(\w+)""")

    /** A hierarchy held as an overlay: the type argument of the holder. */
    private val HELD_AS_OVERLAY = Regex("""\b(?:OverlayState|rememberOverlayState)<(\w+)>""")

    /** A class or object declaration, with its modifiers in front of it. */
    private val DECLARATION =
        Regex(
            """(?m)^[ \t]*(?:(?:public|private|internal|protected|expect|actual|abstract|open|final|sealed|data|value|inline|external)\s+)*(?:class|object|interface)\s+(\w+)""",
        )
}
