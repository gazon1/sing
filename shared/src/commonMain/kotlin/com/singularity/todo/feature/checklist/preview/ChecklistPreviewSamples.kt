@file:Suppress("MemberVisibilityCanBePrivate")

package com.singularity.todo.feature.checklist.preview

import com.singularity.todo.feature.checklist.ChecklistItem
import com.singularity.todo.feature.checklist.ChecklistItemId

/**
 * The sample data the Checklist previews draw.
 *
 * The builders live with the feature whose types they name, so a preview of
 * checklist items depends on the checklist samples and not on a list of every
 * other feature's builders as well.
 */
internal object ChecklistPreviewSamples {
    /** A checklist item of a task. */
    fun checklistItem(
        title: String = "Sub-task",
        done: Boolean = false,
    ): ChecklistItem =
        ChecklistItem(
            id = ChecklistItemId.generate(),
            taskId = "t1",
            title = title,
            isCompleted = done,
        )
}
