package com.singularity.todo.feature.nav

import androidx.compose.runtime.mutableStateOf
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey

/**
 * The one builder the [Nav3State] tests use.
 *
 * The state has three moving parts — the start route, the route the state is on, and
 * one back stack per top-level route — and every test that needs a state spelled all
 * three out. A second spelling is a second thing to keep in step with the first, and a
 * test that means to build "a tab whose stack is empty" and builds "a tab with an
 * empty stack plus one key" instead is a test that proves something else.
 *
 * The shapes the navigation state can be in are named here, so a test reads as the
 * scenario it is:
 *
 * - [tab] — a tab whose stack holds its own route: the normal shape;
 * - [emptyTab] — a tab whose stack is empty: the state the shell has to recover;
 * - [malformedTab] — a tab whose stack holds a route that is not its own: the state
 *   the back-navigation fallback exists for.
 *
 * The builder lives in the test sources on purpose: the production constructor of
 * [Nav3State] stays `internal`, and a test builder in production code would widen it.
 *
 * @param startRoute the route the state starts on. It is the first tab unless another
 *   tab is added.
 */
internal class Nav3StateBuilder(
    private val startRoute: AppNavKey = AppDestination.AgendaGraph(AgendaStartRoute.Today),
) {
    private val stacks = LinkedHashMap<NavKey, NavBackStack<NavKey>>()
    private var activeRoute: NavKey = startRoute

    init {
        tab(startRoute)
    }

    /**
     * A tab whose stack holds its own route, plus any [extra] keys on top of it.
     *
     * @param extra the keys the stack holds above the tab's own route — the nested
     *   screens a tab can be on.
     */
    fun tab(
        route: AppNavKey,
        vararg extra: AppNavKey,
    ): Nav3StateBuilder =
        apply {
            stacks[route] = NavBackStack<NavKey>(route, *extra)
        }

    /** A tab whose stack is empty — the state the shell has to recover. */
    fun emptyTab(route: AppNavKey): Nav3StateBuilder =
        apply {
            stacks[route] = NavBackStack<NavKey>(route).apply { clear() }
        }

    /**
     * A tab whose stack holds a route that is not its own — a malformed stack.
     *
     * The stack holds [AppDestination.Settings], which is a route of the application
     * but not of this tab: the tab's own route is missing, so the stack has no root
     * to go back to.
     */
    fun malformedTab(route: AppNavKey): Nav3StateBuilder =
        apply {
            stacks[route] =
                NavBackStack<NavKey>(route).apply {
                    clear()
                    add(AppDestination.Settings)
                }
        }

    /** The route the state is on — the tab the shell shows. */
    fun active(route: NavKey): Nav3StateBuilder =
        apply {
            activeRoute = route
        }

    /**
     * A state whose start route has no back stack — the shape [Nav3State] refuses.
     *
     * The start route is a tab by default; this takes it away, so the state is built
     * from a start route that no stack belongs to.
     */
    fun withoutStartTab(): Nav3StateBuilder =
        apply {
            stacks.remove(startRoute)
        }

    /** The state the builder describes. */
    fun build(): Nav3State =
        Nav3State(
            startRoute = startRoute,
            topLevelRouteState = mutableStateOf(activeRoute),
            backStacks = stacks.toMap(),
        )
}
