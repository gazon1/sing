@file:Suppress("MemberVisibilityCanBePrivate")

package com.singularity.todo.feature.projects.preview

import com.singularity.todo.core.emoji.Emoji
import com.singularity.todo.feature.projects.domain.model.Project
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.preview.PreviewFixtures

/**
 * The sample data the Projects previews draw.
 *
 * The builders live with the feature whose types they name, so a preview of
 * projects depends on the project samples and not on a list of every other
 * feature's builders as well.
 */
internal object ProjectPreviewSamples {
    /** A project. */
    fun project(
        id: String = "p1",
        name: String = "Inbox",
        color: Int = 0xFF2196F3.toInt(),
        description: String? = null,
        icon: Emoji? = null,
        parentId: ProjectId? = null,
    ): Project =
        Project(
            id = ProjectId(id),
            name = name,
            color = color,
            description = description,
            icon = icon,
            parentId = parentId,
            createdAt = PreviewFixtures.now,
            updatedAt = PreviewFixtures.now,
            userId = PreviewFixtures.userId,
        )
}
