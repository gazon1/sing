package com.singularity.todo.feature.nav

import androidx.navigation3.runtime.NavBackStack
import com.singularity.todo.feature.agenda.presentation.nav.AgendaNavigator
import com.singularity.todo.feature.calendar.presentation.nav.CalendarNavigator
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.projects.presentation.nav.ProjectsNavigator
import com.singularity.todo.feature.search.presentation.nav.SearchNavigator
import com.singularity.todo.feature.settings.presentation.nav.SettingsNavigator
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The back behaviour of the nested graphs.
 *
 * ## Why the graphs have no back handler of their own
 *
 * A nested graph used to install a graph-level `SystemBackHandler(enabled = stack.size <= 1)`
 * that asked to be left at the root. That handler sat between the gesture and the
 * navigation, and the navigation's own handler — the one that previews the pop — never
 * saw the gesture at the root (#3299).
 *
 * So the graphs have no handler of their own now, and the root pop is the outer
 * Navigation 3 stack's. What is left for a graph to decide is its *inner* stack: a
 * back press there pops one of the graph's own entries and stays inside the graph.
 *
 * ## What is asserted
 *
 * Two things per graph, and they are the two the removal depends on:
 *
 * - an inner pop pops exactly one entry of the graph's own stack and does not leave
 *   the graph;
 * - at the root the graph asks to be left — the outer stack pops the graph's entry,
 *   and the graph's own stack is not touched.
 *
 * The notes graph is not here: `NotesNavigatorTest` already pins both.
 */
@Tag("fast")
class NestedGraphBackTest {
    @Test
    fun `projects - an inner pop stays inside the graph`() {
        var left = false
        val stack =
            NavBackStack<ProjectsRoute>(
                ProjectsRoute.List,
                ProjectsRoute.Detail(ProjectId("p1")),
            )
        val navigator = ProjectsNavigator(stack) { left = true }

        val outcome = pressBack(stack, navigator::back) { left }

        assertFalse(outcome.leftTheGraph, "an inner pop is not a graph exit")
        assertEquals(1, outcome.stackSize, "one entry leaves the graph's own stack")
    }

    @Test
    fun `projects - at the root the graph asks to be left`() {
        var left = false
        val stack = NavBackStack<ProjectsRoute>(ProjectsRoute.List)
        val navigator = ProjectsNavigator(stack) { left = true }

        val outcome = pressBack(stack, navigator::back) { left }

        assertTrue(outcome.leftTheGraph, "the root has nothing behind it, so the graph asks to be left")
        assertEquals(1, outcome.stackSize, "the app pops the graph's entry, not the graph's stack")
    }

    @Test
    fun `calendar - an inner pop stays inside the graph`() {
        var left = false
        val stack =
            NavBackStack<CalendarRoute>(
                CalendarRoute.Month("2026-10-01"),
                CalendarRoute.Day("2026-10-12"),
            )
        val navigator = CalendarNavigator(stack) { left = true }

        val outcome = pressBack(stack, navigator::back) { left }

        assertFalse(outcome.leftTheGraph, "an inner pop is not a graph exit")
        assertEquals(1, outcome.stackSize, "one entry leaves the graph's own stack")
    }

    @Test
    fun `calendar - at the root the graph asks to be left`() {
        var left = false
        val stack = NavBackStack<CalendarRoute>(CalendarRoute.Month("2026-10-01"))
        val navigator = CalendarNavigator(stack) { left = true }

        val outcome = pressBack(stack, navigator::back) { left }

        assertTrue(outcome.leftTheGraph, "the root has nothing behind it, so the graph asks to be left")
        assertEquals(1, outcome.stackSize, "the app pops the graph's entry, not the graph's stack")
    }

    @Test
    fun `agenda - an inner pop stays inside the graph`() {
        var left = false
        val stack =
            NavBackStack<AgendaStartRoute>(
                AgendaStartRoute.Today,
                AgendaStartRoute.SavedAgendaList,
            )
        val navigator = AgendaNavigator(stack) { left = true }

        val outcome = pressBack(stack, navigator::back) { left }

        assertFalse(outcome.leftTheGraph, "an inner pop is not a graph exit")
        assertEquals(1, outcome.stackSize, "one entry leaves the graph's own stack")
    }

    @Test
    fun `agenda - at the root the graph asks to be left`() {
        var left = false
        val stack = NavBackStack<AgendaStartRoute>(AgendaStartRoute.Today)
        val navigator = AgendaNavigator(stack) { left = true }

        val outcome = pressBack(stack, navigator::back) { left }

        assertTrue(outcome.leftTheGraph, "the root has nothing behind it, so the graph asks to be left")
        assertEquals(1, outcome.stackSize, "the app pops the graph's entry, not the graph's stack")
    }

    @Test
    fun `search - the graph asks to be left`() {
        var left = false
        val navigator = SearchNavigator { left = true }

        navigator.back()

        assertTrue(left, "search is a single screen, so there is nothing to pop inside it")
    }

    @Test
    fun `settings - the graph asks to be left`() {
        var left = false
        val navigator = SettingsNavigator { left = true }

        navigator.back()

        assertTrue(left, "settings is a single screen, so there is nothing to pop inside it")
    }
}

/** What a back press in a nested graph did. */
private class BackOutcome(
    /** Whether the graph asked the app to leave it. */
    val leftTheGraph: Boolean,
    /** How many entries the graph's own stack holds afterwards. */
    val stackSize: Int,
)

/**
 * Presses back in a nested graph.
 *
 * Every nested graph has the same shape: a stack of its own, and a back that either
 * pops one of its entries or asks to be left. The helper is that shape; the graphs
 * differ in what they hold.
 */
private fun pressBack(
    stack: NavBackStack<*>,
    back: () -> Unit,
    leftTheGraph: () -> Boolean,
): BackOutcome {
    back()
    return BackOutcome(leftTheGraph(), stack.size)
}
