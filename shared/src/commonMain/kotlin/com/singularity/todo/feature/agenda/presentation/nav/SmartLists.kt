package com.singularity.todo.feature.agenda.presentation.nav

import com.singularity.todo.feature.nav.AgendaStartRoute

/**
 * The built-in views the app offers as smart lists.
 *
 * The id is what the screen and the tests name a list by; the route is what the
 * list opens. The two are kept apart so that the name of a list is a property
 * of the list and not of the navigation that happens to reach it.
 */
enum class SmartListId {
    Today,
    Upcoming,
    Overdue,
    InProgress,
    FollowUps,
    Blocked,
    Stagnant,
}

/**
 * One smart list: what it is called and the agenda route that opens it.
 *
 * @param id the list's name in the catalogue.
 * @param route the agenda route the list opens.
 */
data class SmartList(
    val id: SmartListId,
    val route: AgendaStartRoute,
)

/**
 * The catalogue of smart lists, in the order the screen shows them.
 *
 * ## Why a catalogue and not a list of rows in the screen
 *
 * The screen is a list of routes, and every route it can open is named here
 * once. That is what makes the set checkable: a test can ask that every list
 * opens a route, that the routes are distinct, and that the two lists whose
 * presets had no caller at all — the in-progress and the follow-up ones — point
 * at the routes that now carry those presets.
 *
 * The order is the one a person reads the day in: today first, then what is
 * coming, then the lists that answer "what is wrong with my work" — overdue,
 * blocked, stagnant — and the two the user curated themselves, in progress and
 * follow-ups.
 */
object SmartLists {
    val all: List<SmartList> =
        listOf(
            SmartList(SmartListId.Today, AgendaStartRoute.Today),
            SmartList(SmartListId.Upcoming, AgendaStartRoute.Upcoming),
            SmartList(SmartListId.Overdue, AgendaStartRoute.Overdue),
            SmartList(SmartListId.InProgress, AgendaStartRoute.InProgress),
            SmartList(SmartListId.FollowUps, AgendaStartRoute.FollowUps),
            SmartList(SmartListId.Blocked, AgendaStartRoute.Blocked),
            SmartList(SmartListId.Stagnant, AgendaStartRoute.Stagnant),
        )

    /** The list with this id, or null when the catalogue does not carry it. */
    fun byId(id: SmartListId): SmartList? = all.firstOrNull { it.id == id }
}
