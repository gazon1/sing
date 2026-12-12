package com.singularity.todo.arch

/**
 * A small Kotlin lexer: it reads a source file and leaves only its code.
 *
 * ## Why a gate needs one
 *
 * A rule that watches for the editor library has to tell code from prose. A
 * KDoc that names the library is not a use of it, and a URL in a string is not
 * a use of it either — but a rule that removes comments with a regular
 * expression gets that wrong: a double slash inside a URL looks like the start
 * of a comment, the rest of the line is dropped, and whatever follows it on the
 * next line — a fully qualified use of the library — is never seen.
 *
 * So the removal is done by a scanner that knows the language: line comments,
 * block comments (which nest in Kotlin), string literals, raw strings, char
 * literals, and the code inside a string template.
 *
 * What comes out is code, and only code can name a type.
 */
internal object KotlinSourceScanner {
    /**
     * The code of [source], with its comments and its string literals removed.
     *
     * The string literals are removed whole, escape sequences included: a name
     * that appears in a string is a piece of text, not a reference to a type.
     * The code inside a string template is kept — it is code, and it can name a
     * type just as well as any other code can.
     */
    fun codeOnly(source: String): String = Scanner(source).scan()
}

private class Scanner(private val source: String) {
    private val out = StringBuilder(source.length)
    private val stack = ArrayDeque<Mode>()
    private var mode = Mode(Kind.CODE)
    private var index = 0

    fun scan(): String {
        while (index < source.length) {
            when (mode.kind) {
                Kind.CODE -> scanCode()
                Kind.LINE_COMMENT -> scanLineComment()
                Kind.BLOCK_COMMENT -> scanBlockComment()
                Kind.STRING -> scanString()
                Kind.RAW_STRING -> scanRawString()
                Kind.CHAR -> scanChar()
                Kind.TEMPLATE -> scanTemplate()
            }
        }
        return out.toString()
    }

    private fun scanCode() {
        val char = source[index]
        when {
            char == SLASH && source.startsWith(SLASH_SLASH, index) -> {
                out.append("  ")
                index += 2
                mode = Mode(Kind.LINE_COMMENT)
            }

            char == SLASH && source.startsWith(SLASH_STAR, index) -> {
                out.append("  ")
                index += 2
                mode = Mode(Kind.BLOCK_COMMENT, blockDepth = 1)
            }

            char == QUOTE && source.startsWith(TRIPLE_QUOTE, index) -> {
                out.append("   ")
                index += 3
                mode = Mode(Kind.RAW_STRING)
            }

            char == QUOTE -> {
                out.append(' ')
                index++
                mode = Mode(Kind.STRING)
            }

            char == SINGLE_QUOTE -> {
                out.append(' ')
                index++
                mode = Mode(Kind.CHAR)
            }

            char == DOLLAR && source.getOrNull(index + 1) == OPEN_BRACE -> {
                out.append("  ")
                index += 2
                mode = Mode(Kind.TEMPLATE)
            }

            else -> {
                out.append(char)
                index++
            }
        }
    }

    private fun scanLineComment() {
        val char = source[index]
        if (char == '\n') {
            out.append('\n')
            // The mode the comment was entered from: the code at the top level,
            // or the template the comment sits inside. A comment in a template's
            // expression must not end the template — the expression goes on.
            mode = if (stack.isNotEmpty()) stack.removeLast() else Mode(Kind.CODE)
        } else {
            out.append(' ')
        }
        index++
    }

    private fun scanBlockComment() {
        val char = source[index]
        when {
            char == SLASH && source.startsWith(SLASH_STAR, index) -> {
                out.append("  ")
                index += 2
                mode = mode.copy(blockDepth = mode.blockDepth + 1)
            }

            char == STAR && source.startsWith(STAR_SLASH, index) -> {
                out.append("  ")
                index += 2
                val depth = mode.blockDepth - 1
                // The mode the comment was entered from: the code at the top
                // level, or the template the comment sits inside.
                mode =
                    when {
                        depth > 0 -> mode.copy(blockDepth = depth)
                        stack.isNotEmpty() -> stack.removeLast()
                        else -> Mode(Kind.CODE)
                    }
            }

            else -> {
                out.append(if (char == '\n') '\n' else ' ')
                index++
            }
        }
    }

