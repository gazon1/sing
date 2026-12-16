@file:Suppress("MemberVisibilityCanBePrivate")

package com.singularity.todo.feature.tasks.preview

import com.singularity.todo.feature.checklist.ChecklistItem
import com.singularity.todo.feature.projects.domain.model.Project
import com.singularity.todo.feature.reminders.Reminder
import com.singularity.todo.feature.tags.Tag
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskKind
import com.singularity.todo.feature.tasks.domain.model.TaskPriority
import com.singularity.todo.feature.tasks.presentation.state.TaskDetailUi
import com.singularity.todo.preview.PreviewFixtures
import kotlinx.collections.immutable.toImmutableList
import kotlinx.datetime.LocalDate

/**
 * The sample data the Tasks previews draw.
 *
 * The builders live with the feature whose types they name, so a preview of
 * tasks depends on the task samples and not on a list of every other feature's
 * builders as well.
 */
internal object TaskPreviewSamples {
    /** A task, for the rows and the cards that draw one. */
    fun task(
        id: String = "t1",
        title: String = "Buy groceries",
        priority: TaskPriority = TaskPriority.Medium,
        completed: Boolean = false,
        pinned: Boolean = false,
        dueDate: LocalDate? = PreviewFixtures.today,
        kind: TaskKind = TaskKind.Task,
    ): Task =
        Task(
            id = TaskId(id),
            title = title,
            priority = priority,
            kind = kind,
            dueDate = dueDate,
            completedAt = if (completed) PreviewFixtures.now else null,
            isPinned = pinned,
            createdAt = PreviewFixtures.now,
            updatedAt = PreviewFixtures.now,
            userId = PreviewFixtures.userId,
        )

    /**
     * The detail of a task: the task and the rows around it.
     *
     * The rows belong to other features — a project, tags, checklist items,
     * reminders — but the screen that draws them is the task detail, so the
     * sample lives with the screen that uses it.
     */
    fun taskDetailUi(
        task: Task = task(),
        project: Project? = null,
        tags: List<Tag> = emptyList(),
        checklist: List<ChecklistItem> = emptyList(),
        reminders: List<Reminder> = emptyList(),
        subtasks: List<Task> = emptyList(),
    ): TaskDetailUi =
        TaskDetailUi(
            task = task,
            project = project,
            tags = tags.toImmutableList(),
            checklist = checklist.toImmutableList(),
            reminders = reminders.toImmutableList(),
            subtasks = subtasks.toImmutableList(),
        )
}
