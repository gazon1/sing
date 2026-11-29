package com.singularity.todo.feature.tasks.presentation.nav

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.ui.NavDisplay
import com.singularity.todo.feature.nav.AppDestination
import com.singularity.todo.feature.nav.AppNavKey
import com.singularity.todo.feature.nav.BeforePopActions
import com.singularity.todo.feature.nav.LocalNav3State
import com.singularity.todo.feature.nav.TasksRoute
import com.singularity.todo.feature.nav.rememberAppEntryDecorators
import com.singularity.todo.feature.nav.rememberAppNavBackStack
import com.singularity.todo.feature.nav.stableContentKey
import com.singularity.todo.feature.tasks.presentation.screen.TaskCreateScreen
import com.singularity.todo.feature.tasks.presentation.screen.TaskDetailScreen
import kotlinx.collections.immutable.toImmutableSet

/**
 * The nested navigation graph of the tasks feature.
 *
 * Provides its own [NavBackStack] with [TasksRoute] keys, independent of the outer
 * app back stack. Screens inside use [LocalTasksNavigator] to navigate without
 * manual callbacks.
 *
 * ## Why this file is platform-agnostic
 *
 * It used to be an `expect` with an Android and a JVM implementation that differed
 * in four ways: the stack's storage, the system back gesture, the ViewModel-store
 * decorator, and whether a hoisted stack was honoured. Three of those are now a
 * seam — [rememberAppNavBackStack] and the navigation's own back handling — and the
 * fourth turned out to be the same on both platforms (see below). What was left
 * were two copies of the same graph.
 *
 * ## The ViewModel store
 *
 * [rememberViewModelStoreNavEntryDecorator] gives every entry its own ViewModel
 * store. Without it an entry resolves the store of whatever is above it, so two
 * entries of the same graph share one store — and Koin keys a ViewModel by its
 * class alone, so the second entry silently reuses the first one's ViewModel,
 * with the first one's parameters. Measured on Desktop by
 * `NestedEntryViewModelScopeTest`: the Desktop graphs did not have the decorator,
 * and they did share the store.
 *
 * @param start the initial [TasksRoute] to show (e.g. [TasksRoute.Create]).
 * @param onExitGraph called when the nested graph should close. The [AppDestination]
 *   argument, if non-null, is the destination to navigate to in the outer graph.
 * @param graphKey the key of this graph's entry in the outer stack. The app's pop
 *   leaves *that* entry, and the graph's own before-pop actions hang off it — see
 *   [graphExitBridge].
 * @param modifier compose modifier for the inner [NavDisplay].
 * @param backStack optional pre-created stack. Desktop passes a stack hoisted into
 *   the shell's composition, so the nested state survives a tab switch.
 */
@Composable
fun TasksNavGraph(
    start: TasksRoute,
    onExitGraph: (AppDestination?) -> Unit,
    graphKey: AppNavKey,
    modifier: Modifier = Modifier,
    backStack: NavBackStack<TasksRoute>? = null,
) {
    val stack: NavBackStack<TasksRoute> = backStack ?: rememberAppNavBackStack(start)
    // The side effects that ride along with a pop are the app's: the pop that
    // leaves this graph's start route is the app's pop, not the graph's.
    val beforePop = LocalNav3State.current.beforePop
    val navigator =
        remember(stack, onExitGraph, beforePop) {
            TasksNavigator(stack, onExitGraph, beforePop)
        }
    // The app pops this graph's *entry*; the screens inside registered their
    // actions under their own *route*. The bridge is where the two ends meet: it
    // runs the actions of the route that is on top of the graph, and nothing else.
    val bridge = remember(beforePop, stack) { graphExitBridge(beforePop, stack) }
    DisposableEffect(beforePop, graphKey, bridge) {
        beforePop.register(graphKey, bridge)
        onDispose { beforePop.unregister(graphKey, bridge) }
    }
    CompositionLocalProvider(
        LocalTasksNavigator provides navigator,
    ) {
        // No back handler of the graph's own: the handler the navigation installs
        // is the one that shows the platform's predictive-back preview, and a
        // handler registered here would shadow it. Leaving the graph's start
        // route is the app's pop, which pops the graph's entry from the stack
        // this graph was pushed on.
        NavDisplay(
            backStack = stack,
            modifier = modifier,
            onBack = { navigator.back() },
            entryDecorators = rememberAppEntryDecorators(),
            entryProvider = tasksScreenEntryProvider(),
        )
    }
}

/**
 * The bridge between the app's pop and the graph's own before-pop actions.
 *
 * The app's pop leaves the graph's entry in the outer stack; the screens inside
 * registered their actions under their own route in the graph's stack. The route
 * that is on top of the graph is the one that leaves with it — so the bridge runs
 * that route's actions, and no other route's.
 *
 * @param beforePop the app-wide registry the actions live in.
 * @param stack the graph's own back stack.
 */
internal fun graphExitBridge(
    beforePop: BeforePopActions,
    stack: List<TasksRoute>,
): () -> Unit =
    {
        val leaving = stack.lastOrNull()
        if (leaving != null) beforePop.run(leaving)
    }

/**
 * Builds the [entryProvider][androidx.navigation3.runtime.entryProvider] for the Tasks
 * nested graph — the map from each [TasksRoute] variant to the screen that renders it.
 */
@Composable
internal fun tasksScreenEntryProvider() =
    entryProvider {
        entry<TasksRoute.Detail>(clazzContentKey = { it.stableContentKey() }) { route -> TaskDetailScreen(route) }
        entry<TasksRoute.Create>(clazzContentKey = { it.stableContentKey() }) { route ->
            // The route carries a plain `Set` because it is serialized into the
            // saved back stack; the screen takes a persistent set, because a
            // `@Composable` parameter has to be stable for the compiler to skip
            // the recomposition. The conversion is remembered, so the set is
            // built once per route rather than on every recomposition.
            val tagIds = remember(route.tagIds) { route.tagIds.toImmutableSet() }
            // This line is the *only* place a create route's project/tag scope
            // reaches the screen, and therefore the only place the FAB's seed
            // (#1952/#1958) can be dropped. Losing `route.projectId` or
            // `route.tagIds` here compiles, leaves the resolver tests green
            // (they stop at the AppDestination) and makes the whole feature
            // inert — a create screen opened from a project agenda that seeds
            // nothing. `NavStackSeedTest` pins the AppDestination→TasksRoute
            // half of the chain; `TaskCreateViewModelTest` pins the
            // constructor→draft half. This handoff is the seam between them.
            // Named, not positional: four same-shaped arguments read by position
            // is how a project seed becomes a tag seed without anyone noticing.
            TaskCreateScreen(
                initialDueDate = route.initialDueDate,
                draftKey = route.draftKey,
                initialProjectId = route.projectId,
                initialTagIds = tagIds,
            )
        }
    }
