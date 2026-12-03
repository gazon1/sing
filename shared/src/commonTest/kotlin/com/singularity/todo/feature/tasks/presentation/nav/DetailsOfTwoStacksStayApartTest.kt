@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.tasks.presentation.nav

import androidx.compose.runtime.mutableStateOf
import androidx.navigation3.runtime.NavBackStack
import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.coroutines.testScope
import com.singularity.todo.feature.nav.AgendaStartRoute
import com.singularity.todo.feature.nav.AppDestination
import com.singularity.todo.feature.nav.Nav3State
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import com.singularity.todo.feature.tasks.presentation.state.TaskDetailUiState
import com.singularity.todo.feature.tasks.presentation.viewmodel.TaskDetailCoordinator
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.SlotFakes
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.TaskDetailDraftWriter
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.task
import com.singularity.todo.test.fakes.FakeTaskRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Two details that live in *different navigation stacks* keep their drafts apart (#3298).
 *
 * ## The topology that is at stake
 *
 * The acceptance criterion of #3298 names it: "a pop/disposal of detail A never flushes or
 * mutates the draft of detail B, **including when details are present in the start and
 * active top-level stacks simultaneously**".
 *
 * That is the shape the app actually has. `Nav3State` composes the start stack *and* the
 * active top-level stack at the same time (whenever they differ), so a task detail opened
 * from the start tab and a task detail opened from another tab are two entries that are
 * alive at once, each with its own coordinator, its own scope and its own pending edit.
 *
 * The old implementation put every detail's flush callback into one registry on
 * `Nav3State` and ran *all* of them on any pop — so a pop in one stack could write the
 * other stack's draft. The fix is that nothing global knows about a draft any more: the
 * entry's disposal asks its *own* coordinator to flush, and the write is addressed to the
 * row that coordinator owns.
 *
 * ## What is asserted
 *
 * - the topology itself: both stacks are in use, and each of them holds a task detail;
 * - the disposal of the start stack's detail writes that detail's row and only that row —
 *   the other stack's pending edit stays pending and is written by its own disposal.
 */
@Tag("fast")
class DetailsOfTwoStacksStayApartTest {
    @Test
    fun `the start stack and the active top-level stack are in use at the same time`() {
        val state = twoStackState()

        assertEquals(
            listOf(START_ROUTE, TOP_LEVEL_ROUTE),
            state.getTopLevelRoutesInUse(),
            "the navigation has to compose the start stack and the active top-level stack together",
        )
        assertTrue(
            state
                .requireBackStackFor(START_ROUTE)
                .contains(AppDestination.TasksGraph(AppDestination.TasksStartRoute.Detail(TASK_ONE))),
            "the start stack holds the first detail",
        )
        assertTrue(
            state
                .requireBackStackFor(TOP_LEVEL_ROUTE)
                .contains(AppDestination.TasksGraph(AppDestination.TasksStartRoute.Detail(TASK_TWO))),
            "the top-level stack holds the second detail",
        )
    }

    @Test
    fun `the disposal of the start stack's detail does not touch the top-level stack's detail`() =
        runTest {
            val fakes = SlotFakes(taskRepository = { TopologyRecordingRepository(it) })
            val repo = fakes.taskRepo as TopologyRecordingRepository
            repo.seed(task(TASK_ONE.value, title = "First"))
            repo.seed(task(TASK_TWO.value, title = "Second"))

            // The navigation state that holds both details at once.
            twoStackState()

            // One writer, as in production: it is the application-wide singleton.
            val writer = TaskDetailDraftWriter(backgroundScope)

            // One detail per stack, each with its own scope — two entries of two stacks.
            val inStartStack = detail(fakes, writer, TASK_ONE)
            val inTopLevelStack = detail(fakes, writer, TASK_TWO)
            runCurrent()

            // Both details are typed into at the same time.
            inStartStack.coordinator.onIntent(TaskDetailIntent.Domain.TitleChanged("First edited"))
            inTopLevelStack.coordinator.onIntent(TaskDetailIntent.Domain.TitleChanged("Second edited"))
            runCurrent()

            // The start stack's detail leaves the composition: its disposal asks for its
            // own draft.
            inStartStack.coordinator.flushDraft()
            pumpTheWrites()
            inStartStack.scope.close()

            assertEquals(
                listOf(TASK_ONE.value to "First edited"),
                repo.written,
                "the disposal must write the row of its own detail, and only that row",
            )
            assertEquals(
                "Second",
                repo.tasks.value[TASK_TWO.value]?.title,
                "the other stack's detail must not be written by this disposal",
            )
            assertEquals(
                "Second edited",
                titleDraftOf(inTopLevelStack.coordinator),
                "the other stack's pending edit must survive this disposal",
            )

            // The other stack's detail leaves later, and writes its own draft then.
            inTopLevelStack.coordinator.flushDraft()
            pumpTheWrites()
            inTopLevelStack.scope.close()

            assertEquals(
                listOf(TASK_ONE.value to "First edited", TASK_TWO.value to "Second edited"),
                repo.written,
                "each stack's detail writes its own draft, and only its own",
            )
            assertEquals(
                "Second edited",
                repo.tasks.value[TASK_TWO.value]?.title,
                "the second stack's draft has to land when its own disposal asks for it",
            )
        }
}

/** The start stack's top-level route: the agenda's "Today" tab. */
private val START_ROUTE: AppDestination.AgendaGraph = AppDestination.AgendaGraph(AgendaStartRoute.Today)

/** The active top-level route: another agenda tab. */
private val TOP_LEVEL_ROUTE: AppDestination.AgendaGraph = AppDestination.AgendaGraph(AgendaStartRoute.Upcoming)

/** The task the start stack's detail shows. */
private val TASK_ONE = TaskId("t1")

/** The task the active top-level stack's detail shows. */
private val TASK_TWO = TaskId("t2")

/**
 * The two-stack topology the criterion names.
 *
 * The start stack and the active top-level stack differ, so both are in use — and each of
 * them holds a task detail of its own.
 */
private fun twoStackState(): Nav3State =
    Nav3State(
        startRoute = START_ROUTE,
        topLevelRouteState = mutableStateOf(TOP_LEVEL_ROUTE),
        backStacks =
            mapOf(
                START_ROUTE to
                    NavBackStack(
                        START_ROUTE,
                        AppDestination.TasksGraph(AppDestination.TasksStartRoute.Detail(TASK_ONE)),
                    ),
                TOP_LEVEL_ROUTE to
                    NavBackStack(
                        TOP_LEVEL_ROUTE,
                        AppDestination.TasksGraph(AppDestination.TasksStartRoute.Detail(TASK_TWO)),
                    ),
            ),
    )

/**
 * A detail of its own task, with its own scope.
 *
 * The scope is its own job, so closing one stack's detail cannot cancel the other
 * stack's work — the two entries are independent, as two stacks are.
 */
private fun TestScope.detail(
    fakes: SlotFakes,
    writer: TaskDetailDraftWriter,
    taskId: TaskId,
): PendingDetail {
    val scope =
        testScope(
            CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job])),
        )
    val coordinator =
        TaskDetailCoordinator(
            deps = fakes.deps().copy(context = fakes.context().copy(debounceMs = NO_DEBOUNCE)),
            taskId = taskId,
            scope = scope,
            writer = writer,
        )
    return PendingDetail(coordinator, scope)
}

