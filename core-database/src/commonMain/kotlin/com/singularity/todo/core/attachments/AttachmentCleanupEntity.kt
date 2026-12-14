package com.singularity.todo.core.attachments

import androidx.room3.Entity
import androidx.room3.PrimaryKey

@Entity(tableName = "attachment_cleanup")
data class AttachmentCleanupEntity(
    @PrimaryKey val id: String,
    val localPath: String,
)
