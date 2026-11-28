@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.tasks.presentation.nav

import androidx.compose.runtime.mutableStateOf
import androidx.navigation3.runtime.NavBackStack
import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.coroutines.PersistenceScope
import com.singularity.todo.feature.nav.AgendaStartRoute
import com.singularity.todo.feature.nav.AppDestination
import com.singularity.todo.feature.nav.BeforePopActions
import com.singularity.todo.feature.nav.Nav3State
import com.singularity.todo.feature.nav.Navigator
import com.singularity.todo.feature.nav.TasksRoute
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.SlotFakes
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.TaskDraftSlot
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.TaskSource
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.task
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.testSlotScope
import com.singularity.todo.test.fakes.FakeTaskRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The draft a pop flushes has to land — even though the pop destroys the screen the
 * draft belonged to (#3292).
 *
 * ## What is asserted
 *
 * The pop runs the screen's side effect and then removes the entry. The entry's
 * ViewModel goes with it, and its scope goes with the ViewModel. A write that was
 * still in flight when the entry was destroyed therefore never finished, and the
 * title the person typed was gone — the pop that was supposed to keep it threw it
 * away.
 *
 * So the write belongs to the application, not to the screen: it is started on a
 * scope the pop does not cancel, and it lands whether or not the screen is still
 * there.
 *
 * ## Why the write is held open
 *
 * The gate in [GatedTaskRepository] is what makes this test about a *pending* write
 * rather than about a debounce that happened to land earlier. The write is in flight
 * — it has reached the repository and is waiting there — while the entry that asked
 * for it is destroyed. A write that belonged to that entry would be cancelled at
 * that moment; this one is not.
 *
 * ## Both pop paths
 *
 * The detail's draft is flushed by two different pops, and both have to keep it: the
 * graph's own pop (the one that pops the detail inside the nested graph) and the
 * app's pop of the graph's entry (the one that leaves the whole graph, through the
 * exit bridge).
 */
@Tag("fast")
class DraftSurvivesThePopTest {
    @Test
    fun `the graph's own pop writes the draft even when the entry is destroyed`() =
        runTest {
            val draft = pendingDraft()
            val beforePop = BeforePopActions()
            val stack =
                NavBackStack<TasksRoute>(
                    TasksRoute.Detail(TaskId("t0")),
                    TasksRoute.Detail(TaskId("t1")),
                )
            val navigator = TasksNavigator(backStack = stack, onExitGraph = {}, beforePop = beforePop)
            beforePop.register(stack.last()) { draft.slot.flush() }

            // The pop: the flush runs, and the write it starts waits at the gate.
            navigator.back()
            runCurrent()
            assertEquals(1, draft.repo.writes, "the pop has to start the write")

            // The entry is gone, and with it the screen that owned the draft.
            draft.screenScope.close()

            // The write is released, and it lands.
            draft.repo.release()
            pumpTheWrite()

            assertEquals(
                "Edited",
                draft.repo.tasks.value["t1"]
                    ?.title,
                "the draft has to survive the pop that destroyed its screen",
            )
        }

    @Test
    fun `the app's pop of the graph's entry writes the draft even when the entry is destroyed`() =
        runTest {
            val draft = pendingDraft()
            val innerStack = NavBackStack<TasksRoute>(TasksRoute.Detail(TaskId("t1")))
            // The screen inside the graph registered its action under its own route.
            val beforePop = BeforePopActions()
            beforePop.register(innerStack.last()) { draft.slot.flush() }

            // The app pops the graph's *entry*; the bridge runs the actions of the
            // route that is on top of the graph — the detail's flush.
            val agenda = AppDestination.AgendaGraph(AgendaStartRoute.Today)
            val graphKey = AppDestination.TasksGraph(AppDestination.TasksStartRoute.Detail(TaskId("t1")))
            val state =
                Nav3State(
                    startRoute = agenda,
                    topLevelRouteState = mutableStateOf(agenda),
                    backStacks = mapOf(agenda to NavBackStack(agenda, graphKey)),
                )
            // The app's own registry — the one `Nav3State.goBack` runs.
            state.beforePop.register(graphKey, graphExitBridge(beforePop, innerStack))

            Navigator(state).goBack()
            runCurrent()
            assertEquals(1, draft.repo.writes, "the pop has to start the write")

            // The entry is gone, and with it the screen that owned the draft.
            draft.screenScope.close()

            // The write is released, and it lands.
            draft.repo.release()
            pumpTheWrite()

            assertEquals(
                "Edited",
                draft.repo.tasks.value["t1"]
                    ?.title,
                "the draft has to survive the pop that destroyed its screen",
            )
        }
}

/**
 * Which write belongs to the screen and which belongs to the application.
 *
 * The write a pop asks for outlives the screen that typed it — that is the whole
 * point of [PersistenceScope]. What must *not* outlive the screen is the screen's
 * own reaction to the write: a ViewModel that has been torn down has no business
 * being told that a write landed.
 */
@Tag("fast")
class DraftWriteLifecycleTest {
    @Test
    fun `an ordinary write belongs to the screen and dies with it`() =
        runTest {
            val draft = pendingDraft()

            // The collector has to be listening before the edit reaches it: the flow
            // has no replay, so an edit typed before the subscription is dropped.
            runCurrent()
            draft.slot.onIntent(TaskDetailIntent.Domain.TitleChanged("Edited"))
            advanceTimeBy(DEBOUNCE_PLUS_SETTLE)
            runCurrent()
            assertEquals(1, draft.repo.writes, "the debounce has to start the write")

            // The screen is gone, and the write it started goes with it.
            draft.screenScope.close()
            draft.repo.release()
            pumpTheWrite()

            assertEquals(
                "Original",
                draft.repo.tasks.value["t1"]
                    ?.title,
                "a write that belongs to the screen is cancelled with the screen",
            )
        }

    @Test
    fun `a write that outlives the screen does not report to it`() =
        runTest {
            var saved = 0
            val draft = pendingDraft(onSaved = { saved++ })

            // The pop's flush: the write goes to the application's scope.
            draft.slot.flush()
            runCurrent()
            assertEquals(1, draft.repo.writes, "the flush has to start the write")

            // The screen is gone before the write lands.
            draft.screenScope.close()
            draft.repo.release()
            pumpTheWrite()

            assertEquals(
                "Edited",
                draft.repo.tasks.value["t1"]
                    ?.title,
                "the write the pop asked for has to land",
            )
            assertEquals(
                0,
                saved,
                "a screen that is no longer there must not be told that a write landed",
            )
        }
}

/**
 * A detail screen with a typed title, and the write that title's flush starts
 * held open at the repository.
 */
private fun TestScope.pendingDraft(onSaved: () -> Unit = {}): PendingDraft {
    val fakes = SlotFakes(taskRepository = { GatedTaskRepository(it) })
    val repo = fakes.taskRepo as GatedTaskRepository
    fakes.taskRepo.seed(task("t1", title = "Original"))
    val source = TaskSource(task("t1", title = "Original"))
    // The screen's own scope: the one the ViewModel owns, and the one the pop's
    // destruction cancels. It gets its own [Job] on purpose — a scope that shares
    // the persistence scope's job would take the write down with it, and the test
    // would prove nothing.
    val screenScope =
        testSlotScope(
            CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job])),
        )
    val slot =
        TaskDraftSlot(
            core = fakes.core(),
            context = fakes.context(),
            scope = screenScope,
            persistScope = backgroundScope,
            taskFlow = source.state,
            onError = {},
            onSaved = onSaved,
        )
    slot.seed("Original", "")
    slot.onIntent(TaskDetailIntent.Domain.TitleChanged("Edited"))
    return PendingDraft(repo, slot, screenScope)
}

