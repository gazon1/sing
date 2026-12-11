package com.singularity.todo.feature.agenda.presentation.nav

import com.singularity.todo.feature.agenda.domain.logic.AgendaPresets
import com.singularity.todo.feature.agenda.domain.model.Selector
import com.singularity.todo.feature.nav.AgendaStartRoute
import com.singularity.todo.feature.tasks.domain.model.TaskWorkflowState
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The catalogue of smart lists — the built-in views the app offers.
 *
 * Two of these lists existed as presets with no caller at all: the in-progress and
 * the follow-up ones. They were named in the selector catalogue and in the task
 * vocabulary, and nothing in the app could open them. The catalogue is what gives
 * them a route, and these tests hold that: the two lists point at the routes that
 * carry those presets, so the presets cannot fall back to being unreachable
 * without a test saying so.
 */
@Tag("fast")
class SmartListsTest {
    @Test
    fun `the catalogue names every built-in view`() {
        assertEquals(
            listOf(
                SmartListId.Today,
                SmartListId.Upcoming,
                SmartListId.Overdue,
                SmartListId.InProgress,
                SmartListId.FollowUps,
                SmartListId.Blocked,
                SmartListId.Stagnant,
            ),
            SmartLists.all.map { it.id },
        )
    }

    @Test
    fun `every list opens a route of its own`() {
        val routes = SmartLists.all.map { it.route }
        assertEquals(
            routes.size,
            routes.distinct().size,
            "Two smart lists open the same route: $routes",
        )
    }

    @Test
    fun `the in-progress list opens the route that carries the in-progress preset`() {
        val list = SmartLists.byId(SmartListId.InProgress)
        assertEquals(AgendaStartRoute.InProgress, list?.route)
        assertEquals(AgendaPresets.byInProgress(), AgendaStartRoute.InProgress.toDefinition())
    }

    @Test
    fun `the follow-up list opens the route that carries the follow-up preset`() {
        val list = SmartLists.byId(SmartListId.FollowUps)
        assertEquals(AgendaStartRoute.FollowUps, list?.route)
        assertEquals(AgendaPresets.byFollowUp(), AgendaStartRoute.FollowUps.toDefinition())
    }

    /**
     * The in-progress list holds the work in flight and nothing else: the state
     * stays on a task after it is closed, so the preset has to exclude the closed
     * ones itself.
     */
    @Test
    fun `the in-progress preset selects the work in flight`() {
        val selector = AgendaPresets.byInProgress().sections.single().selector
        assertEquals(
            Selector.WorkflowState(TaskWorkflowState.InProgress),
            selector,
        )
    }

    /** The follow-up list holds the tasks that follow another one. */
    @Test
    fun `the follow-up preset selects the follow-ups`() {
        val selector = AgendaPresets.byFollowUp().sections.single().selector
        assertEquals(
            Selector.FollowUp,
            selector,
        )
    }

    /**
     * Every route the catalogue opens is one the agenda can render.
     *
     * The route mapping is the exhaustive `when` that turns a route into a screen;
     * a route the catalogue names but the mapping does not know would open nothing.
     */
    @Test
    fun `every catalogue route has a definition`() {
        SmartLists.all.forEach { list ->
            assertTrue(
                list.route.toDefinition().sections.isNotEmpty(),
                "The smart list ${list.id} opens ${list.route}, which has no agenda to show.",
            )
        }
    }
}
