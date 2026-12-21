package com.singularity.todo.arch

import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The reminder coordinator is not reentrant, and nothing may enter it twice.
 *
 * ## The defect this catches
 *
 * `ReminderMutationCoordinator.mutate { ... }` takes a `Mutex` and, on the Desktop,
 * a cross-process lock file. Both are held for the whole of the block. A `mutate` call
 * *inside* such a block waits for a lock the enclosing block is holding, while the
 * enclosing block waits for the inner call to finish: a deadlock, in one process, with
 * nothing outside it able to break the tie.
 *
 * The rule is about the *shape* of the code, not about one call site: a coordinator
 * acquired twice is a defect wherever it is written, and the shape is the only thing a
 * static check can see.
 *
 * ## Why a static check and not a test of the coordinator
 *
 * The coordinator could be tested for reentrancy directly - call `mutate` inside
 * `mutate` and watch it hang - but a test that hangs is a test that hangs the suite,
 * and a test that does not hang proves only that the *particular* nesting it wrote does
 * not deadlock. The static check reads every call site, which is what the property is
 * about.
 *
 * ## Why the controls below are part of the rule
 *
 * A reading that finds nothing reports green. The controls are the answer to "does this
 * reading find anything at all": each one writes a known shape into a synthetic source
 * and says what the reading must make of it - a nesting it has to find, and three shapes
 * it must not confuse with one.
 */
@Tag("fast")
class ReminderCoordinatorReentrancyTest {
    /** The packages whose reminder changes share the coordinator. */
    private val scannedPackages = listOf("feature/reminders", "feature/tasks")

    @Test
    fun `no reminder change nests a coordinator mutate inside another one`() {
        val findings = ReminderCoordinatorScan.nestedMutateCalls(productionSources())
        if (findings.isNotEmpty()) {
            fail(
                "A reminder coordinator block contains another one, which waits for a lock " +
                    "the enclosing block is holding:\n" +
                    findings.joinToString("\n") { "  $it" } +
                    "\n\nThe coordinator is not reentrant. Do the two steps in one block, or " +
                    "call a helper that does not take the coordinator.",
            )
        }
    }

    @Test
    fun `the rule reads the coordinator calls that are there`() {
        // The reading has to be pointed at something. A tree in which the rule classifies
        // nothing would make the check above pass for free.
        val sources = productionSources()
        val names = ReminderCoordinatorScan.coordinatorNames(sources)
        assertTrue(
            names.isNotEmpty(),
            "no source declares a ReminderMutationCoordinator, so the nesting rule has " +
                "nothing to read - the scan's roots have probably moved",
        )
        assertTrue(
            sources.any { ".mutate" in it.text },
            "no source calls mutate at all, so the nesting rule has nothing to read",
        )
    }

    // ── the controls that keep the reading honest ────────────────────────────────

    @Test
    fun `the reading finds a nested coordinator mutate`() {
        val found =
            ReminderCoordinatorScan.nestedMutateCalls(
                listOf(
                    source(
                        "Nested.kt",
                        """
                        class Nested(private val coordinator: ReminderMutationCoordinator) {
                            suspend fun outer() =
                                coordinator.mutate {
                                    coordinator.mutate {
                                        work()
                                    }
                                }

                            suspend fun work() = Unit
                        }
                        """.trimIndent(),
                    ),
                ),
            )
        assertEquals(
            1,
            found.size,
            "the nested coordinator block was not found: $found",
        )
        assertTrue(
            found.single().contains("Nested.kt"),
            "the finding does not name the file it is in: ${found.single()}",
        )
    }

