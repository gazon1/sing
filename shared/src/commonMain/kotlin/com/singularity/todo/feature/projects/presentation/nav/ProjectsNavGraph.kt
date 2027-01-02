package com.singularity.todo.feature.projects.presentation.nav

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.ui.NavDisplay
import com.singularity.todo.feature.nav.AppDestination
import com.singularity.todo.feature.nav.ProjectsRoute
import com.singularity.todo.feature.nav.rememberAppEntryDecorators
import com.singularity.todo.feature.nav.rememberAppNavBackStack
import com.singularity.todo.feature.nav.screenOrderEntryProvider
import com.singularity.todo.feature.nav.stableContentKey
import com.singularity.todo.feature.projects.presentation.screen.ProjectDetailScreen
import com.singularity.todo.feature.projects.presentation.screen.ProjectEditorScreen
import com.singularity.todo.feature.projects.presentation.screen.ProjectsScreen
import org.koin.compose.koinInject

/**
 * The nested navigation graph of the projects feature.
 *
 * Provides its own [NavBackStack] with [ProjectsRoute] keys, independent of the
 * outer app back stack. Screens inside use [LocalProjectsNavigator] to navigate
 * without manual callbacks.
 *
 * @param start the initial [ProjectsRoute] to show (e.g. [ProjectsRoute.List]).
 * @param onExitGraph called when the nested graph should close. The [AppDestination]
 *   argument, if non-null, is the destination to navigate to in the outer graph.
 * @param modifier compose modifier for the inner [NavDisplay].
 * @param backStack optional pre-created stack. Desktop passes a stack hoisted into
 *   the shell's composition, so the nested state survives a tab switch.
 */
@Composable
fun ProjectsNavGraph(
    start: ProjectsRoute,
    onExitGraph: (AppDestination?) -> Unit,
    modifier: Modifier = Modifier,
    backStack: NavBackStack<ProjectsRoute>? = null,
) {
    val stack: NavBackStack<ProjectsRoute> = backStack ?: rememberAppNavBackStack(start)
    val navigator =
        remember(stack, onExitGraph) {
            ProjectsNavigator(stack, onExitGraph)
        }

    // The menu's tree asks for a project to be opened from outside the graph.
    // The request is picked up here, where the project's screen lives.
    val opener = koinInject<ProjectsOpener>()
    val requested by opener.requested.collectAsStateWithLifecycle()
    LaunchedEffect(requested) {
        requested?.let { request ->
            // A fresh stack: the request is an explicit "open this projects
            // screen", not a step in whatever the user was doing in the graph.
            stack.clear()
            stack.add(ProjectsRoute.List)
            when (request) {
                is ProjectsOpenRequest.List -> Unit
                is ProjectsOpenRequest.Project -> stack.add(ProjectsRoute.Detail(request.projectId))
            }
            opener.consume()
        }
    }
    CompositionLocalProvider(
        LocalProjectsNavigator provides navigator,
    ) {
        // No back handler of the graph's own: the navigation owns the root pop, and
        // a handler here would shadow its predictive-back preview (#3299).

        // The entries of this graph. The place every screen of it is given
        // is read from the navigation when the screen is composed.
        val screenEntryProvider = projectsScreenEntryProvider()
        NavDisplay(
            backStack = stack,
            modifier = modifier,
            onBack = { navigator.back() },
            entryDecorators = rememberAppEntryDecorators(),
            entryProvider =
                screenOrderEntryProvider(stack = stack, entryProvider = screenEntryProvider),
        )
    }
}

/**
 * Builds the [entryProvider][androidx.navigation3.runtime.entryProvider] for the Projects
 * nested graph — the map from each [ProjectsRoute] variant to the screen that renders it.
 */
@Composable
internal fun projectsScreenEntryProvider() =
    entryProvider {
        entry<ProjectsRoute.List>(clazzContentKey = { it.stableContentKey() }) { ProjectsScreen() }
        entry<ProjectsRoute.Editor>(clazzContentKey = { it.stableContentKey() }) { ProjectEditorScreen(it.projectId) }
        entry<ProjectsRoute.Detail>(clazzContentKey = { it.stableContentKey() }) { ProjectDetailScreen(it.projectId) }
    }
