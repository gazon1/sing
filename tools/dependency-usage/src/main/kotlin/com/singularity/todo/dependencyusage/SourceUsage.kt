package com.singularity.todo.dependencyusage

import com.singularity.todo.arch.KotlinText
import java.io.File

/**
 * What the repository's own sources use.
 *
 * Two questions, two answers:
 *
 *  * the imports of a source set — what the code says it depends on;
 *  * the qualified references anywhere in the tree — a package named without an
 *    import is still a use of it, and the DI modules are full of them.
 *
 * The second answer needs the comments gone: prose that names a package is
 * not a use of it, and the gate has to survive being described in a KDoc that
 * mentions the very package under discussion. [KotlinText] is the one lexer
 * that knows where a comment ends.
 */
object SourceUsage {
    /**
     * The source sets the gate looks at, and the directories each one may
     * import from.
     *
     * `commonMain` is included by `androidMain` and `jvmMain`, so a
     * `commonMain` import counts for all three. `jvmAndroidMain` is the
     * intermediate set compiled into both targets: leaving it out would make a
     * dependency used only there read as unused.
     */
    val SOURCE_SETS: Map<String, List<String>> =
        linkedMapOf(
            "commonMain" to listOf("commonMain"),
            "jvmAndroidMain" to listOf("commonMain", "jvmAndroidMain"),
            "androidMain" to listOf("commonMain", "jvmAndroidMain", "androidMain"),
            "jvmMain" to listOf("commonMain", "jvmAndroidMain", "jvmMain"),
        )

    /** The modules whose sources the gate reads. */
    val MODULES: List<String> = listOf("shared", "androidApp", "desktopApp", "mcp-server")

    private val IMPORT = Regex("^\\s*import\\s+([\\w.]+)", RegexOption.MULTILINE)

    /**
     * A dotted token in code — `a.b.C.Factory()`, `com.mikepenz.markdown.m3`.
     *
     * The word boundary at both ends keeps it from matching inside a longer
     * identifier.
     */
    private val QUALIFIED = Regex("\\b([a-z][\\w]*(?:\\.[a-zA-Z_]\\w*){2,})\\b")

    /** Every package the source set imports, across the modules. */
    fun importsFor(
        sourceSet: String,
        root: File,
    ): Set<String> {
        val found = mutableSetOf<String>()
        SOURCE_SETS[sourceSet].orEmpty().forEach { directory ->
            MODULES.forEach { module ->
                listOf(
                    File(root, "$module/src/$directory/kotlin"),
                    File(root, "$module/src/main/kotlin"),
                ).forEach { base ->
                    if (!base.isDirectory) return@forEach
                    kotlinFiles(base).forEach { file ->
                        IMPORT.findAll(file.readText()).forEach { found += it.groupValues[1] }
                    }
                }
            }
        }
        return found
    }

    /**
     * Every dotted prefix that looks like an external package, anywhere in the
     * tree's own Kotlin sources.
     *
     * `a.b.C.Factory()` is a use of `a.b`, so every prefix of every
     * qualified token is kept.
     */
    fun qualifiedReferences(root: File): Set<String> {
        val prefixes = mutableSetOf<String>()
        MODULES.forEach { module ->
            val sources = File(root, "$module/src")
            if (!sources.isDirectory) return@forEach
            kotlinFiles(sources).forEach { file ->
                val code = KotlinText.stripComments(file.readText())
                QUALIFIED.findAll(code).forEach { match ->
                    val parts = match.groupValues[1].split(".")
                    for (index in 2 until parts.size) {
                        prefixes += parts.subList(0, index).joinToString(".")
                    }
                }
            }
        }
        return prefixes
    }

    /** The Kotlin files under [directory]. */
    private fun kotlinFiles(directory: File): List<File> =
        directory
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .toList()
}
