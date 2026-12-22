package com.singularity.mvi.consumer

import java.io.File

/** The visibility a declaration is published with. */
internal enum class Visibility {
    PUBLIC,
    INTERNAL,
    PRIVATE,
    PROTECTED,
}

/** What kind of declaration a keyword introduces. */
internal enum class DeclarationKind {
    FUNCTION,
    PROPERTY,
    TYPE,
}

/**
 * A top-level declaration, as the scan read it.
 *
 * [qualifiedName] is the package and the name — the identity of the
 * declaration, and the thing two declarations are compared by.
 */
internal data class Declaration(
    val name: String,
    val qualifiedName: String,
    val kind: DeclarationKind,
    val visibility: Visibility,
)

/** What the scan saw: the declarations it read, and the lines it could not. */
internal data class Scan(val declarations: List<Declaration>, val unreadable: List<String>)

/**
 * The scan that reads a published surface out of a source tree.
 *
 * The scan is not a Kotlin parser: it reads the shape of a declaration out of
 * the text written in front of it, and it fails when it cannot read a line
 * rather than reporting a surface smaller than the published one. It lives
 * here, apart from the test that states what it promises, so that both stay
 * readable.
 */
internal object ApiSurfaceScan {
    /** A top-level line, and the text the scan reads it by. */
    private data class TopLevel(val line: String, val text: String)

    // The package a file is written in — part of every name the scan reads.
    val PACKAGE = Regex("^package\\s+([\\w.]+)")

    // The keywords that start a declaration. They are the words the scan
    // matches, and they are also what tells the scan that a line DECLARES
    // something: a line that holds one of them and that the scan cannot
    // classify is a finding rather than a silence.
    const val DECLARATION_KEYWORDS = "class|interface|object|typealias|fun|val|var"

    // The modifiers in front of a declaration. They are captured, not just
    // consumed: the visibility of a top-level declaration is written there,
    // and a scan that cannot see it reports every declaration as public.
    //
    // `fun` is in the modifier list so that `fun interface Contract` reads as a
    // type. Without it the line does not match at all, and a public `fun
    // interface` would slip past the check unnoticed.
    const val MODIFIERS =
        "public|internal|private|expect|actual|abstract|sealed|data|value|open|enum|" +
            "annotation|inline|external|operator|infix|suspend|const|lateinit|override|" +
            "tailrec|final|fun"

    // The optional receiver group is what makes an extension read by its
    // declared name: `fun CoroutineScope.foo()` is `foo`, not `CoroutineScope`.
    // The keyword group is what tells a type from a function and a property.
    val TOP_LEVEL =
        Regex(
            "^((?:(?:$MODIFIERS)\\s+)*)" +
                "($DECLARATION_KEYWORDS)\\s+" +
                "(?:<[^>]*>\\s*)?" +
                "(?:([A-Za-z_][A-Za-z0-9_.]*)\\s*\\.\\s*)?" +
                "([A-Za-z_][A-Za-z0-9_]*)",
        )

    /**
     * A line that holds nothing but modifiers.
     *
     * It is the modifier of the declaration below it — one declaration
     * written on two lines, which the scan reads as one.
     */
    val MODIFIER_ONLY = Regex("^(?:$MODIFIERS)(?:\\s+(?:$MODIFIERS))*$")

    /** A line that holds a declaration keyword is a line that declares something. */
    val DECLARATION_KEYWORD = Regex("\\b(?:$DECLARATION_KEYWORDS)\\b")

    /**
     * An annotation in front of a declaration: `@Name`, `@Name(args)` and
     * `@file:Name(args)` — the last one is a file annotation, whose argument
     * follows the use-site target.
     */
    val ANNOTATION = Regex("^@\\w+(?::\\w+)?(?:\\s*\\((?:[^()]|\\([^()]*\\))*\\))?\\s*")

    /** The lines that say nothing about the published surface. */
    val NOISE_PREFIXES = listOf("//", "/*", "*", "package ", "import ")

    val MEMBER =
        Regex(
            "^\\s+(?:(public|protected|private|internal)\\s+)?" +
                "(?:(?:suspend|inline|override|open|final|abstract|operator|const|lateinit|" +
                "external|expect|actual|value|data|tailrec)\\s+)*" +
                "(fun|val|var)\\s+([A-Za-z_][A-Za-z0-9_]*)",
        )

