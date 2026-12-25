package com.singularity.todo.arch

import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The path of a call site key: the file's path, without the source set it is in.
 *
 * The key of a call site names the source set it belongs to and the path of the
 * file in it, and the two are separated by `::`. A key that names no source set
 * is a path already — the fixtures the tests read are paths — and it is
 * returned as it is.
 */
private fun pathOf(key: String): String = FocusCallSiteReader.pathOf(key)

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
 * hand-back, and the number of times that file clears it has to be the number the
 * table records. A row that marks a screen as taking no focus cannot stand in for
 * a hand-back row, or the mark would hide the call behind it.
 *
 * ## Every row carries a count, and the count is exact
 *
 * A row that records a call site says how many calls of that kind the file
 * holds: one for the search field's autofocus, two for the dialog that clears the
 * focus twice. The reader compares that number with the number the code makes —
 * not "at least one", which a second `clearFocus()` in a file the table already
 * names would satisfy. A group of calls may be recorded in one row (a file with
 * three hand-backs is one row with the number three), and a row that names several
 * files records the same number for each of them.
 *
 * ## What the scan reads
 *
 * The scan reads the production sources of every module the app is built from:
 * `:shared`'s `commonMain`, the desktop shell's JVM sources and the Android
 * shell's `main`. A focus call in a shell is a focus call like any other, and a
 * scan that stops at `:shared` reports green about code it never read.
 *
 * The test source sets are not read. A test asks for the focus on purpose — to
 * prove that a screen does *not* take it — and a test's own setup is not a call
 * site of the product's policy.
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

        val unrecorded = asking.filterNot { key -> inventoryRows().any { it.names(key) } }.sorted()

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
            viaHelper.map { pathOf(it) }.distinct().sorted(),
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

        val offending =
            askingForFocus()
                .filter { key -> none.any { file -> pathOf(file) == pathOf(key) } }
                .sorted()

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
                Row(listOf("feature/search/SearchScreen.kt"), "**Autofocus**", Kind.AUTOFOCUS, count = 1),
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
                    count = 1,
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
                Row(listOf("feature/search/SearchScreen.kt"), "**Autofocus**", Kind.AUTOFOCUS, count = 1),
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
                Row(listOf("feature/search/SearchScreen.kt"), "**Autofocus**", Kind.AUTOFOCUS, count = 1),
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
                    count = 1,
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
                    count = 1,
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
                    count = 1,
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
                Row(listOf("feature/search/SearchScreen.kt"), "**Autofocus**", Kind.AUTOFOCUS, count = 1),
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
                    count = 0,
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
    fun `a row that names several files records an exact count for each of them`() {
        val rows =
            listOf(
                Row(
                    listOf(
                        "core/ui/rich/LinkUrlDialog.kt",
                        "core/ui/rich/InternalLinkPickerSheet.kt",
                    ),
                    "**User action only**",
                    Kind.CLEAR,
                    count = 1,
                ),
            )
        val sites =
            mapOf(
                "core/ui/rich/LinkUrlDialog.kt" to CallSites(autofocus = 0, requests = 0, clears = 1),
                "core/ui/rich/InternalLinkPickerSheet.kt" to
                    CallSites(autofocus = 0, requests = 0, clears = 1),
            )

        assertEquals(
            emptyList(),
            inventoryViolations(rows, sites),
            "a row that names several files records that number for each of them, and both " +
                "files make exactly one hand-back",
        )
    }

    @Test
    fun `an extra clear in a registered group is reported`() {
        val rows =
            listOf(
                Row(
                    listOf(
                        "core/ui/rich/LinkUrlDialog.kt",
                        "core/ui/rich/InternalLinkPickerSheet.kt",
                    ),
                    "**User action only**",
                    Kind.CLEAR,
                    count = 1,
                ),
            )
        val sites =
            mapOf(
                "core/ui/rich/LinkUrlDialog.kt" to CallSites(autofocus = 0, requests = 0, clears = 2),
                "core/ui/rich/InternalLinkPickerSheet.kt" to
                    CallSites(autofocus = 0, requests = 0, clears = 1),
            )

        val problems = inventoryViolations(rows, sites)

        assertTrue(
            problems.any { it.contains("clearFocus") && it.contains("LinkUrlDialog.kt") },
            "a second clearFocus() in a file of a group the table names with a count of one " +
                "must be reported — a group that only has to clear the focus *at all* is " +
                "what a count of one is meant to replace; the problems were: $problems",
        )
    }

    @Test
    fun `a missing clear is reported when the inventory records one`() {
        val rows =
            listOf(
                Row(
                    listOf("core/ui/rich/LinkUrlDialog.kt"),
                    "**User action only**",
                    Kind.CLEAR,
                    count = 3,
                ),
            )
        val sites =
            mapOf(
                "core/ui/rich/LinkUrlDialog.kt" to CallSites(autofocus = 0, requests = 0, clears = 1),
            )

        val problems = inventoryViolations(rows, sites)

        assertTrue(
            problems.any { it.contains("clearFocus") && it.contains("LinkUrlDialog.kt") },
            "one hand-back must not satisfy a row that records three — the number in the row " +
                "is the number of call sites, not the number of rows; the problems were: " +
                "$problems",
        )
    }

    @Test
    fun `a clear in an unregistered file is reported`() {
        val rows =
            listOf(
                Row(listOf("feature/search/SearchScreen.kt"), "**Autofocus**", Kind.AUTOFOCUS, count = 1),
            )
        val sites =
            mapOf(
                "feature/search/SearchScreen.kt" to CallSites(autofocus = 1, requests = 0, clears = 0),
                "core/ui/rich/LinkUrlDialog.kt" to CallSites(autofocus = 0, requests = 0, clears = 1),
            )

        val problems = inventoryViolations(rows, sites)

        assertTrue(
            problems.any { it.contains("LinkUrlDialog.kt") },
            "a clearFocus() in a file the table does not name must be reported; the problems " +
                "were: $problems",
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

    /** The kind of focus call an inventory row records. */
    private enum class Kind { AUTOFOCUS, REQUEST, CLEAR, NONE }

    /** The kinds of row that record a request for the focus. */
    private val askingKinds = setOf(Kind.AUTOFOCUS, Kind.REQUEST)

    /**
     * One row of the ADR's inventory table.
     *
     * [count] is the number of calls of the row's kind the file(s) the row names hold. It is
     * the number the reader compares the production code against, so a row that says one and a
     * file that makes two is a mismatch the build reports.
     */
    private data class Row(val files: List<String>, val decision: String, val kind: Kind, val count: Int) {
        /**
         * Whether this row names the call site [key].
         *
         * A row names a file by its path — `feature/search/SearchScreen.kt` — and a call site
         * carries the source set it is in as well. The two are compared by the path, and a row
         * that names the source set too (`shared.commonMain::feature/search/SearchScreen.kt`)
         * names exactly one call site.
         */
        fun names(key: String): Boolean = files.any { file -> file == key || pathOf(file) == pathOf(key) }
    }

    /** The focus calls every production file makes, keyed by source set and path. */
    private fun callSites(): Map<String, CallSites> = FocusCallSiteReader.callSites(SourceScan.productionRootList())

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

    /**
     * The Tab override: the modifier that takes the Tab key away from the document.
     *
     * The name and the parenthesis make it the modifier — the spacing between them is
     * Kotlin's, and `tabMovesFocus ()` is the same modifier.
     */
    private val tabOverrideCall = Regex("""\.\s*tabMovesFocus\s*\(""")

    /** The files that take the Tab key away from the document, with the number of overrides. */
    private fun tabOverrideCounts(): Map<String, Int> =
        SourceScan.productionSources
            .map { FocusCallSiteReader.keyOf(it.file, SourceScan.productionRootList()) to it.text }
            .filter { (key, _) -> pathOf(key) != traversalHelper }
            .mapNotNull { (key, text) ->
                val count = FocusCallSiteReader.countCalls(KotlinText.stripCode(text), tabOverrideCall)
                if (count == 0) null else key to count
            }.toMap()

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

        sites
            .filterValues { it.autofocus > 0 || it.requests > 0 || it.clears > 0 }
            .filterKeys { key -> rows.none { it.names(key) } }
            .forEach { (key, counts) ->
                problems +=
                    "$key touches the focus (${counts.autofocus} autofocus, " +
                    "${counts.requests} request, ${counts.clears} clear) and no inventory " +
                    "row names it"
            }

        // A file that gives the focus back has to be described by a hand-back row. A row
        // that says the screen takes no focus cannot stand in for one: the file would
        // clear the focus behind the mark and the table would say nothing about it.
        sites.forEach { (key, counts) ->
            if (counts.clears > 0 && rows.none { it.kind == Kind.CLEAR && it.names(key) }) {
                problems +=
                    "$key clears the focus, and the inventory records no hand-back for it"
            }
        }

        // The counts themselves. Every file the table names and every file the code touches is
        // checked: the table's numbers against the code's numbers, kind by kind. A file the table
        // does not name is reported above; a file it names too often, too rarely or not at all
        // is reported here.
        rows.flatMap { it.files }.distinct().forEach { file ->
            val matching = sitesOf(file, sites)
            if (matching.size > 1) {
                // Two source sets hold a file of the same name, and the table names the
                // file. Which of the two the row is about is not something the table can
                // say by path alone, so the row has to name the source set.
                problems +=
                    "the inventory names $file, but ${matching.size} source sets hold it: " +
                    matching.keys.sorted().joinToString(", ") +
                    " — name the source set in the row"
                return@forEach
            }
            val counts = matching.values.firstOrNull() ?: CallSites(autofocus = 0, requests = 0, clears = 0)
            problems += countProblems(rows, file, counts)
        }

        return problems.distinct()
    }

    /**
     * The call sites a file names: the ones whose path is the file's path, and the one whose
     * key is the file itself when the row names the source set as well.
     */
    private fun sitesOf(
        file: String,
        sites: Map<String, CallSites>,
    ): Map<String, CallSites> = sites.filterKeys { key -> key == file || pathOf(key) == pathOf(file) }

    /** The mismatch between one inventory row and the calls in the file it names. */
    private fun countProblems(
        rows: List<Row>,
        file: String,
        counts: CallSites,
    ): List<String> {
        val problems = mutableListOf<String>()

        val expectedAutofocus = expectedCount(rows, file, Kind.AUTOFOCUS)
        if (counts.autofocus != expectedAutofocus) {
            problems +=
                "$file makes ${counts.autofocus} RequestPrimaryInputFocus() call(s) " +
                "and the inventory records $expectedAutofocus"
        }

        val expectedRequests = expectedCount(rows, file, Kind.REQUEST)
        if (counts.requests != expectedRequests) {
            problems +=
                "$file makes ${counts.requests} focus request(s) and the inventory " +
                "records $expectedRequests"
        }

        val expectedClears = expectedCount(rows, file, Kind.CLEAR)
        if (counts.clears != expectedClears) {
            problems +=
                "$file makes ${counts.clears} clearFocus() call(s) and the inventory " +
                "records $expectedClears"
        }

        // A screen marked as taking no focus may not ask for it — and the mark may not stand in
        // for a hand-back either: a `clearFocus()` behind a *No autofocus* row is a call the
        // table does not record, and the counts above say so as well.
        val markedAsTakingNoFocus = rows.any { it.kind == Kind.NONE && file in it.files }
        val asksSomewhere = rows.any { it.kind in askingKinds && file in it.files }
        val asksForFocus = counts.autofocus > 0 || counts.requests > 0
        val contradictsItsMark = markedAsTakingNoFocus && !asksSomewhere
        if (contradictsItsMark && asksForFocus) {
            problems += "$file is marked as taking no focus and asks for it anyway"
        }

        return problems
    }

    /**
     * The number of calls of [kind] the table records for [file].
     *
     * The sum of the counts of the rows that record that kind for that file: a row may name
     * several files, and then it records that number for each of them, and a file may have
     * several rows of the same kind, and then their numbers add up.
     */
    private fun expectedCount(
        rows: List<Row>,
        file: String,
        kind: Kind,
    ): Int =
        rows
            .filter { it.kind == kind && file in it.files }
            .sumOf { it.count }

    /** What does not add up between the ADR's traversal table and the production code. */
    private fun tabOverrideProblems(counts: Map<String, Int>): List<String> {
        val problems = mutableListOf<String>()
        counts.forEach { (key, count) ->
            val file = pathOf(key)
            if (file != titleComponent) {
                problems += "$key overrides the Tab key; only the task title may"
            }
            if (count != 1) {
                problems += "$key overrides the Tab key $count time(s); the title overrides it once"
            }
        }
        if (counts.keys.isNotEmpty() && counts.keys.none { pathOf(it) == titleComponent }) {
            problems += "the task title no longer overrides the Tab key"
        }
        return problems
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
                val count =
                    assertNotNull(
                        cells.getOrNull(4)?.toIntOrNull(),
                        "the inventory row for ${files.joinToString()} has no exact call " +
                            "count — the table records how many calls of the kind it names, " +
                            "and a row without a number cannot be compared with the code",
                    )
                Row(
                    files = files,
                    decision = cells[3],
                    kind = kindOf(cells[1], cells[3], cells.getOrElse(5) { "" }),
                    count = count,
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
