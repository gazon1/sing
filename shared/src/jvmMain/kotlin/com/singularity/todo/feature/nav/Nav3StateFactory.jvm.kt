package com.singularity.todo.feature.nav

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.navigation3.runtime.NavKey

/**
 * JVM Desktop implementation of [rememberNav3State].
 *
 * Uses [rememberInMemoryNavBackStack] — a plain `remember { NavBackStack(key) }`.
 *
 * **Why no SavedStateConfiguration on Desktop:** the desktop window does provide a
 * saved-state registry, but it is in-memory and the desktop app drives no
 * save-and-restore cycle — the `Window` composable never wires the AWT `savedState`
 * parameter. So a `SavedStateConfiguration` would restore nothing:
 * `rememberSerializable` would be indistinguishable from plain `remember` in practice,
 * and the `polymorphic(NavKey::class) { subclass(...) }` block inside it is never
 * consulted. Process death does not exist on Desktop either, so there is nothing to
 * persist in the first place.
 *
 * See `docs/decisions/2026-09-16-nav3-desktop-in-memory-no-savedstate.md`.
 *
 * @see rememberInMemoryNavBackStack
 */
@Composable
actual fun rememberNav3State(): Nav3State {
    // MUST be a member of `topLevelRoutes` — `backStacks` is built from that set, so a
    // startRoute outside it would have no back stack and NavDisplay would receive an
    // empty entry list. `DestinationKind.tabs` uses AgendaGraph(...) instances.
    val startRoute: NavKey = AppDestination.AgendaGraph(AgendaStartRoute.Today)
    val topLevelRoutes: Set<NavKey> =
        DestinationKind.tabs.toSet() + DestinationKind.menuEntries.toSet()

    val topLevelRouteState: MutableState<NavKey> =
        remember(startRoute) {
            mutableStateOf(startRoute)
        }

    val backStacks =
        topLevelRoutes.associateWith { key ->
            // No process death on JVM Desktop. An in-memory NavBackStack survives as long as the
            // Compose composition is alive. The desktop registry is in-memory too and nothing
            // drives its save, so a SavedStateConfiguration would restore nothing AND be a
            // polymorphic-serialization foot-gun.
            rememberInMemoryNavBackStack(key)
        }

    return remember(startRoute, topLevelRoutes) {
        Nav3State(startRoute, topLevelRouteState, backStacks)
    }
}
