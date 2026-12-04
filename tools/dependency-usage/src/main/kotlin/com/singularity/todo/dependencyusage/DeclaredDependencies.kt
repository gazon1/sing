package com.singularity.todo.dependencyusage

import java.io.File

/**
 * The dependencies this project declares itself.
 *
 * Only *declared* dependencies are the gate's business. A transitively
 * resolved library is someone else's decision — Koog alone contributes about a
 * hundred on this tree, and a finding about each of them would bury the one
 * real answer.
 *
 * The declaration is the version catalog plus the `libs.` references of the
 * build scripts, and not Gradle's own dependency set: the set Gradle reports
 * also holds the build tooling the Kotlin plugin adds by itself (the stdlib,
 * the compiler plugins), and those are nobody's declaration.
 */
object DeclaredDependencies {
    /** A catalog entry: its key, and the `group:artifact` it names. */
    private val CATALOG_ENTRY =
        Regex("^([\\w.-]+)\\s*=\\s*\\{.*?\\bmodule\\s*=\\s*\"([^\"]+)\"", RegexOption.MULTILINE)

    /** A `libs.` reference in a build script. */
    private val LIBS_REFERENCE = Regex("libs\\.([\\w.]+)")

    /** The modules whose build scripts declare dependencies. */
    val MODULES: List<String> = listOf("shared", "androidApp", "desktopApp", "mcp-server")

    /** The catalog key → `group:artifact` of every entry of the catalog. */
    fun catalog(root: File): Map<String, String> {
        val catalog = File(root, "gradle/libs.versions.toml")
        check(catalog.isFile) { "missing version catalog: ${catalog.path}" }
        val libraries = catalog.readText().substringAfter("[libraries]", missingDelimiterValue = "")
        check(libraries.isNotEmpty()) { "the version catalog declares no [libraries] section" }
        return CATALOG_ENTRY
            .findAll(libraries)
            .associate { match ->
                match.groupValues[1].replace("-", ".") to match.groupValues[2]
            }
    }

    /** The declared dependencies of the tree: the catalog key → `group:artifact`. */
    fun declared(root: File): Map<String, String> {
        val catalog = catalog(root)
        val referenced = mutableSetOf<String>()
        MODULES.forEach { module ->
            val buildScript = File(root, "$module/build.gradle.kts")
            if (!buildScript.isFile) return@forEach
            LIBS_REFERENCE.findAll(buildScript.readText()).forEach { referenced += it.groupValues[1] }
        }
        return referenced
            .mapNotNull { key -> catalog[key]?.let { key to it } }
            .toMap()
    }
}
