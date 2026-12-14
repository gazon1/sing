package com.singularity.todo.core.attachments

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query

@Dao
interface AttachmentCleanupDao {
    @Query("SELECT * FROM attachment_cleanup ORDER BY localPath")
    suspend fun listAll(): List<AttachmentCleanupEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: AttachmentCleanupEntity)

    @Query("DELETE FROM attachment_cleanup WHERE localPath = :localPath")
    suspend fun delete(localPath: String): Int
}
