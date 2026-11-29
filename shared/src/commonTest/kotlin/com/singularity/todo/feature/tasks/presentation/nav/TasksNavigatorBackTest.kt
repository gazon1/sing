package com.singularity.todo.feature.tasks.presentation.nav

import androidx.navigation3.runtime.NavBackStack
import com.singularity.todo.feature.nav.TasksRoute
import com.singularity.todo.feature.tasks.domain.model.TaskId
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The side effect that rides along with the pop.
 *
 * The task detail's back press is the navigation's, so the navigation pops the stack —
 * and the draft still has to be written before the entry leaves it. The action
 * registered for the pop is what does that, and it has to run *before* the pop, not
 * after: after the pop the entry is gone, and the write it owed is gone with it.
 *
 * The action belongs to the entry it was registered for: the pop that leaves one
 * route never writes another route's draft.
 */
@Tag("fast")
class TasksNavigatorBackTest {
    @Test
    fun `the registered action runs before the stack is popped`() {
        val stack =
            NavBackStack<TasksRoute>(
                TasksRoute.Detail(TaskId("t1")),
                TasksRoute.Detail(TaskId("t2")),
            )
        val navigator = TasksNavigator(backStack = stack, onExitGraph = {})
        var ran = false
        var sizeWhenItRan = 0

        navigator.registerBeforePop(stack.last()) {
            ran = true
            sizeWhenItRan = stack.size
        }
        navigator.back()

        assertTrue(ran, "the action registered for the pop has to run")
        assertEquals(2, sizeWhenItRan, "the action has to run before the entry leaves the stack")
        assertEquals(1, stack.size, "the pop still happened")
    }

    @Test
    fun `an unregistered action does not run`() {
        val stack =
            NavBackStack<TasksRoute>(
                TasksRoute.Detail(TaskId("t1")),
                TasksRoute.Detail(TaskId("t2")),
            )
        val navigator = TasksNavigator(backStack = stack, onExitGraph = {})
        var ran = false
        val action: () -> Unit = { ran = true }

        navigator.registerBeforePop(stack.last(), action)
        navigator.unregisterBeforePop(stack.last(), action)
        navigator.back()

        assertFalse(ran, "an unregistered action has nothing to run")
    }

    @Test
    fun `popping one route never runs another route's action`() {
        val stack =
            NavBackStack<TasksRoute>(
                TasksRoute.Detail(TaskId("t1")),
                TasksRoute.Detail(TaskId("t2")),
            )
        val navigator = TasksNavigator(backStack = stack, onExitGraph = {})
        var firstRan = 0
        var secondRan = 0

        navigator.registerBeforePop(stack[0]) { firstRan++ }
        navigator.registerBeforePop(stack[1]) { secondRan++ }
        navigator.back()

        assertEquals(0, firstRan, "the route that stays on the stack keeps its draft")
        assertEquals(1, secondRan, "the route that leaves owes the pop its action")
    }

    @Test
    fun `leaving the graph at its start route leaves the actions to the app's pop`() {
        val stack = NavBackStack<TasksRoute>(TasksRoute.Detail(TaskId("t1")))
        var left = false
        val navigator = TasksNavigator(backStack = stack, onExitGraph = { left = true })
        var ran = false

        navigator.registerBeforePop(stack.last()) { ran = true }
        navigator.back()

        assertFalse(ran, "the app's pop runs the actions, not the graph's")
        assertTrue(left, "the graph asked to be left")
    }
}
