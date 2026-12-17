package com.singularity.todo.arch

import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The shared sync server is a test fixture, and a test fixture does not ship.
 *
 * ## The defect this pins
 *
 * `SharedSyncServer` is a `SyncApiClient` — an implementation of the production port —
 * that holds mutable state: the server's rows, its event feed and its idempotency cache.
 * It used to live in `shared/src/commonMain`, so it was compiled into the Android, the
 * Desktop and the MCP artefacts. A release binary that carries a fake sync server is a
 * release binary in which production code can reach the fake, and the fake's own event
 * log is a piece of state no user asked for. #2686 moved it to `:shared-test-fixtures`.
 *
 * ## What this checks, and what it does not
 *
 * It reads the **production source sets of the shipped modules** and refuses a
 * declaration of the fixture in any of them. It does not build an APK and unzip it:
 * the static check runs in the fast lane and catches the change that would matter —
 * somebody moving the class back, or copying it into a module that ships.
 *
 * The residual risk is a build change that keeps the file out of the source sets and
 * still puts it on a shipped classpath — which is a different question, and the one the
 * module graph answers: `:shared-test-fixtures` is a module of its own, and no shipped
 * module depends on it except from a test source set.
 *
 * ## The control
 *
 * The scan also asserts that it FOUND the fixture where it is supposed to be. A gate
 * that passes because it read nothing is the failure mode this class is written
 * against — the mistake every source-scanning gate in this repository has made at
 * least once.
 */
@Tag("fast")
class SharedSyncServerStaysOutOfShippedArtefactsTest {
    private val repoRoot: File =
        File(
            System.getProperty("commonMain.root")
                ?: error("commonMain.root is not set — see shared/build.gradle.kts"),
        ).parentFile.parentFile.parentFile.parentFile

    private companion object {
        /** The declarations the moved file carries. */
        val FIXTURE_DECLARATIONS =
            listOf("SharedSyncServer", "SharedSyncClient")

        /**
         * The modules whose artefacts are installed on somebody's machine.
         *
         * `:shared-test-fixtures` is deliberately absent: it is the fixture's own home,
         * and no artefact that a user installs contains it.
         */
        val SHIPPED_MODULES =
            listOf(
                "shared",
                "androidApp",
                "desktopApp",
                "mcp-server",
                "core-domain",
                "core-database",
                "core-base",
                "mvi",
                "adr-core",
                "adr-cli",
            )

        /** The source sets an installed artefact is compiled from. */
        val PRODUCTION_SOURCE_SETS =
            listOf("commonMain", "main", "androidMain", "jvmMain", "jvmAndroidMain")

        const val FIXTURE_MODULE = "shared-test-fixtures"
    }

    /** A declaration of a fixture type, and not a mention of one in a comment. */
    private val declaration =
        Regex(
            """\b(?:class|object|interface|enum class|data class|value class)\s+(?:""" +
                FIXTURE_DECLARATIONS.joinToString("|") { Regex.escape(it) } +
                """\b)""",
        )

    private fun kotlinFiles(root: File): List<File> =
        root
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .toList()

    @Test
    fun no_shipped_module_declares_the_shared_sync_server() {
        val found = mutableListOf<String>()

        SHIPPED_MODULES.forEach { module ->
            PRODUCTION_SOURCE_SETS.forEach { sourceSet ->
                val root = File(repoRoot, "$module/src/$sourceSet/kotlin")
                if (!root.isDirectory) return@forEach
                kotlinFiles(root).forEach { file ->
                    val text = file.readText()
                    declaration.findAll(text).forEach { match ->
                        found += "$module/src/$sourceSet/kotlin/${file.name}: ${match.value}"
                    }
                }
            }
        }

        assertEquals(
            found,
            emptyList(),
            "the shared sync server is a test fixture, and a test fixture does not ship. " +
                "These declarations are in the production source sets of a module whose " +
                "artefact is installed:",
        )
    }

    @Test
    fun the_scan_is_not_vacuous() {
        val fixtureRoot = File(repoRoot, "$FIXTURE_MODULE/src/main/kotlin")
        assertTrue(
            fixtureRoot.isDirectory,
            "the fixture module is gone: $fixtureRoot does not exist. The scan above " +
                "would then be a scan over nothing, and it would report green.",
        )

        val declared =
            kotlinFiles(fixtureRoot).any { file -> declaration.containsMatchIn(file.readText()) }

        assertTrue(
            declared,
            "no fixture declaration was found under $fixtureRoot. Either the fixture " +
                "moved somewhere else — in which case the scan above is scanning the " +
                "wrong tree — or the regex no longer recognises a declaration, which " +
                "makes every assertion in this class vacuous.",
        )
    }
}
