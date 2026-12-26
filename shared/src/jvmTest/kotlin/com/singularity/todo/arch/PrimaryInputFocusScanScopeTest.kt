package com.singularity.todo.arch

import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
    /**
     * The production roots the gate reads, by source set.
     *
     * The list is written down here on purpose: it is the scope the gate is expected to
     * cover, and a scope nobody wrote down is a scope that can shrink in silence. A root
     * that stops being declared — a source set that moved, a module that stopped being
     * configured — fails here instead of quietly disappearing from the scan.
     */
    private val expectedRoots =
        listOf(
            "shared.commonMain",
            "shared.androidMain",
            "shared.jvmMain",
            "shared.jvmAndroidMain",
            "coreDomain.commonMain",
            "coreDatabase.commonMain",
            "coreDatabase.androidMain",
            "coreDatabase.jvmMain",
            "mvi.commonMain",
            "desktopApp.main",
            "androidApp.main",
        )

    @Test
    fun `the scan reads every production source set of the build`() {
        val declared = SourceScan.productionRootList().map { it.id }.sorted()

        assertEquals(
            expectedRoots.sorted(),
            declared,
            "the roots the gate reads are not the roots it is expected to read. A source " +
                "set that holds production code and is not read is a hole in the gate, and " +
                "a hole in the gate reports green about the code it never read",
        )
    }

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
                listOf(
                    FocusCallSiteReader.fixtureProductionRoot(
                        "desktopApp.main",
                        "arch/focus/desktopApp/main/kotlin",
                    ),
                ),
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
    fun `a focus call in a platform production source is detected`() {
        val platforms =
            listOf(
                "shared.androidMain" to "arch/focus/shared/androidMain/kotlin",
                "shared.jvmMain" to "arch/focus/shared/jvmMain/kotlin",
                "shared.jvmAndroidMain" to "arch/focus/shared/jvmAndroidMain/kotlin",
            )

        platforms.forEach { (id, path) ->
            val sites =
                FocusCallSiteReader.callSites(
                    listOf(FocusCallSiteReader.fixtureProductionRoot(id, path)),
                )

            assertTrue(
                sites.values.any { it.requests == 1 },
                "the focus request of the $id production source was not counted: $sites. The " +
                    "platform source sets are production code, and a gate that reads only the " +
                    "common code reports green about the code it never read",
            )
        }
    }

    @Test
    fun `a file of the same name in two roots keeps both call sites`() {
        val sites =
            FocusCallSiteReader.callSites(
                listOf(
                    FocusCallSiteReader.fixtureProductionRoot(
                        "shared.commonMain",
                        "arch/focus/shared/commonMain/kotlin",
                    ),
                    FocusCallSiteReader.fixtureProductionRoot(
                        "shared.androidMain",
                        "arch/focus/shared/androidMain/kotlin",
                    ),
                ),
            )

        assertEquals(
            2,
            sites.size,
            "the two source sets hold a file of the same name, and one of the two call sites " +
                "is gone: $sites. An inventory keyed by the path alone lets the second root " +
                "overwrite the first, and a call site that disappears from the inventory is a " +
                "call site nobody wrote down",
        )

        assertEquals(
            listOf("shared.androidMain::App.kt", "shared.commonMain::App.kt"),
            sites.keys.sorted(),
            "the two call sites must name the source set they are in: $sites",
        )
    }

    // ── the roots the gate reads ───────────────────────────────────────────────

    @Test
    fun `a root the build does not give a path is not ignored`() {
        val failure =
            assertFailsWith<IllegalStateException> {
                SourceScan.resolveProductionRoots(listOf("shared.commonMain")) { null }
            }

        assertTrue(
            failure.message.orEmpty().contains("shared.commonMain"),
            "the failure must name the source set whose root is missing: ${failure.message}",
        )
    }

    @Test
    fun `a root whose directory is missing is not ignored`() {
        val missing = FocusCallSiteReader.fixtureRoot("arch/focus/roots/thereIsNoSuchRoot")

        val failure =
            assertFailsWith<IllegalStateException> {
                SourceScan.resolveProductionRoots(listOf("shared.commonMain")) { missing.path }
            }

        val message = failure.message.orEmpty()
        assertTrue(
            message.contains("shared.commonMain") && message.contains(missing.path),
            "the failure must name the source set and the path it expected: $message",
        )
    }

    @Test
    fun `a root without the package directory is not ignored`() {
        val withoutPackage = FocusCallSiteReader.fixtureRoot("arch/focus/roots/withoutPackage")

        val failure =
            assertFailsWith<IllegalStateException> {
                SourceScan.resolveProductionRoots(listOf("shared.commonMain")) { withoutPackage.path }
            }

        assertTrue(
            failure.message.orEmpty().contains("shared.commonMain"),
            "the failure must name the source set whose package is missing: ${failure.message}",
        )
    }

    @Test
    fun `a root the build declares is resolved`() {
        val roots =
            SourceScan.resolveProductionRoots(listOf("fixture.withPackage")) { _ ->
                FocusCallSiteReader.fixtureRoot("arch/focus/roots/withPackage").path
            }

        assertEquals(1, roots.size, "the declared root was not resolved: $roots")
        assertEquals(
            "fixture.withPackage",
            roots.single().id,
            "the resolved root must keep the identity of the source set it belongs to",
        )
        assertTrue(
            roots.single().root.isDirectory,
            "the resolved root must be the directory the gate walks: ${roots.single().root}",
        )
    }

    @Test
    fun `a focus call in an android production source is detected`() {
        val sites =
            FocusCallSiteReader.callSites(
                listOf(
                    FocusCallSiteReader.fixtureProductionRoot(
                        "androidApp.main",
                        "arch/focus/androidApp/main/kotlin",
                    ),
                ),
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
                listOf(
                    FocusCallSiteReader.fixtureProductionRoot(
                        "desktopApp.jvmTest",
                        "arch/focus/desktopApp/jvmTest/kotlin",
                    ),
                ),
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