    /**
     * The scan of a piece of source: what it read, and what it could not.
     *
     * The scan reads the TOP level — a declaration that starts a line. A member
     * is indented, and a member is outside the reach of this scan.
     *
     * Five things make the scan read more than a plain keyword match would:
     *
     * - an annotation in front of a declaration is not a declaration
     *   (`@JvmName("specialName") fun specialName()` declares `specialName`);
     * - a modifier on a line of its own still writes the visibility of the
     *   declaration below it (`internal` and `fun hidden()` are one
     *   declaration written on two lines);
     * - a line can hold more than one declaration, separated by semicolons
     *   (`public val a = 1; public val b = 2` declares two);
     * - the package of the file is part of every name the scan reads, because
     *   the package is part of a declaration's identity;
     * - a line that declares something and that the scan cannot classify is
     *   reported rather than skipped.
     */
    fun scan(lines: List<String>): Scan {
        val declarations = mutableListOf<Declaration>()
        val unreadable = mutableListOf<String>()
        val packageName = packageOf(lines)
        var pendingModifiers = ""

        for (top in lines.mapNotNull { line -> topLevelOf(line) }) {
            if (MODIFIER_ONLY.matches(top.text)) {
                pendingModifiers = joined(pendingModifiers, top.text)
                continue
            }

            // A line can hold more than one declaration: `public val a = 1; public
            // val b = 2` declares two. The scan reads each of them, so that a
            // declaration written after a semicolon is published all the same.
            //
            // A modifier on a line of its own belongs to the declaration below it
            // — the first one. The ones after it carry their own visibility, or
            // Kotlin's default.
            val segments =
                splitDeclarations(top.text).mapIndexed { index, segment ->
                    if (index == 0) joined(pendingModifiers, segment) else segment
                }
            pendingModifiers = ""
            var unreadableLine = false

            segments.forEach { segment ->
                // The code of the segment, with the prose masked out: a keyword in a
                // string or in a comment declares nothing.
                val text = maskNonCode(stripLeadingAnnotations(segment))
                val match = TOP_LEVEL.find(text)

                if (match != null) {
                    val name = match.groupValues[4]
                    declarations +=
                        Declaration(
                            name = name,
                            qualifiedName = qualifiedName(packageName, name),
                            kind = kindOf(match.groupValues[2]),
                            visibility = visibilityOf(match.groupValues[1]),
                        )
                } else if (DECLARATION_KEYWORD.containsMatchIn(text)) {
                    unreadableLine = true
                }
            }

            if (unreadableLine) unreadable += top.line
        }

        return Scan(declarations, unreadable)
    }

    /**
     * The package a piece of source is written in.
     *
     * The package is part of a declaration's identity: without it, two types that
     * share a simple name are one entry, and an undocumented public type hides
     * behind a documented one.
     */
    private fun packageOf(lines: List<String>): String =
        lines.firstNotNullOfOrNull { line -> PACKAGE.find(line)?.groupValues?.get(1) }.orEmpty()

    /** The name a declaration is published under: its package and its name. */
    private fun qualifiedName(
        packageName: String,
        name: String,
    ): String = if (packageName.isEmpty()) name else "$packageName.$name"

    /** What kind of declaration a keyword introduces. */
    private fun kindOf(keyword: String): DeclarationKind =
        when (keyword) {
            "class", "interface", "object", "typealias" -> DeclarationKind.TYPE
            "fun" -> DeclarationKind.FUNCTION
            else -> DeclarationKind.PROPERTY
        }

    /**
     * The line with the annotations in front of it removed.
     *
     * An annotation is not a declaration: `@JvmName("specialName") fun
     * specialName()` declares `specialName`, and a scan that stops at the
     * annotation reports a surface smaller than the published one.
     */
    private fun stripLeadingAnnotations(line: String): String {
        var rest = line.trimStart()
        while (rest.startsWith("@")) {
            val stripped = rest.replaceFirst(ANNOTATION, "")
            if (stripped == rest) break
            rest = stripped
        }
        return rest
    }

    /**
     * A top-level line, and the text the scan reads it by — or null when the
     * line declares nothing.
     *
     * A line that starts with a space is a member, and a member is outside the
     * reach of this scan. A comment, a package directive and an import say
     * nothing about the published surface, and neither does a line that holds
     * nothing but an annotation.
     */
    private fun topLevelOf(line: String): TopLevel? {
        val text = stripLeadingAnnotations(line).trim()
        val indented = line.isEmpty() || line[0].isWhitespace()
        val noise = NOISE_PREFIXES.any { prefix -> text.startsWith(prefix) }
        return if (indented || text.isEmpty() || noise) null else TopLevel(line, text)
    }

    /** The two halves of a declaration written on two lines, as one. */
    private fun joined(
        head: String,
        tail: String,
    ): String =
        listOf(head, tail)
            .filter { it.isNotEmpty() }
            .joinToString(" ")

