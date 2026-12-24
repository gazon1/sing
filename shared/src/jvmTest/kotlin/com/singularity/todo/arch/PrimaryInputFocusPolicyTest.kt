package com.singularity.todo.arch

import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The focus policy is enforced, not merely written down.
 *
 * ## What the policy is
 *
 * A screen whose immediate purpose is text entry takes the focus, once, when the
 * field appears. A screen that is not about text entry does not take it at all.
 * A screen never takes the focus back.
 *
 * The desktop tests prove that the screens which *should* take the focus do.
 * This test holds the other half: that no screen takes the focus without being
 * recorded for it. A policy that only says "these four do" and nothing about the
 * rest is a policy a fifth screen can break by accident — and a focus request is
 * the kind of change nobody notices until the keyboard opens on the wrong screen.
 *
 * ## Where the inventory is
 *
 * In the ADR — `docs/decisions/2026-12-24-desktop-primary-input-focus-policy.md`
 * — and nowhere else. The table there lists every production focus call site
 * with the decision that applies to it. This test *is* that table's reader: it
 * holds no second copy of it, so a call site that is in the code and not in the
 * table fails the build, and a table row whose screen stopped asking fails too.
 *
 * ## What it cannot see
 *
 * The scan reads sources, not a running app: a focus request made through a
 * helper the reader does not know about is invisible to it. That is why the
 * helper is one named function with four call sites, and why the table lists
 * the call sites rather than the screens.
 */
@Tag("fast")
class PrimaryInputFocusPolicyTest {
    /**
     * The helper that *is* the policy.
     *
     * It asks for the focus, so it would be found by the scan — but it is the
     * implementation of the policy, not a call site of it, and it has no row in
     * the inventory for that reason.
     */
    private val policyHelper = "core/ui/focus/PrimaryInputFocus.kt"

    /**
     * The helper that *defines* the Tab override.
     *
     * Its own signature carries the name, so a scan for the modifier finds it — but
     * it is the implementation of the policy, not a call site of it, and it has no
     * row in the inventory for that reason.
     */
    private val traversalHelper = "core/ui/focus/TabTraversal.kt"

    @Test
    fun `every production file that asks for the focus is in the inventory`() {
        val asking = askingForFocus()

        assertTrue(
            asking.isNotEmpty(),
            "no production file asks for the focus at all — the scan is reading nothing; " +
                "check that SourceScan.productionSources still covers commonMain",
        )

        val recorded = inventoryRows().flatMap { it.files }.toSet()
        val unrecorded = asking.filterNot { it in recorded }.sorted()

        assertTrue(
            unrecorded.isEmpty(),
            "these production files ask for the focus and are not in the ADR's inventory " +
                "table:\n" +
                unrecorded.joinToString("\n") { "  - $it" } +
                "\n\nEither the request is wrong — a screen that is not about text entry " +
                "must not take the focus — or the table is out of date. A screen that should " +
                "take the focus calls RequestPrimaryInputFocus; a screen that should not " +
                "takes nothing.",
        )
    }

    @Test
    fun `the autofocus call sites are the ones the inventory marks as autofocus`() {
        val viaHelper = helperCallers

        val marked =
            inventoryRows()
                .filter { it.decision.startsWith("**Autofocus") }
                .flatMap { it.files }
                .toSet()

        assertEquals(
            marked.sorted(),
            viaHelper.sorted(),
            "the screens that take the focus and the table's autofocus rows disagree",
        )
    }

    @Test
    fun `a screen marked as taking no focus does not ask for it`() {
        val none =
            inventoryRows()
                .filter { it.decision.startsWith("**No autofocus") }
                .flatMap { it.files }
                .toSet()

        val offending = askingForFocus().filter { it in none }.sorted()

        assertTrue(
            offending.isEmpty(),
            "these screens are marked as taking no focus and ask for it anyway:\n" +
                offending.joinToString("\n") { "  - $it" },
        )
    }

    @Test
    fun `the tab key is overridden in the title and nowhere else`() {
        val overriding =
            SourceScan.productionSources
                .filter { it.text.contains(".tabMovesFocus()") }
                .map { relativePath(it.file) }
                .filter { it != traversalHelper }
                .sorted()

        assertEquals(
            listOf("feature/tasks/presentation/components/detail/TaskTitleRow.kt"),
            overriding,
            "the Tab key is overridden in a component other than the task title. The " +
                "override belongs to the component whose own contract says the key means " +
                "something else; a global one would take the key away from the rich " +
                "editor, where it indents.",
        )
    }

    /** The production files that ask for the focus, as paths relative to the package root. */
    private fun askingForFocus(): List<String> =
        SourceScan.productionSources
            .filter {
                it.text.contains(".requestFocus()") ||
                    it.text.contains("RequestPrimaryInputFocus(")
            }.map { relativePath(it.file) }
            .filter { it != policyHelper }

    /** The files that call the policy helper. */
    private val helperCallers: Set<String> =
        SourceScan.productionSources
            .filter { it.text.contains("RequestPrimaryInputFocus(") }
            .map { relativePath(it.file) }
            .filter { it != policyHelper }
            .toSet()

    /** The path of [file] relative to the `com/singularity/todo` package root. */
    private fun relativePath(file: File): String {
        val path = file.path.replace(File.separatorChar, '/')
        val root =
            SourceScan.productionRoots().firstOrNull {
                path.startsWith(it.path.replace(File.separatorChar, '/'))
            } ?: error("the file $path is not under any production root")
        return path.removePrefix(root.path.replace(File.separatorChar, '/')).removePrefix("/")
    }

    /** One row of the ADR's inventory table. */
    private data class Row(val files: List<String>, val decision: String)

    /** The rows of the ADR's inventory table, read from the ADR itself. */
    private fun inventoryRows(): List<Row> {
        val adr =
            File(
                repoRoot(),
                "docs/decisions/2026-12-24-desktop-primary-input-focus-policy.md",
            )
        assertTrue(
            adr.isFile,
            "the focus policy's ADR is not at " + adr.path + " — the inventory this test " +
                "reads has moved; point the test at the ADR that holds it",
        )

        return adr
            .readLines()
            .map { it.trim() }
            .filter { it.startsWith("| `") }
            .mapNotNull { line ->
                val cells = line.split('|').map { it.trim() }
                if (cells.size < 4) return@mapNotNull null
                val files =
                    Regex("""`([^`]+.kt)`""")
                        .findAll(cells[1])
                        .map { it.groupValues[1] }
                        .toList()
                if (files.isEmpty()) return@mapNotNull null
                Row(files = files, decision = cells[3])
            }
    }

    /** The repository root, one level above the `shared` module. */
    private fun repoRoot(): File =
        File(System.getProperty("commonMain.root"))
            .parentFile
            .parentFile
            .parentFile
            .parentFile
}
