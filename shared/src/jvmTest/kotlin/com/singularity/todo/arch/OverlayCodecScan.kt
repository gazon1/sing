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
 * - a payload-bearing hierarchy nobody holds — a hierarchy nothing restores.
 *   The candidates for that rule are not taken from the holder calls: a rule
 *   whose candidates are the things it looks for cannot find one of them;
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
     * The hierarchies the tree treats as overlays.
     *
     * A hierarchy is held when it is the type argument of the holder, and it is
     * a hierarchy when the sources declare it sealed. The holder's own type
     * parameter is not sealed, so it does not pass.
     *
     * A hierarchy with a codec is an overlay hierarchy even when nobody holds
     * it: the codec says the tree saved that hierarchy as an overlay, so a
     * hierarchy the codec serves but no holder holds is a defect the gate has
     * to be able to report. The candidates are therefore not taken from the
     * holder calls — a rule whose candidates are the things it is looking
     * for can never find one.
     */
    fun overlayHierarchies(sources: List<SourceScan.StrippedSource>): Set<String> {
        val sealed = mutableSetOf<String>()
        val held = mutableSetOf<String>()

        sources.forEach { source ->
            sealed += SEALED_DECLARATION.findAll(source.text).map { it.groupValues[1] }
            held += HELD_AS_OVERLAY.findAll(source.text).map { it.groupValues[1] }
        }

        val served = codecsByHierarchy(sources).keys

        return (held union served) intersect sealed
    }

    /**
     * The overlay hierarchies whose variants carry a payload.
     *
     * A variant carries a payload when it is a class with fields. The fields are
     * the parameters of the primary constructor and the properties of the class
     * body — both are fields of the variant. A `data object` has no fields,
     * so the variant that comes back by the name of its class is the whole of
     * it — and needs no codec.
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
     * payload is the primary constructor's parameter list, if there is one, or
     * a property of the class body.
     *
     * The text is read with the literals blanked out, so a brace inside a
     * string is not a brace of the file, and a default argument cannot end
     * the header early.
     */
    private fun declarationsIn(source: String): List<Declaration> {
        val code = KotlinText.stripCode(source)
        val matches = DECLARATION.findAll(code).toList()
        return matches.mapIndexedNotNull { index, match ->
            val name = match.groupValues[2]
            val limit = matches.getOrNull(index + 1)?.range?.first ?: code.length
            var at = skipSpaces(code, match.range.last + 1)
            var carriesPayload = false

            if (at < code.length && code[at] == '(') {
                val close = SourceScan.closingParen(code, at)
                if (close < 0) return@mapIndexedNotNull null
                carriesPayload = code.substring(at + 1, close).isNotBlank()
                at = skipSpaces(code, close + 1)
            }

            val header = headerOf(code, at, limit)
            val supertypes =
                if (':' in header.text) {
                    header.text
                        .substringAfter(':')
                        .split(',')
                        .map {
                            it
                                .trim()
                                .substringBefore('<')
                                .substringBefore('(')
                                .trim()
                        }.filter { it.isNotEmpty() }
                        .toSet()
                } else {
                    emptySet()
                }

            val body = classBody(code, header.end)
            if (body != null && bodyCarriesPayload(body)) carriesPayload = true

            Declaration(name, carriesPayload, supertypes)
        }
    }

    /**
     * The header of a declaration: what follows its name, up to the body.
     *
     * The header ends at the brace that opens the body, or at the end of the
     * line when the declaration has no body. A header continues on the next
     * line only when the line ends with a colon or a comma — a supertype
     * list split over two lines.
     */
    private fun headerOf(
        code: String,
        from: Int,
        limit: Int,
    ): Header {
        var end = from
        var lineStart = from
        while (end < limit && !headerEndsAt(code, end, lineStart)) {
            if (code[end] == '\n') lineStart = end + 1
            end++
        }
        return Header(code.substring(from, end), end)
    }

    /**
     * Whether the header of a declaration ends at [index].
     *
     * It ends at the brace that opens the body, and at the end of a line that
     * does not continue the header.
     */
    private fun headerEndsAt(
        code: String,
        index: Int,
        lineStart: Int,
    ): Boolean {
        if (code[index] == '{') return true
        if (code[index] != '\n') return false
        val line = code.substring(lineStart, index).trimEnd()
        return !line.endsWith(":") && !line.endsWith(",")
    }

    /** The text of a declaration's header, and where the header ends. */
    private data class Header(val text: String, val end: Int)

    /** The text of the class body that starts at [open], braces balanced. */
    private fun classBody(
        code: String,
        open: Int,
    ): String? {
        if (open < 0 || open >= code.length || code[open] != '{') return null
        var depth = 0
        var index = open
        while (index < code.length) {
            when (code[index]) {
                '{' -> {
                    depth++
                }

                '}' -> {
                    depth--
                    if (depth == 0) return code.substring(open + 1, index)
                }
            }
            index++
        }
        return null
    }

    /**
     * Whether the body of a class carries a payload of its own.
     *
     * A property of the class body is a field of the variant, exactly as a
     * parameter of the primary constructor is: the variant that comes back by
     * the name of its class would come back without it.
     *
     * A property that is computed rather than stored does not count — there
     * is no field behind it. And a property that is not a property of the class
     * — one inside a function of the class, or inside a nested class — is not a
     * field of the variant either, so only the properties of the body's own
     * level are read.
     */
    private fun bodyCarriesPayload(body: String): Boolean {
        val depths = codeLineDepths(body)
        val lines = body.lines()
        return lines.indices.any { index -> isStoredProperty(lines[index], depths.getOrNull(index)) }
    }

    /**
     * Whether one line of a class body declares a property of the class.
     *
     * The line has to be a line of the body's own level, and it has to be a
     * property and not a nested declaration.
     */
    private fun isStoredProperty(
        line: String,
        depth: Int?,
    ): Boolean {
        val match =
            when {
                depth != 0 -> null
                line.contains('{') || line.contains('}') -> null
                NESTED_DECLARATION.containsMatchIn(line) -> null
                else -> STORED_PROPERTY.find(line)
            }
        val type = match?.groupValues?.get(2).orEmpty()
        val computed = type.contains("get(") || type.contains("set(")
        return match != null && !computed
    }

    /** The brace depth at the end of each line of [code], one entry per line. */
    private fun codeLineDepths(code: String): IntArray {
        val depths = IntArray(code.count { it == '\n' } + 1)
        var depth = 0
        var line = 0
        for (ch in code) {
            when (ch) {
                '{' -> depth++
                '}' -> depth--
                '\n' -> depths[line++] = depth
            }
        }
        depths[line] = depth
        return depths
    }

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
            """(?m)^[ \t]*(?:(?:public|private|internal|protected|expect|actual|abstract|open|final|sealed|data|value|inline|external)\s+)*(class|object|interface)\s+(\w+)""",
        )

    /**
     * A property that holds a value of its own: `val id: String = ""`.
     *
     * The type is read as well, because a computed property stores nothing:
     * `val id: String get() = ""` has no field behind it.
     */
    private val STORED_PROPERTY = Regex("""\b(?:val|var)\s+(\w+)\s*(?::([^=]*?))?=""")

    /** A declaration nested in the body of another class. */
    private val NESTED_DECLARATION = Regex("""\b(?:class|object|interface)\s+\w+""")
}
