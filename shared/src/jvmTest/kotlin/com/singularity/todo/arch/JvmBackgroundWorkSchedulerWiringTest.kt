package com.singularity.todo.arch

import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * One scheduler runtime on the desktop, and it runs over the application's own database.
 *
 * ## What this gate prevents
 *
 * The cutover replaced the in-process desktop scheduler with the published Room-backed
 * backend. Two failures are invisible from the adapter's own tests and expensive in
 * production:
 *
 * - **Two owners.** A second binding — or a second scheduler left in the graph — means
 *   two pollers over one file, and the durable backend's single-owner lease then refuses
 *   one of them at run time instead of at build time. The application would start and
 *   quietly schedule nothing.
 * - **A scheduler of its own.** The backend is given the application's database, so the
 *   scheduler state lands in the file the application already owns, under the
 *   application's own migrations. A scheduler with a database of its own would be a
 *   second store to back up, to migrate and to lose.
 *
 * So the gate is about the wiring, not about the mechanism: the platform module binds the
 * scheduler exactly once, it binds the durable adapter, and it hands that adapter the
 * application's database.
 *
 * ## Why the legacy class is checked for existence
 *
 * The legacy scheduler was deleted, and a deleted class leaves no trace that a binding
 * still refers to it — the binding would fail to compile, so this is not about the
 * compiler. It is about the *remnant*: a second scheduler implementation that is still
 * there, still constructible and still bound by something the compiler cannot see
 * (a factory, a test seam, a comment that says it is "kept for the cleanup issue").
 */
@Tag("fast")
class JvmBackgroundWorkSchedulerWiringTest {
    /**
     * The JVM production sources, handed over by the jvmTest task as `jvmMain.root`.
     *
     * Not derived from the working directory: the test JVM's cwd is not the project
     * directory, and a gate that silently reads nothing is worse than no gate.
     */
    private val jvmMainRoot: File =
        File(
            System.getProperty("jvmMain.root")
                ?: error(
                    "jvmMain.root system property is not set — " +
                        "see the jvmTest task config in shared/build.gradle.kts",
                ),
        )

    private val jvmPlatformModule =
        File(jvmMainRoot, "com/singularity/todo/core/di/PlatformModule.jvm.kt")

    private val legacyScheduler =
        File(jvmMainRoot, "com/singularity/todo/core/work/JvmBackgroundWorkScheduler.kt")

    @Test
    fun `the JVM binds exactly one background work scheduler`() {
        val source = read(jvmPlatformModule)
        val bindings = Regex("""single<BackgroundWorkScheduler>""").findAll(source).count()

        assertEquals(
            1,
            bindings,
            "the JVM must bind BackgroundWorkScheduler exactly once (found $bindings). " +
                "Two bindings mean two pollers over one database file, and the durable " +
                "backend refuses the second one at run time.",
        )
        assertTrue(
            source.contains("KmpWorkManagerBackgroundWorkScheduler"),
            "the JVM must bind the published Room-backed backend, not a scheduler of its own",
        )
    }

    @Test
    fun `the desktop scheduler runs over the application's own database`() {
        // The backend keeps the scheduler state in tables it creates inside the database
        // it is given. A database of its own would be a second store to back up and to
        // migrate — and the thing this cutover was supposed to remove.
        val code = stripCommentsAndStrings(read(jvmPlatformModule))

        assertTrue(
            code.contains("database = get<AppDatabase>()"),
            "the desktop scheduler must be given the application's own database",
        )
    }

    @Test
    fun `the legacy in-process scheduler is gone`() {
        assertFalse(
            legacyScheduler.exists(),
            "the legacy in-process scheduler is still there: ${legacyScheduler.path}",
        )

        val offenders =
            jvmMainRoot
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .filter { file ->
                    stripCommentsAndStrings(file.readText()).contains("JvmBackgroundWorkScheduler")
                }.map { it.name }
                .toList()

        assertTrue(
            offenders.isEmpty(),
            "the legacy scheduler is still referenced by production code: $offenders",
        )
    }

    private fun read(file: File): String {
        assertTrue(file.isFile, "missing file: ${file.path}")
        return file.readText()
    }

    /**
     * Comments and string literals blanked out before a pattern is applied.
     *
     * A gate that greps raw source text matches the comment *documenting* the thing it
     * checks — the module explains this binding in prose, and that sentence is a match.
     */
    private fun stripCommentsAndStrings(source: String): String {
        val withoutBlockComments = Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL).replace(source, "")
        val withoutLineComments = Regex("""//[^\n]*""").replace(withoutBlockComments, "")
        return Regex("""""[^"\n]*""""").replace(withoutLineComments, "")
    }
}
