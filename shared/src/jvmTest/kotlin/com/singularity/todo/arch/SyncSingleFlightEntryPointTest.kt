package com.singularity.todo.arch

import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * One cycle at a time: the production entry points do not go around the coordinator.
 *
 * ## What this is for
 *
 * The coordinator is the single owner of the sync cycle: a conflated channel collapses
 * any number of requests into one pending cycle, and one consumer reads it, so two
 * cycles can never overlap. That guarantee is only as good as the number of ways into
 * the cycle — a caller that reaches the engine directly is a second way in, and two
 * cycles racing on the same download cursor is exactly what the coordinator exists to
 * prevent.
 *
 * `SyncCoordinatorCoalescingTest` proves the coordinator coalesces. It cannot prove
 * that everybody goes through it: a test of the coordinator cannot see a caller that
 * never reaches it.
 *
 * So this is the other half — a static rule over the production sources:
 *
 * - no production file may call the engine's `push()` or `pull()` directly. Those are
 *   the phase halves of a cycle, and a caller that starts one of them runs a cycle
 *   outside the coordinator's single consumer;
 * - the sole engine `syncOnce()` call is the coordinator's injected cycle in the DI module;
 * - the repository's own cycle entry point must be the coordinator's request.
 *
 * The identifiers are read from the files rather than listed: a file that renames its
 * engine is still checked, and the rule does not go stale when the code moves.
 */
@Tag("fast")
class SyncSingleFlightEntryPointTest {
    @Test
    fun `no production file starts a cycle outside the coordinator`() {
        val offenders = mutableListOf<String>()

        for (file in productionSources()) {
            if (file.name == "SyncEngine.kt") continue
            val text = KotlinText.stripComments(file.readText())
            for (identifier in engineIdentifiers(text)) {
                val pattern =
                    Regex(
                        "\\b$identifier\\s*(?:\\.\\s*(?:(?:pushPhase|pullPhase)\\s*\\.\\s*)?(push|pull|syncOnce)\\s*\\(|::\\s*(push|pull|syncOnce)\\b)",
                    )
                pattern.findAll(text).forEach { match ->
                    if (file.name == "SyncDiModule.kt" &&
                        match.value.contains("syncOnce") &&
                        text.substring(0, match.range.first).trimEnd().endsWith("runCycle = {")
                    ) {
                        return@forEach
                    }
                    offenders +=
                        "${file.name}:${match.range.first + 1}: ${match.value.trim()} starts a cycle outside the coordinator"
                }
            }
            Regex("""get<SyncEngine>\s*\(\s*\)\s*\.\s*(push|pull|syncOnce)\s*\(""")
                .findAll(text)
                .forEach { offenders += "${file.name}: ${it.value} bypasses the coordinator" }
        }

        if (offenders.isNotEmpty()) {
            fail(
                "A production file starts a sync cycle outside the coordinator, so two cycles " +
                    "can overlap:\n" + offenders.joinToString("\n"),
            )
        }
    }

    @Test
    fun `the repository's cycle entry point is the coordinator's request`() {
        val file = productionSources().firstOrNull { it.name == "SyncRepositoryImpl.kt" }
        assertTrue(file != null, "SyncRepositoryImpl.kt is not where the repository lives any more")
        val text = file.readText()
        assertTrue(
            Regex("\\bsyncOnce\\s*\\([^)]*\\)[^=]*=\\s*coordinator\\.request\\s*\\(").containsMatchIn(text),
            "SyncRepositoryImpl.syncOnce must go through the coordinator — " +
                "a repository that starts a cycle itself is a second way into it",
        )
    }

    @Test
    fun `the periodic runner's cycle goes through the coordinator`() {
        val file = productionSources().firstOrNull { it.name == "SyncRunner.kt" }
        assertTrue(file != null, "SyncRunner.kt is not where the runner lives any more")
        val text = file.readText()
        assertTrue(
            Regex("\\bcoordinator\\.request\\s*\\(").containsMatchIn(text),
            "SyncRunner must ask the coordinator for a cycle — the runner used to reach the " +
                "engine directly, which is a second way into the cycle",
        )
    }

    /**
     * The identifiers a file holds a [SyncEngine] under.
     *
     * Read from the file: a property or a parameter with the type spelled out, and a
     * local built by the constructor call itself.
     */
    private fun engineIdentifiers(text: String): Set<String> {
        val identifiers = mutableSetOf<String>()
        Regex("\\b(?:val|var)\\s+(\\w+)\\s*:\\s*SyncEngine\\b").findAll(text).forEach {
            identifiers += it.groupValues[1]
        }
        Regex("\\b(\\w+)\\s*:\\s*SyncEngine\\b").findAll(text).forEach {
            identifiers += it.groupValues[1]
        }
        Regex("\\b(?:val|var)\\s+(\\w+)\\s*=\\s*SyncEngine\\s*\\(").findAll(text).forEach {
            identifiers += it.groupValues[1]
        }
        Regex("\\b(?:val|var)\\s+(\\w+)\\s*=\\s*get<SyncEngine>\\s*\\(").findAll(text).forEach {
            identifiers += it.groupValues[1]
        }
        return identifiers
    }

    /** Every production Kotlin file of the modules the scan covers. */
    private fun productionSources(): List<File> {
        val sharedSources = requireNotNull(System.getProperty("commonMain.root")).let { File(it).parentFile.parentFile }
        val platformRoots =
            listOf(
                "androidMain",
                "jvmMain",
                "jvmAndroidMain",
            ).map { sharedSources.resolve("$it/kotlin") }
        check(platformRoots.all { it.isDirectory }) { "a shared production source set is missing" }
        return (CommonMainKonsistScope.roots.map(::File) + platformRoots).flatMap { root ->
            root
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .toList()
        }
    }
}
