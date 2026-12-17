package com.singularity.todo.core.sync

import androidx.room3.ColumnInfo
import androidx.room3.Dao
import androidx.room3.Entity
import androidx.room3.Index
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.PrimaryKey
import androidx.room3.Query

/** The operation stored in the account-level profile lifecycle journal. */
enum class ProfileLifecycleOperation(val wireName: String) {
    UPSERT("upsert"),
    DELETE("delete"),
}

/**
 * A profile lifecycle mutation waiting for the server.
 *
 * Keyed by a client-generated operation id, not by profile: a profile can be created,
 * renamed and deleted while offline, and each operation keeps the identity a retry will
 * resend. The owner is copied into the row so a later account switch cannot retarget it.
 */
@Entity(
    tableName = "profile_lifecycle_outbox",
    indices = [Index(value = ["owner_id", "profile_id", "created_at"])],
)
data class ProfileLifecycleOutboxEntity(
    @PrimaryKey @ColumnInfo("operation_id") val operationId: String,
    @ColumnInfo("owner_id") val ownerId: String,
    @ColumnInfo("profile_id") val profileId: String,
    @ColumnInfo("operation") val operation: String,
    val payload: String,
    @ColumnInfo("created_at") val createdAt: Long,
    val attempts: Int = 0,
    @ColumnInfo("last_error") val lastError: String? = null,
    @ColumnInfo("next_attempt_at") val nextAttemptAt: Long? = null,
    @ColumnInfo("claim_token") val claimToken: String? = null,
)

@Dao
interface ProfileLifecycleOutboxDao {
    @Query(
        "SELECT * FROM profile_lifecycle_outbox " +
            "WHERE owner_id = :ownerId AND claim_token IS NULL " +
            "AND (next_attempt_at IS NULL OR next_attempt_at <= :now) " +
            "ORDER BY created_at ASC, operation_id ASC",
    )
    suspend fun getPending(
        now: Long,
        ownerId: String,
    ): List<ProfileLifecycleOutboxEntity>

    @Query(
        "UPDATE profile_lifecycle_outbox SET claim_token = :token " +
            "WHERE operation_id IN (:ids) AND owner_id = :ownerId AND claim_token IS NULL",
    )
    suspend fun claim(
        ids: List<String>,
        ownerId: String,
        token: String,
    )

    @Query(
        "UPDATE profile_lifecycle_outbox SET claim_token = NULL " +
            "WHERE operation_id IN (:ids) AND owner_id = :ownerId AND claim_token = :token",
    )
    suspend fun release(
        ids: List<String>,
        ownerId: String,
        token: String,
    )

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: ProfileLifecycleOutboxEntity)

    @Query("DELETE FROM profile_lifecycle_outbox WHERE operation_id = :id AND owner_id = :ownerId")
    suspend fun acknowledge(
        id: String,
        ownerId: String,
    ): Int

    @Query(
        "UPDATE profile_lifecycle_outbox SET attempts = attempts + 1, last_error = :error, " +
            "next_attempt_at = :nextAttemptAt, claim_token = NULL " +
            "WHERE operation_id = :id AND owner_id = :ownerId " +
            "AND (claim_token IS NULL OR claim_token = :claimToken)",
    )
    suspend fun markFailed(
        id: String,
        ownerId: String,
        error: String,
        nextAttemptAt: Long,
        claimToken: String? = null,
    )

    @Query("SELECT attempts FROM profile_lifecycle_outbox WHERE operation_id = :id AND owner_id = :ownerId")
    suspend fun attemptsOf(
        id: String,
        ownerId: String,
    ): Int?

    @Query("SELECT COUNT(*) FROM profile_lifecycle_outbox WHERE owner_id = :ownerId")
    suspend fun countForOwner(ownerId: String): Int

    @Query("DELETE FROM profile_lifecycle_outbox WHERE owner_id = :ownerId")
    suspend fun deleteForOwner(ownerId: String): Int
}

/** The account-wide profile lifecycle cursor, independent of every document cursor. */
@Entity(tableName = "profile_lifecycle_state")
data class ProfileLifecycleStateEntity(
    @PrimaryKey @ColumnInfo("owner_id") val ownerId: String,
    @ColumnInfo("last_lsn") val lastLsn: Long = 0,
)

@Dao
interface ProfileLifecycleStateDao {
    @Query("SELECT * FROM profile_lifecycle_state WHERE owner_id = :ownerId")
    suspend fun get(ownerId: String): ProfileLifecycleStateEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(entity: ProfileLifecycleStateEntity)

    @Query(
        "UPDATE profile_lifecycle_state SET last_lsn = :lsn " +
            "WHERE owner_id = :ownerId AND last_lsn < :lsn",
    )
    suspend fun advance(
        ownerId: String,
        lsn: Long,
    ): Int

    @Query("DELETE FROM profile_lifecycle_state WHERE owner_id = :ownerId")
    suspend fun deleteForOwner(ownerId: String): Int
}

/** A profile ID known to be deleted for one account. Retained indefinitely. */
@Entity(tableName = "profile_tombstone", primaryKeys = ["owner_id", "profile_id"])
data class ProfileTombstoneEntity(
    @ColumnInfo("owner_id") val ownerId: String,
    @ColumnInfo("profile_id") val profileId: String,
    @ColumnInfo("deleted_at") val deletedAt: Long,
    @ColumnInfo("lifecycle_lsn") val lifecycleLsn: Long,
    @ColumnInfo("recovered_patch_count") val recoveredPatchCount: Int = 0,
)

@Dao
interface ProfileTombstoneDao {
    @Query("SELECT * FROM profile_tombstone WHERE owner_id = :ownerId AND profile_id = :profileId")
    suspend fun get(
        ownerId: String,
        profileId: String,
    ): ProfileTombstoneEntity?

    @Query("SELECT EXISTS(SELECT 1 FROM profile_tombstone WHERE owner_id = :ownerId AND profile_id = :profileId)")
    suspend fun isTombstoned(
        ownerId: String,
        profileId: String,
    ): Boolean

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: ProfileTombstoneEntity)

    @Query("SELECT COUNT(*) FROM profile_tombstone WHERE owner_id = :ownerId")
    suspend fun countForOwner(ownerId: String): Int

    @Query("DELETE FROM profile_tombstone WHERE owner_id = :ownerId")
    suspend fun deleteForOwner(ownerId: String): Int
}