    private fun scanString() {
        val char = source[index]
        when {
            char == BACKSLASH -> {
                out.append("  ")
                index += 2
            }

            char == QUOTE -> {
                out.append(' ')
                index++
                // The mode the string was entered from: the code at the top
                // level, or the template the string sits inside. A string inside
                // a template's expression closes back into the template — the
                // expression goes on after it.
                mode = if (stack.isNotEmpty()) stack.removeLast() else Mode(Kind.CODE)
            }

            char == DOLLAR && source.getOrNull(index + 1) == OPEN_BRACE -> {
                out.append("  ")
                index += 2
                stack.addLast(mode)
                mode = Mode(Kind.TEMPLATE)
            }

            else -> {
                out.append(if (char == '\n') '\n' else ' ')
                index++
            }
        }
    }

    private fun scanRawString() {
        val char = source[index]
        when {
            source.startsWith(TRIPLE_QUOTE, index) -> {
                out.append("   ")
                index += 3
                // The mode the raw string was entered from: the code at the top
                // level, or the template the string sits inside.
                mode = if (stack.isNotEmpty()) stack.removeLast() else Mode(Kind.CODE)
            }

            char == DOLLAR && source.getOrNull(index + 1) == OPEN_BRACE -> {
                out.append("  ")
                index += 2
                stack.addLast(mode)
                mode = Mode(Kind.TEMPLATE)
            }

            else -> {
                out.append(if (char == '\n') '\n' else ' ')
                index++
            }
        }
    }

    private fun scanChar() {
        val char = source[index]
        when {
            char == BACKSLASH -> {
                out.append("  ")
                index += 2
            }

            char == SINGLE_QUOTE -> {
                out.append(' ')
                index++
                // The mode the literal was entered from: the code at the top
                // level, or the template the literal sits inside.
                mode = if (stack.isNotEmpty()) stack.removeLast() else Mode(Kind.CODE)
            }

            else -> {
                out.append(if (char == '\n') '\n' else ' ')
                index++
            }
        }
    }

    private fun scanTemplate() {
        val char = source[index]
        when {
            char == QUOTE && source.startsWith(TRIPLE_QUOTE, index) -> {
                out.append("   ")
                index += 3
                stack.addLast(mode)
                mode = Mode(Kind.RAW_STRING)
            }

            char == QUOTE -> {
                out.append(' ')
                index++
                stack.addLast(mode)
                mode = Mode(Kind.STRING)
            }

            // A character literal inside the template's expression. It is a
            // character, not a brace: `'}'` closes nothing.
            char == SINGLE_QUOTE -> {
                out.append(' ')
                index++
                stack.addLast(mode)
                mode = Mode(Kind.CHAR)
            }

            // A comment inside the template's expression. The expression is code,
            // and a comment may hold a brace — `}` in a comment is not the end
            // of the interpolation, and a rule that read it as one would lose
            // every name that follows it.
            char == SLASH && source.startsWith(SLASH_SLASH, index) -> {
                out.append("  ")
                index += 2
                stack.addLast(mode)
                mode = Mode(Kind.LINE_COMMENT)
            }

            char == SLASH && source.startsWith(SLASH_STAR, index) -> {
                out.append("  ")
                index += 2
                stack.addLast(mode)
                mode = Mode(Kind.BLOCK_COMMENT, blockDepth = 1)
            }

            char == OPEN_BRACE -> {
                out.append(char)
                index++
                mode = mode.copy(braceDepth = mode.braceDepth + 1)
            }

            char == CLOSE_BRACE && mode.braceDepth == 0 -> {
                index++
                mode = stack.removeLast()
            }

            char == CLOSE_BRACE -> {
                out.append(char)
                index++
                mode = mode.copy(braceDepth = mode.braceDepth - 1)
            }

            else -> {
                out.append(char)
                index++
            }
        }
    }

    private enum class Kind {
        CODE,
        LINE_COMMENT,
        BLOCK_COMMENT,
        STRING,
        RAW_STRING,
        CHAR,
        TEMPLATE,
    }

    private data class Mode(val kind: Kind, val blockDepth: Int = 0, val braceDepth: Int = 0)

    private companion object {
        const val QUOTE = '"'
        const val SINGLE_QUOTE = '\''
        const val SLASH = '/'
        const val STAR = '*'
        const val DOLLAR = '$'
        const val OPEN_BRACE = '{'
        const val CLOSE_BRACE = '}'
        val BACKSLASH = 92.toChar()
        const val SLASH_SLASH = "//"
        const val SLASH_STAR = "/*"
        const val STAR_SLASH = "*/"
        const val TRIPLE_QUOTE = "\"\"\""
    }
}