    @Test
    fun `the reading finds a nesting through another lambda`() {
        // The inner block sits in a lambda of an unrelated function, which sits in the
        // coordinator block. Asking only the nearest lambda would miss this one.
        val found =
            ReminderCoordinatorScan.nestedMutateCalls(
                listOf(
                    source(
                        "ThroughLambda.kt",
                        """
                        class ThroughLambda(private val coordinator: ReminderMutationCoordinator) {
                            suspend fun outer() =
                                coordinator.mutate {
                                    items.forEach { item ->
                                        coordinator.mutate { use(item) }
                                    }
                                }

                            suspend fun use(item: String) = Unit
                        }
                        """.trimIndent(),
                    ),
                ),
            )
        assertEquals(
            1,
            found.size,
            "the nested coordinator block behind another lambda was not found: $found",
        )
    }

    @Test
    fun `the reading leaves two sibling coordinator blocks alone`() {
        val found =
            ReminderCoordinatorScan.nestedMutateCalls(
                listOf(
                    source(
                        "Siblings.kt",
                        """
                        class Siblings(private val coordinator: ReminderMutationCoordinator) {
                            suspend fun first() =
                                coordinator.mutate { firstWork() }

                            suspend fun second() =
                                coordinator.mutate { secondWork() }

                            suspend fun firstWork() = Unit
                            suspend fun secondWork() = Unit
                        }
                        """.trimIndent(),
                    ),
                ),
            )
        assertEquals(
            0,
            found.size,
            "two independent coordinator blocks were reported as nested: $found",
        )
    }

    @Test
    fun `the reading leaves an unqualified mutate alone`() {
        // `MviViewModel.mutate` is a different method with a different contract: it holds
        // no reminder lock, and nesting it is not the deadlock this rule is about.
        val found =
            ReminderCoordinatorScan.nestedMutateCalls(
                listOf(
                    source(
                        "Unqualified.kt",
                        """
                        class Unqualified {
                            suspend fun outer() =
                                mutate {
                                    mutate { work() }
                                }

                            suspend fun work() = Unit
                        }
                        """.trimIndent(),
                    ),
                ),
            )
        assertEquals(
            0,
            found.size,
            "an unqualified mutate was reported as a coordinator block: $found",
        )
    }

    @Test
    fun `the reading leaves a lambda inside a coordinator block alone`() {
        // A lambda handed to another function inside the block is not a coordinator call,
        // and it is not a nesting.
        val found =
            ReminderCoordinatorScan.nestedMutateCalls(
                listOf(
                    source(
                        "PlainLambda.kt",
                        """
                        class PlainLambda(private val coordinator: ReminderMutationCoordinator) {
                            suspend fun outer() =
                                coordinator.mutate {
                                    items.forEach { item -> use(item) }
                                }

                            suspend fun use(item: String) = Unit
                        }
                        """.trimIndent(),
                    ),
                ),
            )
        assertEquals(
            0,
            found.size,
            "a plain lambda inside a coordinator block was reported as a nesting: $found",
        )
    }

    // ── the sources ──────────────────────────────────────────────────────────────

    private fun source(
        name: String,
        text: String,
    ) = ReminderCoordinatorScan.Source(name, text)

    /**
     * The production sources of the packages the rule covers.
     *
     * `commonMain` for the shared reminder and task code, and the JVM half of the
     * reminder package: the Desktop re-arm takes the same coordinator as everything else,
     * so a nesting there is the same deadlock.
     */
    private fun productionSources(): List<ReminderCoordinatorScan.Source> =
        (filesUnder(SourceScan.commonMainRoot()) + filesUnder(jvmMainRoot()))
            .filter { file ->
                val path = file.path.replace('\\', '/')
                scannedPackages.any { packageName -> path.contains("/$packageName/") }
            }.map { ReminderCoordinatorScan.Source(it.name, it.readText()) }

    private fun filesUnder(root: File): List<File> =
        if (!root.isDirectory) {
            emptyList()
        } else {
            root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        }

    /** The JVM half of the shared module; its path is declared by the build, not derived. */
    private fun jvmMainRoot(): File =
        System
            .getProperty("jvmMain.root")
            ?.let { File(it, "com/singularity/todo") }
            ?: error("jvmMain.root system property is not set - see the jvmTest task config")
}