/** The title the detail currently shows in its draft. */
private fun titleDraftOf(detail: TaskDetailCoordinator): String? =
    (detail.stateFlow.value as? TaskDetailUiState.Loaded)?.ui?.titleDraft?.value

/**
 * Lets the writes the writer's scope owns run.
 *
 * The writes live on the writer's scope, which in the test is the background scope — so
 * they are pumped by hand: advance a tick, then run what is due.
 */
private fun TestScope.pumpTheWrites() {
    advanceTimeBy(1)
    runCurrent()
}

/**
 * A debounce long enough that nothing is written before the test asks for it.
 *
 * The test is about what the *disposal* writes, so the debounced write must not happen
 * on its own.
 */
private const val NO_DEBOUNCE = 3_600_000L

/** The detail and the scope that goes with its entry. */
private class PendingDetail(val coordinator: TaskDetailCoordinator, val scope: AutoCloseableCoroutineScope)

/**
 * A repository that records which row every write addressed.
 *
 * The pairs are `(task id, title)` in the order the writes landed — which is what says
 * whose draft was written.
 */
private class TopologyRecordingRepository(currentUser: ProfileAwareCurrentUser) :
    FakeTaskRepository(explicitCurrentUser = currentUser) {
    /** Every write that reached the repository, as `(task id, title)`. */
    val written = mutableListOf<Pair<String, String>>()

    override suspend fun update(item: Task): Result<Task> {
        written += item.id.value to item.title
        return super.update(item)
    }

    override suspend fun updateWith(
        id: TaskId,
        transform: (Task) -> Task,
    ): Result<Task> {
        val result = super.updateWith(id, transform)
        result.getOrNull()?.let { written += it.id.value to it.title }
        return result
    }
}
