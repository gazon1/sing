package com.singularity.todo.feature.tasks.presentation.screen

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import com.singularity.todo.core.platform.TimeZoneProvider
import com.singularity.todo.core.platform.todayAt
import com.singularity.todo.feature.nav.TasksRoute
import com.singularity.todo.feature.tasks.presentation.viewmodel.TaskDetailCoordinator
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import kotlin.time.Clock

/**
 * Task detail screen — navigation entry for the tasks nested navigation graph.
 */
@Composable
fun TaskDetailScreen(
    route: TasksRoute.Detail,
    modifier: Modifier = Modifier,
) {
    // The route, not the task id: the route also says which saved agenda view the
    // task was opened from, and the reminder set on the task points back at it.
    val coordinator: TaskDetailCoordinator = koinViewModel { parametersOf(route) }
    // The nav entry resolves "now" once and hands it down. The detail screen and
    // the editor nested inside it must agree about what "now" is, and reading the
    // clock in each of them would leave two independent answers (#91).
    val clock: Clock = koinInject()
    // The zone the days are counted in: the app's own, so that the date a
    // command writes is the date the person reads on their own clock.
    val timeZone: TimeZoneProvider = koinInject()
    // The date "schedule for today" means is the date of the moment the
    // command runs, and not the date the screen was opened on: a task detail
    // that stays open across the local midnight would otherwise write
    // yesterday's date. The provider is remembered — the commands are not
    // rebuilt on every recomposition — and it reads the clock when it is
    // asked.
    val today = remember(clock, timeZone) { { todayAt(clock, timeZone.current()) } }
    TaskDetailContent(
        coordinator = coordinator,
        modifier = modifier,
        now = clock.now(),
        today = today,
    )
}
