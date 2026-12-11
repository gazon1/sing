package com.singularity.todo.feature.nav

import com.singularity.todo.feature.agenda.SavedAgendaViewId
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.tags.TagId
import kotlinx.serialization.Serializable

/**
 * Start routes for the Agenda nested graph.
 * Used by [AppDestination.AgendaGraph] to parameterise the start of the agenda.
 */
@Serializable
sealed interface AgendaStartRoute : AppNavKey {
    /**
     * Inbox — the tasks with no due date.
     *
     * One of the three bottom-bar agenda tabs, and the three are disjoint:
     * an undated task is here and nowhere else, today's and the overdue
     * ones are in [Today], and what is coming is in [Upcoming].
     */
    @Serializable
    data object Inbox : AgendaStartRoute

    /** Today — only today's tasks with overdue at top. */
    @Serializable
    data object Today : AgendaStartRoute

    /**
     * Upcoming — tomorrow and every day after it, grouped by date.
     *
     * Disjoint from [Today], which owns the overdue and today's tasks, and from
     * [Inbox], which owns the undated ones. There is no far edge: the tab is the
     * complete feed of future dated tasks.
     */
    @Serializable
    data object Upcoming : AgendaStartRoute

    /** All tasks for a specific project. */
    @Serializable
    data class Project(val projectId: ProjectId) : AgendaStartRoute

    /** All tasks with a specific tag. */
    @Serializable
    data class Tag(val tagId: TagId) : AgendaStartRoute

    /** All tasks matching all of the given tags (matchAll). */
    @Serializable
    data class Tags(val tagIds: Set<TagId>) : AgendaStartRoute

    /** Saved views list. */
    @Serializable
    data object SavedAgendaList : AgendaStartRoute

    /** Display the tasks matching a saved view's definition. */
    @Serializable
    data class SavedAgendaResults(val viewId: SavedAgendaViewId) : AgendaStartRoute

    /** Edit a specific saved view. */
    @Serializable
    data class SavedAgendaEdit(val viewId: SavedAgendaViewId) : AgendaStartRoute

    /** Create a new saved view, optionally seeded from an existing [AgendaDefinition]. */
    @Serializable
    data object SavedAgendaCreate : AgendaStartRoute

    /** All tasks blocked by an unfinished dependency. */
    @Serializable
    data object Blocked : AgendaStartRoute

    /** Stagnant tasks — undated, incomplete, and untouched for at least 21 days. */
    @Serializable
    data object Stagnant : AgendaStartRoute

    /**
     * Overdue tasks only — past their due date and still open.
     *
     * Used by the Statistics health drill-down to navigate directly to overdue tasks
     * rather than to [Today], which shows all today's tasks with overdue at the top.
     * The distinction matters because the Today tab's title and prefill context differ.
     */
    @Serializable
    data object Overdue : AgendaStartRoute

    /**
     * The smart lists — the built-in views the app offers in one place.
     *
     * The screen is a list of routes, not a list of tasks: each row opens the
     * agenda the row names. It exists so that the built-in views are reachable
     * by name, instead of only through the tab bar and the Statistics drill-down.
     */
    @Serializable
    data object SmartLists : AgendaStartRoute

    /**
     * The tasks the user marked as being worked on now.
     *
     * The state stays on the task after it is closed, so this list holds work
     * that is still to do.
     */
    @Serializable
    data object InProgress : AgendaStartRoute

    /**
     * The tasks that follow up on another task.
     *
     * The other projection of the dependency table: an ordering relation, not a
     * reason to wait.
     */
    @Serializable
    data object FollowUps : AgendaStartRoute
}
