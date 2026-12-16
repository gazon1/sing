package com.singularity.todo.arch

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Every clickable in the audited features names a semantics role.
 *
 * ## What the rule is protecting
 *
 * A clickable with no role is announced as a bare "clickable": the user is
 * told the element can be activated but not what activating it does. The
 * accessibility issues that asked for this (#2104, #2105) list the features
 * the rule covers, and the acceptance criterion they share is mechanical —
 * *every* clickable call in these features names a role.
 *
 * ## Why this is a scan
 *
 * Nothing in the type system forbids a clickable without a role. The
 * violation is a line that compiles perfectly and reads sensibly:
 * `Modifier.clickable { onClick() }`. A reviewer has to remember to look for
 * it, and the next composable in the file is where the eye goes.
 *
 * ## What is matched
 *
 * The call and its argument list, with the comments and the string literals
 * blanked out first ([KotlinText.stripCode]) — a KDoc that mentions
 * `.clickable(` is prose, not a call. The role may be written in any of the
 * forms Compose accepts (`role = Role.Button`) as long as the call itself
 * names it: the role has to be an argument of the call, not a word that
 * happens to sit inside it. A `role` in a nested lambda —
 * `clickable(onClick = { semantics { role = Role.Button } })` — belongs to that
 * lambda and does not make the clickable a named node, so it does not satisfy
 * the rule (see [RoleArgumentScan], whose own cases are pinned by
 * [RoleArgumentScanTest]).
 */
@Tag("fast")
class ClickableRoleConventionTest {
    /**
     * The features the two accessibility briefs cover.
     *
     * #2105: calendar, calendar-sync, settings, time-tracking.
     * #2104: notes, projects, tags, search, statistics, profile, checklist,
     * attachments, agenda, generated UI.
     */
    private val auditedFeatures =
        listOf(
            "agenda",
            "attachments",
            "calendar",
            "calendarSync",
            "checklist",
            "genui",
            "notes",
            "profile",
            "projects",
            "search",
            "settings",
            "statistics",
            "tags",
            "timetracking",
        )

    @Test
    fun `every clickable in the audited features names a role`() {
        val offenders = mutableListOf<String>()
        var scanned = 0

        SourceScan.productionFiles().forEach { file ->
            val path = file.path.replace('\\', '/')
            if (auditedFeatures.none { path.contains("/feature/$it/") }) return@forEach
            val source = KotlinText.stripCode(file.readText())
            CLICKABLE.findAll(source).forEach { match ->
                scanned++
                val open = source.indexOf('(', match.range.first)
                val close = SourceScan.closingParen(source, open)
                val arguments =
                    if (close < 0) source.substring(open + 1) else source.substring(open + 1, close)
                if (!RoleArgumentScan.isNamedArgument(arguments)) {
                    offenders += "$path: ${match.value} without a role"
                }
            }
        }

        assertTrue(
            offenders.isEmpty(),
            "These clickables announce themselves as a bare \"clickable\" — name a role:\n" +
                offenders.joinToString("\n"),
        )
        // A scan that sees nothing passes vacuously. The floor says the scan
        // really walked the audited features: the clickables are many.
        assertTrue(
            scanned >= 40,
            "the scan found only $scanned clickables in the audited features — " +
                "the scope or the pattern is wrong, and the rule is vacuous",
        )
    }

    /**
     * Every toggle in the audited features names a semantics role too.
     *
     * A toggle is the same kind of control as a clickable, and it has more to
     * say: it carries a state. `Modifier.toggleable` without a role announces
     * a bare switch with no answer to "what am I switching?", and the switch
     * that carries no role is exactly how a row of tags ended up with two
     * competing checkboxes — the row said "checkbox" without saying whether
     * the tag was chosen, and the box inside it said it on its own.
     */
    @Test
    fun `every toggle in the audited features names a role`() {
        val offenders = mutableListOf<String>()
        var scanned = 0

        SourceScan.productionFiles().forEach { file ->
            val path = file.path.replace('\\', '/')
            if (auditedFeatures.none { path.contains("/feature/$it/") }) return@forEach
            val source = KotlinText.stripCode(file.readText())
            TOGGLEABLE.findAll(source).forEach { match ->
                scanned++
                val open = source.indexOf('(', match.range.first)
                val close = SourceScan.closingParen(source, open)
                val arguments =
                    if (close < 0) source.substring(open + 1) else source.substring(open + 1, close)
                if (!RoleArgumentScan.isNamedArgument(arguments)) {
                    offenders += "$path: ${match.value} without a role"
                }
            }
        }

        assertTrue(
            offenders.isEmpty(),
            "These toggles announce themselves without a role — name one:\n" +
                offenders.joinToString("\n"),
        )
        // A scan that sees nothing passes vacuously: the toggles the audited
        // features use are few, and one of them has to be there for the rule
        // to mean anything.
        assertTrue(
            scanned >= 1,
            "the scan found no toggle in the audited features — the scope or the " +
                "pattern is wrong, and the rule is vacuous",
        )
    }

    private companion object {
        /** The two Compose entry points that make a node activatable. */
        val CLICKABLE = Regex("""\b(combinedClickable|clickable)\s*\(""")

        /** The Compose entry point that makes a node a switch. */
        val TOGGLEABLE = Regex("""\btoggleable\s*\(""")
    }
}
