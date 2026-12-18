package com.singularity.todo.feature.agenda.domain

import com.singularity.todo.feature.agenda.domain.logic.AgendaGroupClosure
import com.singularity.todo.feature.agenda.domain.logic.AgendaGroupedRow
import com.singularity.todo.feature.agenda.domain.model.AgendaRowItem
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The closure of a group of tasks: a group stands together, and every row
 * knows how deep it sits in it.
 *
 * Two rules are checked by every test here: **no row is lost** and **no row
 * appears twice**. A row that disappears from the agenda is a task the user
 * cannot see and cannot act on, and nothing in the UI would say so.
 */
@Tag("fast")
class AgendaGroupClosureTest {
    @Test
    fun `a child follows its parent`() {
        val grouped =
            AgendaGroupClosure.group(
                listOf(
                    row("parent", parent = null),
                    row("child", parent = "parent"),
                ),
            )

        assertEquals(listOf("parent", "child"), grouped.map { it.row.task.id.value })
        assertEquals(listOf(0, 1), grouped.map { it.depth })
    }

    @Test
    fun `a group nests as deep as it goes`() {
        val grouped =
            AgendaGroupClosure.group(
                listOf(
                    row("root", parent = null),
                    row("middle", parent = "root"),
                    row("leaf", parent = "middle"),
                ),
            )

        assertEquals(listOf("root", "middle", "leaf"), grouped.map { it.row.task.id.value })
        assertEquals(listOf(0, 1, 2), grouped.map { it.depth })
    }

    @Test
    fun `a child whose parent is not in the section stands on its own`() {
        val grouped =
            AgendaGroupClosure.group(
                listOf(
                    row("child", parent = "parent-elsewhere"),
                    row("other", parent = null),
                ),
            )

        assertEquals(listOf("child", "other"), grouped.map { it.row.task.id.value })
        assertEquals(listOf(0, 0), grouped.map { it.depth })
    }

    @Test
    fun `the rows that are in no group keep their order`() {
        val grouped =
            AgendaGroupClosure.group(
                listOf(
                    row("first", parent = null),
                    row("second", parent = null),
                    row("third", parent = null),
                ),
            )

        assertEquals(listOf("first", "second", "third"), grouped.map { it.row.task.id.value })
        assertEquals(listOf(0, 0, 0), grouped.map { it.depth })
    }

    @Test
    fun `an empty list groups to nothing`() {
        assertEquals(emptyList(), AgendaGroupClosure.group(emptyList()))
    }

    @Test
    fun `a single row stands alone`() {
        val grouped = AgendaGroupClosure.group(listOf(row("only", parent = null)))

        assertEquals(listOf("only"), grouped.map { it.row.task.id.value })
        assertEquals(listOf(0), grouped.map { it.depth })
    }

    @Test
    fun `disconnected groups stand side by side`() {
        val grouped =
            AgendaGroupClosure.group(
                listOf(
                    row("a-root", parent = null),
                    row("a-child", parent = "a-root"),
                    row("b-root", parent = null),
                    row("b-child", parent = "b-root"),
                ),
            )

        assertEquals(
            listOf("a-root", "a-child", "b-root", "b-child"),
            grouped.map { it.row.task.id.value },
        )
        assertEquals(listOf(0, 1, 0, 1), grouped.map { it.depth })
    }

    @Test
    fun `several children of one parent all come back`() {
        val grouped =
            AgendaGroupClosure.group(
                listOf(
                    row("parent", parent = null),
                    row("first", parent = "parent"),
                    row("second", parent = "parent"),
                    row("third", parent = "parent"),
                ),
            )

        assertEquals(
            listOf("parent", "first", "second", "third"),
            grouped.map { it.row.task.id.value },
        )
        assertEquals(listOf(0, 1, 1, 1), grouped.map { it.depth })
    }

    @Test
    fun `a two-row cycle is shown without losing a row`() {
        val grouped =
            AgendaGroupClosure.group(
                listOf(
                    row("a", parent = "b"),
                    row("b", parent = "a"),
                ),
            )

        assertEveryRowCameBack(grouped, listOf("a", "b"))
    }

    @Test
    fun `a three-row cycle is shown without losing a row`() {
        val grouped =
            AgendaGroupClosure.group(
                listOf(
                    row("a", parent = "c"),
                    row("b", parent = "a"),
                    row("c", parent = "b"),
                ),
            )

        assertEveryRowCameBack(grouped, listOf("a", "b", "c"))
    }

