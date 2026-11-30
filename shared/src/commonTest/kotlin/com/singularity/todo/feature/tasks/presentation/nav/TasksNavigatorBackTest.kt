package com.singularity.todo.feature.tasks.presentation.nav

import androidx.navigation3.runtime.NavBackStack
import com.singularity.todo.feature.nav.TasksRoute
import com.singularity.todo.feature.tasks.domain.model.TaskId
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The graph's own back behaviour.
 *
 * The task detail's back press is the navigation's: the graph pops its own stack, and
 * at its root the navigation asks the app to leave the graph. Nothing about the draft
 * rides along any more — the entry writes its own draft when it leaves the
 * composition (#3298) — so all this has to do is pop the right thing.
 *
 * The graph asks to be left at its start route; the app's pop is what actually leaves
 * it. That is the same shape the other graphs have, and it is what lets the outer
 * Navigation 3 stack own the root pop and its predictive preview (#3299).
 */
@Tag("fast")
class TasksNavigatorBackTest {
    @Test
    fun `back pops one entry of the graph's own stack`() {
        val stack =
            NavBackStack<TasksRoute>(
                TasksRoute.Detail(TaskId("t1")),
                TasksRoute.Detail(TaskId("t2")),
            )
        var left = false
        val navigator = TasksNavigator(backStack = stack, onExitGraph = { left = true })

        navigator.back()

        assertEquals(1, stack.size, "one entry leaves the stack")
        assertEquals(TasksRoute.Detail(TaskId("t1")), stack.last(), "the entry below stays")
        assertTrue(!left, "an inner pop does not leave the graph")
    }

    @Test
    fun `back at the start route asks to leave the graph`() {
        val stack = NavBackStack<TasksRoute>(TasksRoute.Detail(TaskId("t1")))
        var left = false
        val navigator = TasksNavigator(backStack = stack, onExitGraph = { left = true })

        navigator.back()

        assertTrue(left, "the graph asks to be left")
        assertEquals(1, stack.size, "the graph's own stack is the app's to pop")
    }
}
