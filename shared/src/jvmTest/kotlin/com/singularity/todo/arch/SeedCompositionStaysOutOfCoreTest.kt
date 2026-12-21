package com.singularity.todo.arch

import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The seed's product composition stays out of `core/sync` (#3507).
 *
 * ## What this prevents
 *
 * `core/sync/SeedPlanner.kt` used to take five feature repositories and read their
 * tables itself. The break was legal — the planner's own KDoc said so — and it was
 * the reason the sync layer could not be read without knowing the product: the
 * transport, the queue and the decision "tasks, then notes, then projects, then
 * tags, then tag groups" sat in one package.
 *
 * The decision now lives in `com.singularity.todo.bootstrap`, and the planner knows
 * only the contributor contract. This is the gate that keeps it that way: the two
 * files that make up the core half of the seed may not name a feature type at all.
 *
 * ## What it does not cover
 *
 * `SyncDocumentWriter` — the *apply* path, the table of which repository stores
 * which type — still names feature repositories, and it is a different question:
 * what the device can store is not the same as what the device uploads. That
 * boundary is a separate piece of work (#3510), not this one.
 */
@Tag("fast")
class SeedCompositionStaysOutOfCoreTest {
    @Test
    fun `the core half of the seed names no feature type`() {
        listOf("SeedPlanner.kt", "SeedContributor.kt").forEach { name ->
            val file = File(coreSync(), name)
            assertTrue(file.isFile, "${file.path} is not where this test expects it")

            val featureImports = featureImport.findAll(file.readText()).map { it.groupValues[1] }.toList()

            assertTrue(
                featureImports.isEmpty(),
                "$name imports feature types: $featureImports. The seed's product composition " +
                    "belongs to the application (com.singularity.todo.bootstrap); core/sync keeps " +
                    "the mechanics and knows only the contributor contract.",
            )
        }
    }

    @Test
    fun `the composition is assembled outside core`() {
        val file = File(commonMain(), "com/singularity/todo/bootstrap/AppSeedComposition.kt")

        assertTrue(
            file.isFile,
            "the seed composition is not where this test expects it: ${file.path}",
        )
        assertTrue(
            featureImport.containsMatchIn(file.readText()),
            "the composition names no feature repository, so it is not the composition any more",
        )
    }

    // ── source ─────────────────────────────────────────────────────────────────────

    private val featureImport =
        Regex("^import\\s+(com\\.singularity\\.todo\\.feature\\.[\\w.]+)", RegexOption.MULTILINE)

    private fun commonMain(): File =
        File(
            System.getProperty("commonMain.root")
                ?: error("commonMain.root system property is not set — see the jvmTest task config"),
        )

    private fun coreSync(): File = File(commonMain(), "com/singularity/todo/core/sync")
}
