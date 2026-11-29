package com.singularity.todo.feature.nav

import com.singularity.todo.feature.tasks.domain.model.TaskId
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The side effects that ride along with a pop.
 *
 * A screen registers its action while it is on the screen and forgets it when it
 * leaves: the pop that leaves a screen runs that screen's action, and no other
 * screen's idea of it.
 *
 * The registry is shared by the whole app — the app keeps several back stacks in
 * use at once — so the actions have to be told apart by the entry they belong to.
 */
@Tag("fast")
class BeforePopActionsTest {
    @Test
    fun `a registered action runs with the pop`() {
        val actions = BeforePopActions()
        val entry = TasksRoute.Detail(TaskId("t1"))
        var ran = 0

        actions.register(entry) { ran++ }
        actions.run(entry)

        assertEquals(1, ran, "the action registered for the pop has to run")
    }

    @Test
    fun `an unregistered action does not run`() {
        val actions = BeforePopActions()
        val entry = TasksRoute.Detail(TaskId("t1"))
        var ran = 0
        val action: () -> Unit = { ran++ }

        actions.register(entry, action)
        actions.unregister(entry, action)
        actions.run(entry)

        assertEquals(0, ran, "the screen that registered the action is gone")
    }

    @Test
    fun `an action stays registered for the next pop`() {
        val actions = BeforePopActions()
        val entry = TasksRoute.Detail(TaskId("t1"))
        var ran = 0

        actions.register(entry) { ran++ }
        actions.run(entry)
        actions.run(entry)

        assertEquals(2, ran, "a screen that is still on the screen owes the next pop its action too")
    }

    @Test
    fun `popping one entry never runs another entry's action`() {
        val actions = BeforePopActions()
        val first = TasksRoute.Detail(TaskId("t1"))
        val second = TasksRoute.Detail(TaskId("t2"))
        var firstRan = 0
        var secondRan = 0

        actions.register(first) { firstRan++ }
        actions.register(second) { secondRan++ }
        actions.run(first)

        assertEquals(1, firstRan, "the popped entry's own action has to run")
        assertEquals(0, secondRan, "another entry's action has nothing to do with this pop")
    }

    @Test
    fun `two entries with equal routes are two entries`() {
        val actions = BeforePopActions()
        val first = TasksRoute.Detail(TaskId("t1"))
        val second = TasksRoute.Detail(TaskId("t1"))
        var firstRan = 0
        var secondRan = 0

        actions.register(first) { firstRan++ }
        actions.register(second) { secondRan++ }
        actions.run(first)

        assertEquals(1, firstRan, "the popped entry's own action has to run")
        assertEquals(0, secondRan, "an equal route in another stack is another entry")
    }
}
