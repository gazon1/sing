package com.singularity.todo.feature.agenda.domain.logic

import com.singularity.todo.feature.agenda.domain.model.AgendaRowItem

/**
 * A row of a section together with its place in the group it belongs to.
 *
 * @param row The row itself — the task and its display metadata.
 * @param depth How deep the row sits in its group: `0` for a task that heads a
 *        group (or that stands alone), `1` for its direct child, and so on.
 *        The depth counts the ancestors that are **in the same section** — a
 *        child whose parent lives in another section is a root of its own.
 */
data class AgendaGroupedRow(val row: AgendaRowItem, val depth: Int)

/**
 * The closure of a group of tasks.
 *
 * A **group** is a task and the tasks that hang under it. Its **closure** is
 * every task that belongs to it — the task that heads the group and, at every
 * depth, the tasks under it. The closure is what makes the group one thing:
 * a row is nested under its parent because the parent is in the same section,
 * not because the task happens to carry a parent id.
 *
 * The agenda reads the whole task list and hands one section's rows here, so
 * the answer is *the group's closure inside that section*: a parent that is
 * not in the section leaves its child a root of its own, and the child is not
 * indented under a row that is not on the screen.
 *
 * ## The order the rows come back in
 *
 * A group stands together: the task that heads it comes first, its children
 * after it, and each child's own children after it. The rows that are in no
 * group keep the order they came in with, so nothing else moves.
 *
 * ## A cycle does not hang the agenda — and does not lose a row
 *
 * The parent link is a tree by rule — a task with a parent may not become a
 * parent itself — but the rule is enforced on writes, and data that arrived
 * from a backup or an import was never checked. A cycle among the rows is
 * therefore possible, and a traversal that followed it would never end.
 *
 * The walk is **iterative** and remembers the rows it has visited, so a cycle
 * costs a visited row and not the screen. A cycle is also not a hole: the rows
 * that hang under a cyclic row are walked like any other descendant, so a task
 * whose parent is part of a cycle still reaches the screen. Every row that came
 * in comes out exactly once — losing a row is a silent loss of a task, and
 * there is no user-visible way to notice it.
 *
 * The depth of a row is decided by the walk that first reached it, and the walk
 * is deterministic: the rows keep their input order, and a cycle is entered at
 * the first of its rows in that order. The same list therefore always produces
 * the same picture.
 */
object AgendaGroupClosure {
    /**
     * The rows of one section, grouped: a group stands together and every row
     * knows how deep it sits in its group.
     *
     * @param rows The rows of a section, in the order the section holds them.
     * @return The same rows, with the members of a group next to each other and
     *         each row's depth in its group.
     */
    fun group(rows: List<AgendaRowItem>): List<AgendaGroupedRow> {
        if (rows.isEmpty()) return emptyList()

        // Children are held by *index*, not by row: a row is a value, and two
        // rows of the same task would collapse into one key. The index is what
        // keeps every input row its own entry in the answer.
        val childrenByParent = HashMap<String, MutableList<Int>>()
        rows.forEachIndexed { index, row ->
            val parentId = row.task.parentTaskId?.value ?: return@forEachIndexed
            childrenByParent.getOrPut(parentId) { mutableListOf() }.add(index)
        }
        val present = rows.mapTo(HashSet()) { it.task.id.value }

        val result = mutableListOf<AgendaGroupedRow>()
        val visited = BooleanArray(rows.size)
        // A row's children are pushed once. A cycle would otherwise push them
        // again on every turn of the loop, and the walk would never end.
        val expanded = BooleanArray(rows.size)
        val stack = ArrayDeque<Pair<Int, Int>>()

        fun drain() {
            while (stack.isNotEmpty()) {
                val (index, depth) = stack.removeLast()
                if (!visited[index]) {
                    visited[index] = true
                    result.add(AgendaGroupedRow(row = rows[index], depth = depth))
                }
                if (expanded[index]) continue
                expanded[index] = true
                val children = childrenByParent[rows[index].task.id.value].orEmpty()
                // Pushed in reverse so that they come off the stack in the order
                // the section holds them: the walk is depth-first, and the order
                // of a group is the order the user sees.
                for (i in children.indices.reversed()) {
                    stack.addLast(children[i] to depth + 1)
                }
            }
        }

        // A row whose parent is not in this section heads a group of its own:
        // there is no row on the screen to be nested under.
        val roots =
            rows.indices.filter { index ->
                val parentId = rows[index].task.parentTaskId?.value
                parentId == null || parentId !in present
            }
        for (i in roots.indices.reversed()) {
            stack.addLast(roots[i] to 0)
        }
        drain()

        // What is left belongs to a cycle: no row of it heads a group, so the
        // walk starts at the first of them — and their descendants are walked
        // with them, so a task under a cyclic row is not lost.
        for (index in rows.indices) {
            if (visited[index]) continue
            stack.addLast(index to 0)
            drain()
        }

        return result
    }
}
