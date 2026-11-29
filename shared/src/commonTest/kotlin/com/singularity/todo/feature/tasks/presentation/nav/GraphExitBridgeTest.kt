package com.singularity.todo.feature.tasks.presentation.nav

import androidx.navigation3.runtime.NavBackStack
import com.singularity.todo.feature.nav.BeforePopActions
import com.singularity.todo.feature.nav.TasksRoute
import com.singularity.todo.feature.tasks.domain.model.TaskId
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The bridge between the app's pop and the graph's own before-pop actions.
 *
 * The app pops the graph's *entry* in the outer stack; the screens inside registered
 * their actions under their own *route* in the graph's stack. The route that is on top
 * of the graph is the one that leaves with it.
 */
@Tag("fast")
class GraphExitBridgeTest {
    @Test
    fun `the app's pop runs the actions of the route that is on top`() {
        val beforePop = BeforePopActions()
        val stack = NavBackStack<TasksRoute>(TasksRoute.Detail(TaskId("t1")))
        var ran = 0

        beforePop.register(stack.last()) { ran++ }
        graphExitBridge(beforePop, stack)()

        assertEquals(1, ran, "the route that leaves with the graph owes the pop its action")
    }

    @Test
    fun `the app's pop runs no other route's action`() {
        val beforePop = BeforePopActions()
        val stack =
            NavBackStack<TasksRoute>(
                TasksRoute.Detail(TaskId("t1")),
                TasksRoute.Detail(TaskId("t2")),
            )
        var firstRan = 0
        var secondRan = 0

        beforePop.register(stack[0]) { firstRan++ }
        beforePop.register(stack[1]) { secondRan++ }
        graphExitBridge(beforePop, stack)()

        assertEquals(0, firstRan, "another route's action has nothing to do with this pop")
        assertEquals(1, secondRan, "the route that is on top owes the pop its action")
    }
}
