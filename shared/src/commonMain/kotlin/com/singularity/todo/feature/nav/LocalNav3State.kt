package com.singularity.todo.feature.nav

import androidx.compose.runtime.compositionLocalOf

/**
 * Provides the app-wide [Nav3State] to any screen that needs to observe tab-reselect events.
 *
 * Placed at the shell level (alongside [LocalAppNavigator]) so screens deep inside a nested
 * graph can reach it without threading the state through every entry provider.
 *
 * Only [TabReselectScrollReset] should read this. Navigation itself goes through
 * [LocalAppNavigator] or the per-graph `LocalXxxNavigator` — reaching into [Nav3State]
 * to mutate `topLevelRoute` bypasses the back-stack bookkeeping [Navigator] performs.
 *
 * It used to carry one more thing: the app-wide registry of the side effects that
 * ride along with a pop. That registry was removed in #3298 — an entry's own
 * disposal asks for its own side effects, so the navigation does not have to know
 * about them.
 */
val LocalNav3State =
    compositionLocalOf<Nav3State> {
        error("Nav3State not provided — wrap with the shell (DesktopShellNav3 / AppShell)")
    }