    @Test
    fun `a row whose parent is in a cycle still comes back`() {
        // The child used to disappear: the leftovers of a cycle were put on the
        // screen as roots, and nothing walked the rows hanging under them.
        val grouped =
            AgendaGroupClosure.group(
                listOf(
                    row("a", parent = "b"),
                    row("b", parent = "a"),
                    row("child", parent = "a"),
                ),
            )

        assertEveryRowCameBack(grouped, listOf("a", "b", "child"))
        assertTrue(
            grouped.first { it.row.task.id.value == "child" }.depth >
                grouped.first { it.row.task.id.value == "a" }.depth,
            "the child of a cyclic row must still be walked as a descendant",
        )
    }

    @Test
    fun `several rows under a cyclic row all come back`() {
        val grouped =
            AgendaGroupClosure.group(
                listOf(
                    row("a", parent = "b"),
                    row("b", parent = "a"),
                    row("first", parent = "a"),
                    row("second", parent = "a"),
                ),
            )

        assertEveryRowCameBack(grouped, listOf("a", "b", "first", "second"))
        assertTrue(
            grouped.first { it.row.task.id.value == "first" }.depth >
                grouped.first { it.row.task.id.value == "a" }.depth,
            "the rows under a cyclic row must still be walked as descendants",
        )
    }

    @Test
    fun `a chain of rows under a cycle all comes back`() {
        val grouped =
            AgendaGroupClosure.group(
                listOf(
                    row("a", parent = "b"),
                    row("b", parent = "a"),
                    row("child", parent = "a"),
                    row("grandchild", parent = "child"),
                ),
            )

        assertEveryRowCameBack(grouped, listOf("a", "b", "child", "grandchild"))
        assertTrue(
            grouped.first { it.row.task.id.value == "grandchild" }.depth >
                grouped.first { it.row.task.id.value == "child" }.depth,
            "the chain under the cycle must keep its depth",
        )
    }

    @Test
    fun `a row that is its own parent comes back`() {
        val grouped =
            AgendaGroupClosure.group(
                listOf(
                    row("self", parent = "self"),
                    row("child", parent = "self"),
                ),
            )

        assertEveryRowCameBack(grouped, listOf("self", "child"))
    }

    @Test
    fun `a duplicated parent reference does not lose a row`() {
        // The same parent named twice: the rows are distinct tasks that happen
        // to hang under one parent.
        val grouped =
            AgendaGroupClosure.group(
                listOf(
                    row("parent", parent = null),
                    row("first", parent = "parent"),
                    row("second", parent = "parent"),
                ),
            )

        assertEveryRowCameBack(grouped, listOf("parent", "first", "second"))
    }

    @Test
    fun `the same list always gives the same picture`() {
        val rows =
            listOf(
                row("a", parent = "b"),
                row("b", parent = "a"),
                row("child", parent = "a"),
                row("root", parent = null),
            )

        val first = AgendaGroupClosure.group(rows)
        val second = AgendaGroupClosure.group(rows)

        assertEquals(first.map { it.row.task.id.value }, second.map { it.row.task.id.value })
        assertEquals(first.map { it.depth }, second.map { it.depth })
    }

    /** Every input row comes back, exactly once, and the depth is never negative. */
    private fun assertEveryRowCameBack(
        grouped: List<AgendaGroupedRow>,
        expectedIds: List<String>,
    ) {
        val ids = grouped.map { it.row.task.id.value }
        assertEquals(expectedIds.toSet(), ids.toSet(), "a row was lost or invented")
        assertEquals(expectedIds.size, ids.size, "a row came back twice")
        assertTrue(grouped.all { it.depth >= 0 }, "a row has a negative depth")
    }

    private fun row(
        id: String,
        parent: String?,
    ): AgendaRowItem =
        AgendaRowItem(
            task =
                Task(
                    id = TaskId(id),
                    title = id,
                    parentTaskId = parent?.let { TaskId(it) },
                    createdAt = kotlin.time.Instant.fromEpochMilliseconds(0),
                    updatedAt = kotlin.time.Instant.fromEpochMilliseconds(0),
                    userId =
                        com.singularity.todo.core.ids
                            .UserId("test-user"),
                ),
        )
}
