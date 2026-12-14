package com.singularity.todo.feature.tasks.domain.logic

import com.singularity.todo.core.tree.cascadeUp
import com.singularity.todo.feature.projects.domain.model.Project
import com.singularity.todo.feature.tasks.domain.model.Task

/**
 * The project colour [this] task inherits, walking up the [Task.parentTaskId]
 * chain.
 *
 * The rule is *which* colour is inherited - the nearest ancestor's project's
 * colour - and it is written against the neutral walk, which decides nothing on
 * its own: the walk answers `null` until a caller says which values count.
 *
 * ## Why the rule lives here and not in `core.tree`
 *
 * The traversal is generic — `core.tree.cascadeUp` walks any parent chain of any
 * node type — but *which* field is inherited is a rule about tasks and projects:
 * the task's project, the project's colour, the task's parent chain. A neutral
 * tree package that imports the task and project models states a rule of the
 * product in a place that is supposed to know nothing about the product, so the
 * rule sits in the Tasks domain, and the tree package keeps the algorithm.
 *
 * ## A defect this move carries along
 *
 * The rule calls the walk without a predicate, and the walk's default rejects
 * every value - so the rule answers `null` today, and answered `null` before
 * the move. That is a defect of the rule, not of the move, and this change is a
 * package move: it does not repair it. A repair changes what the rule answers,
 * and belongs in a change of its own.
 *
 * @param allTasks All tasks in the current context — used for ancestor lookup.
 * @param allProjects All projects — each project carries a colour value.
 */
fun Task.cascadeProjectColor(
    allTasks: List<Task>,
    allProjects: List<Project>,
): Int? {
    val projectIndex = allProjects.associateBy { it.id }
    return allTasks.cascadeUp(
        startNode = this,
        keyOf = { it.id },
        parentOf = { it.parentTaskId },
        extract = { task ->
            task.projectId?.let { projectId -> projectIndex[projectId]?.color }
        },
        stopOn = { true },
    )
}
