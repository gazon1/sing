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
 * recorded for it. A policy that only says "these four do" and nothing about
 * the rest is a policy a fifth screen can break by accident — and a focus request is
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
 * ## The inventory is read per call site, not per file
 *
 * The table's rows are call sites, and the reader counts calls. A comparison of
 * *file paths* cannot see the difference the table makes: a second
 * `RequestPrimaryInputFocus()` inside `SearchScreen.kt` — a screen that is already
 * in the table — leaves the set of paths unchanged, and the extra request ships
 * with a green build. The same blind spot hides a second `.tabMovesFocus()` in the
 * title, and a `.requestFocus()` in a file the table names for a *different*
 * reason.
 *
 * So the counts are compared: how many times a file asks for the focus, how many
 * times it clears it, and how many times it takes the Tab key away. A request and
 * a `clearFocus()` are counted apart — giving the focus back is not taking it —
 * and the expected numbers come from the ADR's rows, never from a list held in
 * this file.
 *
 * ## Hand-backs are inventory too
 *
 * A `clearFocus()` is a call site of the focus system: it is where the focus
 * goes back, and a screen that does it without the table saying so is a screen
 * whose focus behaviour nobody wrote down. So the hand-backs are counted like the
 * requests — a file that clears the focus has to be named by a row that records a
 * hand-back, and a row that names one file has to match how many times that file
 * clears it. A row that marks a screen as taking no focus cannot stand in for a
 * hand-back row, or the mark would hide the call behind it.
 *
 * One row of the table names several files — the rich text's own dialogs — and
 * such a row records the group of call sites rather than their number: the table
 * has no count of them to compare with. What it does say is that the group clears
 * the focus at all, and that is what the reader asks of it.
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

    /**
     * The one component allowed to take the Tab key away from the document.
     *
     * The ADR's traversal table names the *workflow* ("Task capture form") and
     * not the file, so the file is named here; the *number* of overrides comes
     * from the ADR, which marks exactly one workflow as overridden.
     */
    private val titleComponent = "feature/tasks/presentation/components/detail/TaskTitleRow.kt"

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
        val viaHelper = helperCallers()

        val marked =
            inventoryRows()
                .filter { it.kind == Kind.AUTOFOCUS }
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
                .filter { it.kind == Kind.NONE }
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
        val counts = tabOverrideCounts()

        val problems = tabOverrideProblems(counts)

        assertTrue(
            problems.isEmpty(),
            problems.joinToString("\n") { "  - $it" } +
                "\n\nThe Tab key is overridden in a component other than the task title. The " +
                "override belongs to the component whose own contract says the key means " +
                "something else; a global one would take the key away from the rich " +
                "editor, where it indents.",
        )

        assertEquals(
            overriddenWorkflows(),
            counts.values.sum(),
            "the number of Tab overrides in the production code does not match the number " +
                "of workflows the ADR marks as overridden",
        )
    }

    @Test
    fun `every inventory row is matched by the call it describes`() {
        val problems = inventoryViolations(inventoryRows(), callSites())

        assertTrue(
            problems.isEmpty(),
            "the ADR's inventory and the production focus call sites disagree:\n" +
                problems.joinToString("\n") { "  - $it" } +
                "\n\nEach row of the table is one call site. A file that asks for the focus " +
                "twice has two call sites, and the table has to say so — an extra request " +
                "in a file that is already listed is exactly what a list of file paths " +
                "cannot see.",
        )
    }

    // ── the blind spot a comparison of file paths had ──────────────────────────

    @Test
    fun `an extra call in a registered file is invisible to a comparison of file paths`() {
        val rows =
            listOf(
                Row(listOf("feature/search/SearchScreen.kt"), "**Autofocus**", Kind.AUTOFOCUS),
            )
        val sites =
            mapOf(
                "feature/search/SearchScreen.kt" to CallSites(autofocus = 2, requests = 0, clears = 0),
            )

        // The old comparison: a set of file paths. The extra call leaves it unchanged.
        val filesAsPaths = sites.filterValues { it.autofocus > 0 }.keys.toSet()
        val markedAsPaths = rows.flatMap { it.files }.toSet()

        assertEquals(
            markedAsPaths,
            filesAsPaths,
            "the fixture must keep the file-path comparison blind, or it proves nothing: " +
                "the extra call is in a file the table already names",
        )

        // The count-based comparison sees it.
        val problems = inventoryViolations(rows, sites)

        assertTrue(
            problems.any { it.contains("RequestPrimaryInputFocus") },
            "an extra autofocus call in a registered file must be reported; the problems " +
                "were: $problems",
        )
    }

    @Test
    fun `an extra focus request in a registered file is reported`() {
        val rows =
            listOf(
                Row(
                    listOf("feature/tasks/presentation/components/detail/TaskDescriptionField.kt"),
                    "**User action only**",
                    Kind.REQUEST,
                ),
            )
        val sites =
            mapOf(
                "feature/tasks/presentation/components/detail/TaskDescriptionField.kt" to
                    CallSites(autofocus = 0, requests = 2, clears = 0),
            )

        val problems = inventoryViolations(rows, sites)

        assertTrue(
            problems.any { it.contains("request") },
            "an extra focus request in a registered file must be reported; the problems " +
                "were: $problems",
        )
    }

    @Test
    fun `a call in a file the inventory does not name is reported`() {
        val rows =
            listOf(
                Row(listOf("feature/search/SearchScreen.kt"), "**Autofocus**", Kind.AUTOFOCUS),
            )
        val sites =
            mapOf(
                "feature/search/SearchScreen.kt" to CallSites(autofocus = 1, requests = 0, clears = 0),
                "feature/notes/presentation/screen/NotesListScreen.kt" to
                    CallSites(autofocus = 1, requests = 0, clears = 0),
            )

        val problems = inventoryViolations(rows, sites)

        assertTrue(
            problems.any { it.contains("NotesListScreen.kt") },
            "a call in a file the inventory does not name must be reported; the problems " +
                "were: $problems",
        )
    }

    @Test
    fun `a removed call site is reported`() {
        val rows =
            listOf(
                Row(listOf("feature/search/SearchScreen.kt"), "**Autofocus**", Kind.AUTOFOCUS),
            )
        val sites =
            mapOf(
                "feature/search/SearchScreen.kt" to CallSites(autofocus = 0, requests = 0, clears = 0),
            )

        val problems = inventoryViolations(rows, sites)

        assertTrue(
            problems.any { it.contains("SearchScreen.kt") },
            "a removed call site must be reported; the problems were: $problems",
        )
    }

    @Test
    fun `a cleared focus is not a request for the focus`() {
        val rows =
            listOf(
                Row(
                    listOf("feature/projects/presentation/screen/ProjectDetailBody.kt"),
                    "**User action only**",
                    Kind.CLEAR,
                ),
            )
        val sites =
            mapOf(
                "feature/projects/presentation/screen/ProjectDetailBody.kt" to
                    CallSites(autofocus = 0, requests = 0, clears = 1),
            )

        assertEquals(
            emptyList(),
            inventoryViolations(rows, sites),
            "a file that only gives the focus back is not a file that asks for it",
        )
    }

    @Test
    fun `an extra clear in a registered file is reported`() {
        val rows =
            listOf(
                Row(
                    listOf("feature/search/SearchScreen.kt"),
                    "**User action only**",
                    Kind.CLEAR,
                ),
            )
        val sites =
            mapOf(
                "feature/search/SearchScreen.kt" to CallSites(autofocus = 0, requests = 0, clears = 2),
            )

        val problems = inventoryViolations(rows, sites)

        assertTrue(
            problems.any { it.contains("clearFocus") },
            "a second clearFocus() in a file the table names must be reported; the problems " +
                "were: $problems",
        )
    }

    @Test
    fun `a removed clear is reported`() {
        val rows =
            listOf(
                Row(
                    listOf("feature/projects/presentation/screen/ProjectDetailBody.kt"),
                    "**User action only**",
                    Kind.CLEAR,
                ),
            )
        val sites =
            mapOf(
                "feature/projects/presentation/screen/ProjectDetailBody.kt" to
                    CallSites(autofocus = 0, requests = 0, clears = 0),
            )

        val problems = inventoryViolations(rows, sites)

        assertTrue(
            problems.any { it.contains("ProjectDetailBody.kt") },
            "a clearFocus() that is gone must leave the table's hand-back reported; the " +
                "problems were: $problems",
        )
    }

    @Test
    fun `a clear in a file the inventory does not name is reported`() {
        val rows =
            listOf(
                Row(listOf("feature/search/SearchScreen.kt"), "**Autofocus**", Kind.AUTOFOCUS),
            )
        val sites =
            mapOf(
                "feature/search/SearchScreen.kt" to CallSites(autofocus = 1, requests = 0, clears = 0),
                "feature/projects/presentation/screen/ProjectDetailBody.kt" to
                    CallSites(autofocus = 0, requests = 0, clears = 1),
            )

        val problems = inventoryViolations(rows, sites)

        assertTrue(
            problems.any { it.contains("ProjectDetailBody.kt") },
            "a clearFocus() in a file the table does not name must be reported; the problems " +
                "were: $problems",
        )
    }

    @Test
    fun `a clear in a file marked as taking no focus is reported`() {
        val rows =
            listOf(
                Row(
                    listOf("feature/notes/presentation/screen/NotesListScreen.kt"),
                    "**No autofocus**",
                    Kind.NONE,
                ),
            )
        val sites =
            mapOf(
                "feature/notes/presentation/screen/NotesListScreen.kt" to
                    CallSites(autofocus = 0, requests = 0, clears = 1),
            )

        val problems = inventoryViolations(rows, sites)

        assertTrue(
            problems.any { it.contains("NotesListScreen.kt") && it.contains("clear") },
            "a file marked as taking no focus must not hide a clearFocus() behind that mark; " +
                "the problems were: $problems",
        )
    }

    @Test
    fun `a row that names several files records the group, not the count inside it`() {
        val rows =
            listOf(
                Row(
                    listOf(
                        "core/ui/rich/LinkUrlDialog.kt",
                        "core/ui/rich/InternalLinkPickerSheet.kt",
                    ),
                    "**User action only**",
                    Kind.CLEAR,
                ),
            )
        val sites =
            mapOf(
                "core/ui/rich/LinkUrlDialog.kt" to CallSites(autofocus = 0, requests = 0, clears = 3),
                "core/ui/rich/InternalLinkPickerSheet.kt" to
                    CallSites(autofocus = 0, requests = 0, clears = 1),
            )

        assertEquals(
            emptyList(),
            inventoryViolations(rows, sites),
            "a row that names several files records the group of call sites, not their " +
                "number; the count inside such a group is not in the table to compare with",
        )
    }

    @Test
    fun `an extra tab override in the title is reported`() {
        val problems = tabOverrideProblems(mapOf(titleComponent to 2))

        assertTrue(
            problems.any { it.contains("2 time(s)") },
            "a second Tab override in the title must be reported; the problems were: $problems",
        )
    }

    // ── the readers ───────────────────────────────────────────────────────────

    /** What a production file asks of the focus system. */
    private data class CallSites(val autofocus: Int, val requests: Int, val clears: Int)

    /** The kind of focus call an inventory row records. */
    private enum class Kind { AUTOFOCUS, REQUEST, CLEAR, NONE }

    /** One row of the ADR's inventory table. */
    private data class Row(val files: List<String>, val decision: String, val kind: Kind)

    /** The focus calls every production file makes, keyed by path. */
    private fun callSites(): Map<String, CallSites> =
        SourceScan.productionSources
            .map { relativePath(it.file) to it.text }
            .filter { (path, _) -> path != policyHelper }
            .mapNotNull { (path, text) ->
                val sites = callSitesIn(text)
                if (sites.autofocus == 0 && sites.requests == 0 && sites.clears == 0) null else path to sites
            }.toMap()

    /** The production files that ask for the focus, as paths relative to the package root. */
    private fun askingForFocus(): List<String> =
        callSites()
            .filterValues { it.autofocus > 0 || it.requests > 0 }
            .keys
            .sorted()

    /** The files that call the policy helper. */
    private fun helperCallers(): Set<String> =
        callSites()
            .filterValues { it.autofocus > 0 }
            .keys

    /** The files that take the Tab key away from the document, with the number of overrides. */
    private fun tabOverrideCounts(): Map<String, Int> =
        SourceScan.productionSources
            .map { relativePath(it.file) to it.text }
            .filter { (path, _) -> path != traversalHelper }
            .mapNotNull { (path, text) ->
                val count = countOf(text, ".tabMovesFocus()")
                if (count == 0) null else path to count
            }.toMap()

    /** The focus calls a source makes: a request, a user action and a hand-back apart. */
    private fun callSitesIn(text: String): CallSites =
        CallSites(
            autofocus = countOf(text, "RequestPrimaryInputFocus("),
            requests = countOf(text, ".requestFocus()"),
            clears = countOf(text, ".clearFocus()"),
        )

    /** How many times [needle] occurs in [text]. */
    private fun countOf(
        text: String,
        needle: String,
    ): Int {
        var count = 0
        var index = text.indexOf(needle)
        while (index >= 0) {
            count++
            index = text.indexOf(needle, index + needle.length)
        }
        return count
    }

    /**
     * What does not add up between the ADR's inventory and the production code.
     *
     * An empty list means the two agree: every row is matched by the call it
     * describes, and every call is named by a row.
     */
    private fun inventoryViolations(
        rows: List<Row>,
        sites: Map<String, CallSites>,
    ): List<String> {
        val problems = mutableListOf<String>()
        val named = rows.flatMap { it.files }.toSet()

        sites
            .filterValues { it.autofocus > 0 || it.requests > 0 || it.clears > 0 }
            .filterKeys { it !in named }
            .forEach { (file, counts) ->
                problems +=
                    "$file touches the focus (${counts.autofocus} autofocus, " +
                    "${counts.requests} request, ${counts.clears} clear) and no inventory " +
                    "row names it"
            }

        // A file that gives the focus back has to be described by a hand-back row. A row
        // that says the screen takes no focus cannot stand in for one: the file would
        // clear the focus behind the mark and the table would say nothing about it.
        sites.forEach { (file, counts) ->
            if (counts.clears > 0 && rows.none { it.kind == Kind.CLEAR && file in it.files }) {
                problems +=
                    "$file clears the focus, and the inventory records no hand-back for it"
            }
        }

        rows.forEach { row ->
            row.files.forEach { file ->
                val counts = sites[file] ?: CallSites(autofocus = 0, requests = 0, clears = 0)
                problems += countProblems(rows, row, file, counts)
            }
        }

        return problems.distinct()
    }

    /** The mismatch between one inventory row and the calls in the file it names. */
    private fun countProblems(
        rows: List<Row>,
        row: Row,
        file: String,
        counts: CallSites,
    ): List<String> =
        when (row.kind) {
            Kind.AUTOFOCUS -> {
                val expected = rows.count { it.kind == Kind.AUTOFOCUS && file in it.files }
                if (counts.autofocus == expected) {
                    emptyList()
                } else {
                    listOf(
                        "$file makes ${counts.autofocus} RequestPrimaryInputFocus() call(s) " +
                            "and the inventory records $expected",
                    )
                }
            }

            Kind.REQUEST -> {
                val expected = rows.count { it.kind == Kind.REQUEST && file in it.files }
                if (counts.requests == expected) {
                    emptyList()
                } else {
                    listOf(
                        "$file makes ${counts.requests} focus request(s) and the inventory " +
                            "records $expected",
                    )
                }
            }

            Kind.CLEAR -> {
                clearProblems(rows, file, counts)
            }

            Kind.NONE -> {
                val asksSomewhere =
                    rows.any { (it.kind == Kind.AUTOFOCUS || it.kind == Kind.REQUEST) && file in it.files }
                if (!asksSomewhere && (counts.autofocus > 0 || counts.requests > 0)) {
                    listOf("$file is marked as taking no focus and asks for it anyway")
                } else {
                    emptyList()
                }
            }
        }

    /**
     * The mismatch between the hand-backs the table records and the ones the code makes.
     *
     * A row that names one file records one call site, so the number of `clearFocus()`
     * calls in that file has to be the number of such rows. A row that names several
     * files records the group of call sites rather than their number — the table has no
     * count of them to compare with — and what it does say is that the group clears the
     * focus at all.
     */
    private fun clearProblems(
        rows: List<Row>,
        file: String,
        counts: CallSites,
    ): List<String> {
        val expected = rows.count { it.kind == Kind.CLEAR && it.files.size == 1 && file in it.files }
        val group = rows.any { it.kind == Kind.CLEAR && it.files.size > 1 && file in it.files }

        return when {
            group && counts.clears > 0 -> {
                emptyList()
            }

            group -> {
                listOf("$file clears no focus, and the inventory records a hand-back")
            }

            counts.clears == expected -> {
                emptyList()
            }

            else -> {
                listOf(
                    "$file makes ${counts.clears} clearFocus() call(s) and the inventory " +
                        "records $expected",
                )
            }
        }
    }

    /** What does not add up between the ADR's traversal table and the production code. */
    private fun tabOverrideProblems(counts: Map<String, Int>): List<String> {
        val problems = mutableListOf<String>()
        counts.forEach { (file, count) ->
            if (file != titleComponent) {
                problems += "$file overrides the Tab key; only the task title may"
            }
            if (count != 1) {
                problems += "$file overrides the Tab key $count time(s); the title overrides it once"
            }
        }
        if (counts.keys.isNotEmpty() && titleComponent !in counts) {
            problems += "the task title no longer overrides the Tab key"
        }
        return problems
    }

    /** The path of [file] relative to the `com/singularity/todo` package root. */
    private fun relativePath(file: File): String {
        val path = file.path.replace(File.separatorChar, '/')
        val root =
            SourceScan.productionRoots().firstOrNull {
                path.startsWith(it.path.replace(File.separatorChar, '/'))
            } ?: error("the file $path is not under any production root")
        return path.removePrefix(root.path.replace(File.separatorChar, '/')).removePrefix("/")
    }

    /** The rows of the ADR's inventory table, read from the ADR itself. */
    private fun inventoryRows(): List<Row> {
        val adr = adrFile()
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
                Row(
                    files = files,
                    decision = cells[3],
                    kind = kindOf(cells[1], cells[3], cells.getOrElse(4) { "" }),
                )
            }
    }

    /** The kind of call an inventory row records: a request, a hand-back, or neither. */
    private fun kindOf(
        callSite: String,
        decision: String,
        why: String,
    ): Kind =
        when {
            decision.startsWith("**Autofocus") -> Kind.AUTOFOCUS

            decision.startsWith("**No autofocus") -> Kind.NONE

            callSite.contains("clearFocus") ||
                why.contains("clear the focus") ||
                why.contains("clears the focus") -> Kind.CLEAR

            else -> Kind.REQUEST
        }

    /** The number of workflows the ADR's traversal table marks as overridden. */
    private fun overriddenWorkflows(): Int =
        adrFile()
            .readLines()
            .map { it.trim() }
            .filter { it.startsWith("| ") && !it.startsWith("| `") }
            .map { it.split('|').map { cell -> cell.trim() } }
            .count { cells -> cells.size == 5 && cells[3].startsWith("**Yes") }

    /** The ADR that holds the inventory. */
    private fun adrFile(): File =
        File(
            repoRoot(),
            "docs/decisions/2026-12-24-desktop-primary-input-focus-policy.md",
        )

    /** The repository root, one level above the `shared` module. */
    private fun repoRoot(): File =
        File(System.getProperty("commonMain.root"))
            .parentFile
            .parentFile
            .parentFile
            .parentFile
}
