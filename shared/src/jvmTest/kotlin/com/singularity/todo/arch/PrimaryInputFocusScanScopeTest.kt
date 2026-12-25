package com.singularity.todo.arch

import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What the focus scan reads.
 *
 * The inventory gate is only as good as the tree it reads. A scan that stops at
 * `:shared` reports green about the shells' code it never read, and a scan that walks the
 * test source sets reads a test's own setup — the desktop tests ask for the focus on
 * purpose, to prove that a screen does *not* take it — as if it were a call site of the
 * product's policy.
 *
 * These controls hold the scope: the app shells' production sources are read, the test
 * source sets are not, and the rule that finds a focus call in a shell's production source
 * is the rule the scan uses.
 */
@Tag("fast")
class PrimaryInputFocusScanScopeTest {
    @Test
    fun `the scan reads the app shells' production sources`() {
        val shells =
            SourceScan.productionRoots().filter { root ->
                val path = root.path.replace(File.separatorChar, '/')
                path.contains("/desktopApp/") || path.contains("/androidApp/")
            }

        assertTrue(
            shells.size >= 2,
            "the scan reads ${SourceScan.productionRoots().map { it.path }} — the app " +
                "shells hold production sources of their own, and a focus call in a shell is " +
                "a focus call like any other",
        )

        shells.forEach { root ->
            assertTrue(
                root.walkTopDown().any { it.isFile && it.name.endsWith(".kt") },
                "the production root ${root.path} holds no Kotlin file — the scan reads it and " +
                    "finds nothing, and a root that holds nothing is a root that is not scanned",
            )
        }
    }

    @Test
    fun `the scan reads no test source set`() {
        SourceScan.productionRoots().forEach { root ->
            val path = root.path.replace(File.separatorChar, '/')
            assertTrue(
                listOf("/commonTest/", "/jvmTest/", "/androidTest/", "/androidHostTest/", "/src/test/")
                    .none { path.contains(it) },
                "the production root ${root.path} is a test source set — a test asks for the " +
                    "focus on purpose, and a test's own setup is not a call site of the " +
                    "product's focus policy",
            )
        }
    }

    @Test
    fun `a focus call in a desktop production source is detected`() {
        val sites =
            FocusCallSiteReader.callSites(
                listOf(FocusCallSiteReader.fixtureRoot("arch/focus/desktopApp/src/main/kotlin")),
            )

        assertTrue(
            sites.isNotEmpty(),
            "the scan read no focus call from the desktop shell's production sources — the " +
                "rule this control exercises is not the rule the scan uses",
        )
        assertTrue(
            sites.values.any { it.requests == 1 },
            "the desktop shell's focus request was not counted: $sites",
        )
    }

    @Test
    fun `a focus call in an android production source is detected`() {
        val sites =
            FocusCallSiteReader.callSites(
                listOf(FocusCallSiteReader.fixtureRoot("arch/focus/androidApp/src/main/kotlin")),
            )

        assertTrue(
            sites.isNotEmpty(),
            "the scan read no focus call from the Android shell's production sources — the " +
                "rule this control exercises is not the rule the scan uses",
        )
        assertTrue(
            sites.values.any { it.requests == 1 },
            "the Android shell's focus request was not counted: $sites",
        )
    }

    @Test
    fun `a focus call in a test source is not counted`() {
        val sites =
            FocusCallSiteReader.callSites(
                listOf(FocusCallSiteReader.fixtureRoot("arch/focus/desktopApp/src/jvmTest/kotlin")),
            )

        assertEquals(
            emptyMap(),
            sites,
            "the scan counted a focus call from a test source set — the desktop tests ask for " +
                "the focus on purpose, and a test's own setup is not a call site of the " +
                "product's focus policy",
        )
    }
}
