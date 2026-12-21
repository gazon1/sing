package com.singularity.todo.core.config

import com.singularity.todo.arch.KotlinText
import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The Pkl module is the only editable source of the application configuration.
 *
 * The build evaluates the module and writes the values into generated Kotlin,
 * so a hand-written literal of the same value in production code is a second
 * source of truth — and the second one wins the moment the Pkl value changes.
 * This test scans the production sources for the literals the module declares
 * and fails with the file and the line that holds one.
 *
 * The comments are stripped before the scan, and they are stripped by the
 * repository's own lexer ([KotlinText]) and not by a regular expression: a
 * value that a COMMENT mentions is documentation, but a value that a STRING
 * holds is a copy of the configuration — and `//` inside a URL is not a
 * comment. A stripper that reads `//` as the start of a comment therefore
 * loses the very line it has to find, and the gate passes on a tree that
 * duplicates the endpoint.
 *
 * The one exemption is listed in [isAllowed], with the reason it is not a
 * mirror.
 */
@Tag("fast")
class AppConfigMirrorTest {
    @Test
    fun `no production source holds a literal of a configured value`() {
        val declared = declaredDefaults()
        assertTrue(
            declared.isNotEmpty(),
            "the Pkl module declares no string value — the scan would pass by accident",
        )

        val findings = findings(declared)

        assertTrue(
            findings.isEmpty(),
            "the Pkl module is the only editable source of the configuration, but these " +
                "production lines hold a copy of a configured value:\n" + findings.joinToString("\n"),
        )
    }

    @Test
    fun `the scan reaches the sources it is meant to reach`() {
        val roots = productionRoots()

        assertTrue(
            roots.any { root -> root.walkTopDown().any { it.name == "SettingsSnapshot.kt" } },
            "the scan does not reach the sources that used to mirror the configuration",
        )
    }

    @Test
    fun `every production root exists and is scanned`() {
        val roots = productionRoots()

        assertTrue(
            roots.all { it.isDirectory },
            "a production source root does not exist: ${roots.filterNot { it.isDirectory }}",
        )

        val scanned = scannedFiles().toSet()
        val expected =
            roots
                .flatMap { root ->
                    root.walkTopDown().filter { it.isFile && it.extension == "kt" }
                }.toSet()

        assertEquals(
            expected,
            scanned,
            "the scan does not read every Kotlin file of the production roots",
        )

        roots.forEach { root ->
            val inRoot = scanned.filter { file -> file.path.startsWith(root.path) }
            assertTrue(
                inRoot.isNotEmpty(),
                "$root holds no Kotlin source — the scan reaches nothing there",
            )
        }
    }

    @Test
    fun `every source set of the shared module is scanned`() {
        val roots = productionRoots().map { it.path.replace(File.separatorChar, '/') }

        listOf("commonMain", "androidMain", "jvmMain", "jvmAndroidMain").forEach { sourceSet ->
            assertTrue(
                roots.any { root -> root.contains("/src/$sourceSet/") },
                "the $sourceSet source set is not scanned — a copy of a configured value " +
                    "there would go unnoticed",
            )
        }
    }

    @Test
    fun `a literal in a string is a duplication`() {
        val source =
            """
            |val endpoint = "https://api.openai.com/v1"
            |
            """.trimMargin()

        assertTrue(
            findingsIn(source).isNotEmpty(),
            "the endpoint in a string literal went unnoticed — the `//` of the URL is not a comment",
        )
    }

    @Test
    fun `a literal of another endpoint is a duplication`() {
        val source =
            """
            |val endpoint = "http://localhost:11434/v1"
            |
            """.trimMargin()

        assertTrue(
            findingsIn(source).isNotEmpty(),
            "the Ollama endpoint in a string literal went unnoticed",
        )
    }

    @Test
    fun `a literal in a comment is documentation`() {
        val source =
            """
            |// the endpoint used to be https://api.openai.com/v1
            |/* and before that: http://localhost:11434/v1 */
            |val endpoint = ""
            |
            """.trimMargin()

        assertTrue(
            findingsIn(source).isEmpty(),
            "a value a comment mentions is documentation, not a second source of truth",
        )
    }

    @Test
    fun `a literal in a raw string is a duplication`() {
        // The source under test holds a raw string, so it is written as one:
        // a raw string cannot hold the three quotes that open one.
        val source = "val endpoint = \"\"\"https://api.openai.com/v1\"\"\"\n"

        assertTrue(
            findingsIn(source).isNotEmpty(),
            "the endpoint in a raw string went unnoticed",
        )
    }

    @Test
    fun `a literal in a string with escaped quotes is a duplication`() {
        val source = "val endpoint = \"say \\\"https://api.openai.com/v1\\\"\"\n"

        assertTrue(
            findingsIn(source).isNotEmpty(),
            "the endpoint in a string with escaped quotes went unnoticed",
        )
    }

