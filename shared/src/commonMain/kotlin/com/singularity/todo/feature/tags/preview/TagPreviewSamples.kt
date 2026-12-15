@file:Suppress("MemberVisibilityCanBePrivate")

package com.singularity.todo.feature.tags.preview

import com.singularity.todo.feature.tags.Tag
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.preview.PreviewFixtures

/**
 * The sample data the Tags previews draw.
 *
 * The builders live with the feature whose types they name, so a preview of
 * tags depends on the tag samples and not on a list of every other feature's
 * builders as well.
 */
internal object TagPreviewSamples {
    /** A tag. */
    fun tag(
        id: String = "tg1",
        name: String = "work",
        color: Int = 0xFFE91E63.toInt(),
    ): Tag =
        Tag(
            id = TagId(id),
            name = name,
            color = color,
            createdAt = PreviewFixtures.now,
            updatedAt = PreviewFixtures.now,
            userId = PreviewFixtures.userId,
        )
}