    /**
     * The declarations a line holds, one per segment.
     *
     * Kotlin allows several declarations on one line, separated by semicolons:
     * `public val published = 1; public val undocumented = 2` declares two. A
     * scan that reads one declaration per line reads the first and misses the
     * second, and a declaration it missed is published all the same.
     *
     * A semicolon that is inside a string, inside a character literal or inside a
     * comment does not separate anything, so the split is made on the masked
     * text — the text with everything that is not code blanked out. The mask
     * keeps the length of the original, so the positions still line up.
     */
    private fun splitDeclarations(text: String): List<String> {
        val masked = maskNonCode(text)
        val segments = mutableListOf<String>()
        var start = 0

        masked.forEachIndexed { index, character ->
            if (character == ';') {
                segments += text.substring(start, index)
                start = index + 1
            }
        }
        segments += text.substring(start)

        return segments.map { it.trim() }.filter { it.isNotEmpty() }
    }

    /**
     * The text with everything that is not code blanked out.
     *
     * A keyword inside a string, inside a character literal or inside a comment
     * declares nothing: `val sep = "; public val sneaky = 1"` declares `sep`,
     * and a comment that names a class declares nothing at all. The mask
     * replaces the contents of literals and of comments with spaces, so that
     * the length and the positions of the text that IS code do not change.
     */
    private fun maskNonCode(text: String): String {
        val masked = StringBuilder(text.length)
        var index = 0

        while (index < text.length) {
            val character = text[index]
            val next = text.getOrNull(index + 1)

            when {
                character == '"' -> {
                    val end = endOfLiteral(text, index, '"')
                    masked.append(" ".repeat(end - index))
                    index = end
                }

                character == '\'' -> {
                    val end = endOfLiteral(text, index, '\'')
                    masked.append(" ".repeat(end - index))
                    index = end
                }

                character == '/' && next == '/' -> {
                    val end = text.indexOf('\n', index).let { if (it < 0) text.length else it }
                    masked.append(" ".repeat(end - index))
                    index = end
                }

                character == '/' && next == '*' -> {
                    val end = text.indexOf("*/", index + 2).let { if (it < 0) text.length else it + 2 }
                    masked.append(" ".repeat(end - index))
                    index = end
                }

                else -> {
                    masked.append(character)
                    index++
                }
            }
        }

        return masked.toString()
    }

    /**
     * Where a quoted literal ends, escapes included.
     *
     * A raw string (`"""…"""`) ends at its closing three quotes. Any other
     * literal ends at the next quote that is not escaped.
     */
    private fun endOfLiteral(
        text: String,
        start: Int,
        quote: Char,
    ): Int =
        if (quote == '"' && text.startsWith("\"\"\"", start)) {
            rawStringEnd(text, start)
        } else {
            quotedEnd(text, start, quote)
        }

    /** Where a raw string ends — at its closing three quotes, or at the end of the text. */
    private fun rawStringEnd(
        text: String,
        start: Int,
    ): Int {
        val end = text.indexOf("\"\"\"", start + 3)
        return if (end < 0) text.length else end + 3
    }

    /**
     * Where an ordinary literal ends.
     *
     * It ends at the next quote that is not escaped. An unterminated literal
     * ends at the end of the text — or at the end of the line, for a string,
     * so that a stray quote does not mask the rest of the file.
     */
    private fun quotedEnd(
        text: String,
        start: Int,
        quote: Char,
    ): Int {
        var index = start + 1
        var end = text.length

        while (index < text.length) {
            val character = text[index]
            when {
                character == '\\' -> {
                    index += 2
                }

                character == quote -> {
                    end = index + 1
                    index = text.length
                }

                character == '\n' && quote == '"' -> {
                    end = index
                    index = text.length
                }

                else -> {
                    index++
                }
            }
        }

        return end
    }

    /**
     * Every member declaration of one file, with its visibility.
     *
     * A member is an indented declaration. A declaration with no visibility modifier
     * is public — Kotlin's default — unless it overrides a member whose own
     * visibility was narrower, which is the case for `onCleared` and the reason the
     * check below looks at names rather than at every member.
     */
    fun memberDeclarations(file: File): List<Declaration> {
        val lines = file.readLines()
        val packageName = packageOf(lines)

        return lines.flatMap { line ->
            splitDeclarations(line).mapNotNull { segment ->
                // The member pattern is anchored at the start of an indented line,
                // and the segment lost the indent when it was trimmed.
                val match = MEMBER.find(" " + maskNonCode(segment)) ?: return@mapNotNull null
                val visibility =
                    match.groupValues[1]
                        .takeIf { it.isNotBlank() }
                        ?.let { Visibility.valueOf(it.uppercase()) }
                        ?: Visibility.PUBLIC
                val name = match.groupValues[3]
                Declaration(
                    name = name,
                    qualifiedName = qualifiedName(packageName, name),
                    kind = kindOf(match.groupValues[2]),
                    visibility = visibility,
                )
            }
        }
    }

    private fun visibilityOf(modifiers: String): Visibility =
        when {
            modifiers.contains("internal") -> Visibility.INTERNAL
            modifiers.contains("private") -> Visibility.PRIVATE
            modifiers.contains("protected") -> Visibility.PROTECTED
            else -> Visibility.PUBLIC
        }
}
