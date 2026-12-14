package com.singularity.todo.core.attachments

import androidx.room3.Entity
import androidx.room3.PrimaryKey

@Entity(tableName = "attachment_cleanup")
data class AttachmentCleanupEntity(
    /**
     * The file the cleanup job owns.
     *
     * A path is the cleanup identity, not an attachment id: an id can be reused
     * for another path while an older cleanup is still pending, and then the
     * older path would be the one record lost by an upsert.
     */
    @PrimaryKey val localPath: String,
)
