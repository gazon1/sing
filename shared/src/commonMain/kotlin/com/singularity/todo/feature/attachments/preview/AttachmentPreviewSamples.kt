@file:Suppress("MemberVisibilityCanBePrivate")

package com.singularity.todo.feature.attachments.preview

import com.singularity.todo.core.attachments.Attachment
import com.singularity.todo.core.attachments.AttachmentId
import com.singularity.todo.core.attachments.AttachmentType
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.preview.PreviewFixtures

/**
 * The sample data the Attachments previews draw.
 *
 * The builders live with the feature whose types they name, so a preview of
 * attachments depends on the attachment samples and not on a list of every
 * other feature's builders as well.
 */
internal object AttachmentPreviewSamples {
    /** An attachment on a task. */
    fun attachment(
        type: AttachmentType = AttachmentType.File,
        title: String = "report.pdf",
    ): Attachment =
        Attachment(
            id = AttachmentId.generate(),
            taskId = TaskId("t1"),
            userId = PreviewFixtures.userId,
            type = type,
            title = title,
            fileSizeBytes = 12_345L,
            mimeType = "application/pdf",
            createdAt = PreviewFixtures.now,
            updatedAt = PreviewFixtures.now,
        )
}
