package com.singularity.todo.arch

import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Koog was removed from the project (#3569). This gate asks whether it can come back.
 *
 * ## Why a gate and not a deleted dependency
 *
 * A dependency that is gone from `libs.versions.toml` is gone until somebody adds it
 * back, and the reason somebody would add it back is that the code reaches for it:
 * the Koog tool types were convenient, and the agent loop was readable in them. So
 * the thing that has to be guarded is the *source*, not the build file alone — and a
 * source guard is a scan, because nothing in the type system can say "this package may
 * no longer be imported".
 *
 * Koog can come back in two ways, and this gate watches both:
 *
 * - a Kotlin file imports `ai.koog` — in production code, in a test, or in a fixture;
 * - a Gradle file names the dependency (`ai.koog:…` or a `libs.koog.*` alias).
 *
 * A gate that watched only the first would be a gate that stopped the day the build
 * file changed; a gate that watched only the second would report green over a tree
 * full of imports that happen not to compile today.
 *
 * ## What the app uses instead
 *
 * The model contract is app-owned (`core/llm/contract`), the tool contract is app-owned
 * (`core/ai/AppTool`), and the agent runtime is ADK's (`core/adk`), reached through the
 * app's own ports (`CompletionPort`, `TextGenPort`). A file that needs a model call reaches
 * for a port, not for a framework type.
 *
 * ## The positive control
 *
 * This is a scan over source text. A scan that silently stops matching reports success
 * having checked nothing, which is the failure this project has already paid for
 * twice. The control below feeds the rule a file that *does* import Koog and asserts
 * that it is caught. If someone tightens the pattern into uselessness, that test fails.
 */
@Tag("slow")
@Tag("slow:konsist")
class KoogRemovalGateTest {
    /** The package Koog lived under. A match anywhere is a match. */
    private val koogPackage = "ai.koog"

    /**
     * The package as a Kotlin file *references* it: an import or a qualified use.
     *
     * The trailing dot is what makes the rule precise. A bare `ai.koog` is what the
     * prose of this gate and of the rules that forbid it says out loud — a file that
     * names the package in order to forbid it must not be reported as using it. A
     * reference, on the other hand, is always `ai.koog.something`: there is no way to
     * import a package without naming a member of it.
     */
    private val koogReference = "$koogPackage."

    /** The Gradle alias prefix that named the Koog libraries. */
    private val koogAlias = "libs.koog."

    private fun repoRoot(): File =
        File(
            System.getProperty("repo.root")
                ?: error(
                    "repo.root system property is not set — " +
                        "see the jvmTest task config in shared/build.gradle.kts",
                ),
        )

    /** Every Kotlin source file in the repository — production and tests alike. */
    private fun kotlinSources(): List<File> =
        repoRoot()
            .walkTopDown()
            .onEnter { dir -> !dir.isExcluded() }
            .filter { it.isFile && it.extension == "kt" }
            .filterNot { it.name == SELF_FILE_NAME }
            .toList()

    /** Every Gradle file that could name the dependency. */
    private fun gradleFiles(): List<File> =
        repoRoot()
            .walkTopDown()
            .onEnter { dir -> !dir.isExcluded() }
            .filter { file ->
                file.isFile &&
                    (
                        file.name.endsWith(".gradle.kts") ||
                            file.name.endsWith(".gradle") ||
                            file.name == "libs.versions.toml"
                    )
            }.toList()

    private fun File.isExcluded(): Boolean =
        name in EXCLUDED_DIRECTORIES ||
            // A hidden directory belongs to a tool, not to the repository: the
            // worktree's private Gradle home (`.gradle-user-home`) holds cached
            // Kotlin-DSL scripts, and a cached script written while Koog was still
            // on the classpath is not a declaration in this repository. The sources
            // of truth — the build files, the version catalog, the Kotlin sources —
            // are never hidden.
            name.startsWith(".") ||
            path.replace('\\', '/').contains("/$EXCLUDED_DIRECTORY/")

    @Test
    fun `no kotlin source imports koog`() {
        val offenders =
            kotlinSources()
                .filter { file -> file.readText().contains(koogReference) }
                .map { it.relativeTo(repoRoot()).path }
                .sorted()

        assertEquals(
            emptyList(),
            offenders,
            "these files still name $koogPackage. Koog was removed in #3569: the model " +
                "contract is `core/llm/contract`, the tool contract is `core/ai/AppTool`, " +
                "and the agent runtime is ADK's, reached through the app's own ports. " +
                "Offenders: " +
                offenders.joinToString(),
        )
    }

    @Test
    fun `no gradle file declares a koog dependency`() {
        val offenders =
            gradleFiles()
                .filter { file ->
                    val text = file.readText()
                    text.contains(koogPackage) || text.contains(koogAlias)
                }.map { it.relativeTo(repoRoot()).path }
                .sorted()

        assertEquals(
            emptyList(),
            offenders,
            "these Gradle files still declare Koog. Koog was removed in #3569, and the " +
                "transport it provided is the already-pinned OpenAI Kotlin client. " +
                "Offenders: " + offenders.joinToString(),
        )
    }

    @Test
    fun `the scan is not vacuous`() {
        // Without this, deleting every Kotlin source would make the rule above pass
        // over nothing at all — the rule would keep passing while measuring nothing,
        // which is the failure that costs the most to notice.
        assertTrue(
            kotlinSources().size > 100,
            "the scan found only ${kotlinSources().size} Kotlin sources; it is not reading " +
                "the repository and would report green over nothing",
        )
        assertTrue(
            gradleFiles().isNotEmpty(),
            "the scan found no Gradle files; it cannot see a dependency being added back",
        )
    }

    @Test
    fun `the rule catches a koog import`() {
        // Positive control. See the class comment.
        val offender =
            """
            package com.singularity.todo.feature.tasks

            import ai.koog.agents.core.tools.SimpleTool

            class Sneaky
            """.trimIndent()

        val caught = listOf(offender).filter { it.contains(koogReference) }

        assertEquals(
            1,
            caught.size,
            "the rule must still catch a $koogPackage import; if it cannot, it cannot fail",
        )
    }

    @Test
    fun `the rule catches a koog gradle dependency`() {
        // Positive control for the Gradle half: the alias and the coordinate are two
        // spellings of the same dependency, and both have to be caught.
        val offenders =
            listOf(
                """implementation("ai.koog:koog-agents:1.3.0")""",
                """implementation(libs.koog.agents)""",
            ).filter { it.contains(koogPackage) || it.contains(koogAlias) }

        assertEquals(
            2,
            offenders.size,
            "the rule must catch both the coordinate and the version-catalog alias; " +
                "if it cannot, it cannot fail",
        )
    }

    private companion object {
        const val EXCLUDED_DIRECTORY = "build"

        /**
         * This file. It carries the rule's positive control — a Koog import, written
         * out so the rule can be proved to catch one — and a rule that forbids a
         * package has to name it to say so. The exemption is by file name and is the
         * only one in the gate.
         */
        const val SELF_FILE_NAME = "KoogRemovalGateTest.kt"

        val EXCLUDED_DIRECTORIES =
            setOf("build", "build-cache", "node_modules", "out", "target")
    }
}