/**
 * Lets the released write run.
 *
 * The write lives on the application's persistence scope, which in the test is the
 * background scope — and `advanceUntilIdle` stops as soon as only background work
 * is left, so it would return before the write had landed. The pump the slot tests
 * use runs it: advance a tick, then run what is due.
 */
private fun TestScope.pumpTheWrite() {
    advanceTimeBy(1)
    runCurrent()
}

/** Virtual time past the 300ms debounce the slot is configured with. */
private const val DEBOUNCE_PLUS_SETTLE = 400L

/** The screen, its draft, and the write that is waiting to be let through. */
private class PendingDraft(
    val repo: GatedTaskRepository,
    val slot: TaskDraftSlot,
    val screenScope: AutoCloseableCoroutineScope,
)

/**
 * A repository whose writes wait for the test to let them through.
 *
 * The gate is the whole point: the write is *in flight* while the entry that asked
 * for it is destroyed, so a write that belonged to that entry would be cancelled
 * with it and the title would be lost.
 */
private class GatedTaskRepository(currentUser: ProfileAwareCurrentUser) :
    FakeTaskRepository(explicitCurrentUser = currentUser) {
    private val gate = CompletableDeferred<Unit>()

    /** How many writes reached the repository. */
    var writes = 0
        private set

    /** Lets the held write through. */
    fun release() {
        gate.complete(Unit)
    }

    override suspend fun update(item: Task): Result<Task> {
        writes++
        gate.await()
        return super.update(item)
    }
}
