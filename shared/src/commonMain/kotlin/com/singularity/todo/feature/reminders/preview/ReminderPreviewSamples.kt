@file:Suppress("MemberVisibilityCanBePrivate")

package com.singularity.todo.feature.reminders.preview

import com.singularity.todo.feature.reminders.Reminder
import com.singularity.todo.feature.reminders.ReminderId
import com.singularity.todo.feature.reminders.ReminderType
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.preview.PreviewFixtures

/**
 * The sample data the Reminders previews draw.
 *
 * The builders live with the feature whose types they name, so a preview of
 * reminders depends on the reminder samples and not on a list of every other
 * feature's builders as well.
 */
internal object ReminderPreviewSamples {
    /** A reminder on a task. */
    fun reminder(offsetMinutes: Int = 15): Reminder =
        Reminder(
            id = ReminderId.generate(),
            taskId = TaskId("t1"),
            userId = PreviewFixtures.userId,
            type = ReminderType.Gentle,
            offsetMinutes = offsetMinutes,
            fireAt = 0L,
            recurringPattern = null,
        )
}
