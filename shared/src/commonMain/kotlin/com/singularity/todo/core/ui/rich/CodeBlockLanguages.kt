package com.singularity.todo.core.ui.rich

/**
 * The languages a code block may be written in.
 *
 * The list is the app's: the editor library knows more languages than the app
 * offers, and the app offers the ones a note about work is likely to hold. The
 * names are the library's own — the library reads the language of a block out
 * of the name in its class, so a name the library does not know would be a
 * block whose code is never coloured.
 *
 * A block with no language of its own is plain: it is still a code block, and
 * it is still written as one.
 */
internal object CodeBlockLanguages {
    /** The name of a block with no language of its own. */
    const val PLAIN: String = ""

    /** The languages the app offers, in the order they are offered. */
    val names: List<String> =
        listOf(
            PLAIN,
            "kotlin",
            "java",
            "javascript",
            "typescript",
            "python",
            "swift",
            "go",
            "rust",
            "c",
            "cpp",
            "csharp",
            "dart",
            "shell",
            "sql",
            "json",
            "yaml",
        )
}
