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
 *
 * They hold the other half too: what counts as a call. A gate that recognises one exact
 * spelling of a call recognises the code that happens to be written that way — a
 * `clearFocus(force = true)` or a `clearFocus ()` is the same call site as a `clearFocus()`,
 * and a gate that counts only the last of them lets the first two through unwritten.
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

    // ── what counts as a call ────────────────────────────────────────────────────

    @Test
    fun `a clear call with a named argument is counted`() {
        val sites =
            FocusCallSiteReader.callSitesIn(
                "fun close(focusManager: FocusManager) { focusManager.clearFocus(force = true) }",
            )

        assertEquals(
            1,
            sites.clears,
            "a clearFocus() that takes an argument is the same hand-back as one that does " +
                "not: $sites",
        )
    }

    @Test
    fun `a clear call with a positional argument is counted`() {
        val sites =
            FocusCallSiteReader.callSitesIn(
                "fun close(focusManager: FocusManager) { focusManager.clearFocus(true) }",
            )

        assertEquals(
            1,
            sites.clears,
            "a clearFocus(true) is a hand-back like any other: $sites",
        )
    }

    @Test
    fun `a clear call with a space before the parenthesis is counted`() {
        val sites =
            FocusCallSiteReader.callSitesIn(
                "fun close(focusManager: FocusManager) { focusManager.clearFocus () }",
            )

        assertEquals(
            1,
            sites.clears,
            "the space before the parenthesis is Kotlin's, not the call's: $sites",
        )
    }

    @Test
    fun `a request call with a space before the parenthesis is counted`() {
        val sites =
            FocusCallSiteReader.callSitesIn(
                "fun ask(focusRequester: FocusRequester) { focusRequester.requestFocus () }",
            )

        assertEquals(
            1,
            sites.requests,
            "a request written with a space before the parenthesis is still a request: $sites",
        )
    }

    @Test
    fun `an autofocus call with a space before the parenthesis is counted`() {
        val sites = FocusCallSiteReader.callSitesIn("fun ask() { RequestPrimaryInputFocus (requester) }")

        assertEquals(
            1,
            sites.autofocus,
            "the policy helper asked for the focus, whatever the spacing: $sites",
        )
    }

    @Test
    fun `the three focus calls stay apart`() {
        val sites =
            FocusCallSiteReader.callSitesIn(
                """
                fun ask(focusManager: FocusManager, requester: FocusRequester) {
                    RequestPrimaryInputFocus (requester)
                    requester.requestFocus ()
                    focusManager.clearFocus (force = true)
                }
                """.trimIndent(),
            )

        assertEquals(
            CallSites(autofocus = 1, requests = 1, clears = 1),
            sites,
            "asking for the focus, asking for it again and giving it back are three " +
                "categories, and a reader that merges them counts a screen that does all " +
                "three as one: $sites",
        )
    }

    @Test
    fun `every occurrence of a call is counted`() {
        val sites =
            FocusCallSiteReader.callSitesIn(
                """
                fun close(focusManager: FocusManager) {
                    focusManager.clearFocus()
                    focusManager.clearFocus (force = true)
                }
                """.trimIndent(),
            )

        assertEquals(
            2,
            sites.clears,
            "two hand-backs are two call sites, and a reader that counts the first one only " +
                "lets the second one through unwritten: $sites",
        )
    }

    @Test
    fun `a focus call in a string is not counted`() {
        val sites =
            FocusCallSiteReader.callSitesIn(
                """
                val hint = "focusManager.clearFocus() and requester.requestFocus()"
                """.trimIndent(),
            )

        assertEquals(
            CallSites(autofocus = 0, requests = 0, clears = 0),
            sites,
            "a call quoted in a string is text, not a call the code makes: $sites",
        )
    }

    @Test
    fun `a focus call in a comment is not counted`() {
        val sites =
            FocusCallSiteReader.callSitesIn(
                """
                // focusManager.clearFocus() and requester.requestFocus()
                /* RequestPrimaryInputFocus (requester) */
                """.trimIndent(),
            )

        assertEquals(
            CallSites(autofocus = 0, requests = 0, clears = 0),
            sites,
            "a call mentioned in a comment is not a call the code makes: $sites",
        )
    }
}