    @Test
    fun `comments and strings side by side keep both their contents`() {
        val source =
            """
            |// the endpoint used to be https://api.openai.com/v1
            |val endpoint = "http://localhost:11434/v1"
            |
            """.trimMargin()

        val findings = findingsIn(source)

        assertEquals(
            1,
            findings.size,
            "the comment and the string were not told apart — findings: $findings",
        )
        assertTrue(
            findings.single().contains("http://localhost:11434/v1"),
            "the finding names the wrong value: $findings",
        )
    }

    @Test
    fun `the model catalog does not excuse an endpoint`() {
        val catalog = File("core/llm/KnownModels.kt")
        val source =
            """
            |val endpoint = "https://api.openai.com/v1"
            |
            """.trimMargin()

        assertTrue(
            findingsIn(source, catalog).isNotEmpty(),
            "the catalog of the model identifiers is not a place for an endpoint",
        )
    }

    /**
     * The findings of one source, against the values of the configuration.
     *
     * The file is the one the finding names, and the exemption is decided by
     * it — the catalog of the model identifiers is exempt for the identifiers
     * it is about and for nothing else.
     */
    private fun findingsIn(
        source: String,
        file: File = File("Mirror.kt"),
        declared: Map<String, String> = sample(),
    ): List<String> {
        val findings = mutableListOf<String>()
        KotlinText.stripComments(source).lines().forEachIndexed { index, line ->
            for ((name, value) in declared) {
                if (line.contains(value) && !isAllowed(file, name)) {
                    findings += "${file.path}:${index + 1}: the literal of $name ($value)"
                }
            }
        }
        return findings
    }

    /** The findings of the production sources. */
    private fun findings(declared: Map<String, String>): List<String> =
        scannedFiles().flatMap { file ->
            findingsIn(file.readText(), file, declared)
        }

    /** The files the scan reads. */
    private fun scannedFiles(): List<File> = productionRoots().flatMap { root -> kotlinSources(root) }

    /**
     * The files that may hold a literal of a configured value, and why.
     *
     * `KnownModels.kt` is a CATALOG of the model identifiers the providers
     * offer — the ids Koog needs to talk to a provider — and not a copy of the
     * configured default. It is the one place a model id may appear.
     *
     * The exemption is NARROW on purpose: it covers the model identifiers and
     * nothing else. An endpoint in the catalog is a copy of the configuration
     * like any other, and the catalog is not a place for one.
     */
    private fun isAllowed(
        file: File,
        name: String,
    ): Boolean = isModelCatalog(file) && name.lowercase().contains("model")

    /** Whether the file is the catalog of the model identifiers. */
    private fun isModelCatalog(file: File): Boolean =
        file.path.replace(File.separatorChar, '/').endsWith("core/llm/KnownModels.kt")

    /** The production sources, where a mirror of the configuration would live. */
    private fun productionRoots(): List<File> {
        val root = repoRoot()
        return listOf(
            root.resolve("shared/src/commonMain/kotlin"),
            root.resolve("shared/src/androidMain/kotlin"),
            root.resolve("shared/src/jvmMain/kotlin"),
            root.resolve("shared/src/jvmAndroidMain/kotlin"),
            root.resolve("androidApp/src/main"),
            root.resolve("desktopApp/src/main"),
        )
    }

    /** The Kotlin files of one root. */
    private fun kotlinSources(root: File): List<File> =
        root
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .sortedBy { it.path }
            .toList()

    /**
     * The values the behavioral tests scan for.
     *
     * They are declared here and not read from the Pkl modules: the tests are
     * about the SCAN, and they must hold whatever the schema says.
     */
    private fun sample(): Map<String, String> =
        mapOf(
            "openAiBaseUrl" to "https://api.openai.com/v1",
            "ollamaBaseUrl" to "http://localhost:11434/v1",
        )

    /**
     * The string defaults the Pkl module declares.
     *
     * The module is read, not evaluated: the evaluation happens at build
     * time, and what it produced is already compiled into the application.
     */
    private fun declaredDefaults(): Map<String, String> {
        val defaults = mutableMapOf<String, String>()
        configModules().forEach { module ->
            Regex("""^\s*(\w+):\s*String(?:\([^)]*\))?\s*=\s*"([^"]*)"\s*$""", RegexOption.MULTILINE)
                .findAll(module.readText())
                .forEach { match ->
                    defaults[match.groupValues[1]] = match.groupValues[2]
                }
        }
        return defaults
    }

    /**
     * Every module of the configuration, in every directory of it.
     *
     * The configuration is a tree: the root module composes the modules
     * under `parts/`, and a value declared in one of them is a value the
     * configuration declares. A test that read the root module alone would
     * scan for nothing the moment the first section moved into a module of
     * its own — and it would pass.
     */
    private fun configModules(): List<File> =
        File(repoRoot(), "config/app-config")
            .walkTopDown()
            .filter { it.isFile && it.extension == "pkl" }
            .sortedBy { it.path }
            .toList()

    private fun repoRoot(): File =
        generateSequence(File(System.getProperty("user.dir")).absoluteFile) {
            it.parentFile
        }.firstOrNull { File(it, "config/app-config").isDirectory }
            ?: error("could not find the repository root from ${System.getProperty("user.dir")}")
}
