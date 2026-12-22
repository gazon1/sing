package com.singularity.todo.core.sync

import androidx.room3.ColumnInfo
import androidx.room3.Dao
import androidx.room3.Entity
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Transaction
import kotlinx.coroutines.flow.Flow

/**
 * The identity that sync state belongs to.
 *
 * ## Why a pair and not one id
 *
 * The download cursor is a position in a server's event log, and that log is per
 * `(owner, profile)`. Storing one cursor for the whole app is only correct while there
 * is exactly one of each — so a second profile, or a second account on a device that
 * has already synced the first, resumes from a position that belongs to a different
 * data set. Everything after that point is applied against the wrong history, and
 * nothing reports it, because a pull that applies a hundred events successfully looks
 * exactly like a pull that started in the right place.
 *
 * `ownerId` is the signed-in account; `profileId` is the local profile whose data is
 * being synchronised. They are separate columns rather than a concatenated key string
 * so that the database can index and query them, and so that a mistake in one is
 * visible as a mistake rather than as a cache key.
 */
data class SyncScope(val ownerId: String, val profileId: String) {
    init {
        require(ownerId.isNotBlank()) { "ownerId must not be blank" }
        // The empty profile id is the **account scope**: the rows that belong to the
        // account rather than to one of its profiles. A profile document lives there,
        // because the profile list is one list per account — a device working in
        // `work` still has to learn that `home` was deleted. See ADR
        // `2026-12-16-the-profile-deletion-travels-as-a-document-at-account-scope`.
        //
        // A profile id of whitespace is still a mistake: it is neither a profile nor
        // the account scope, and it would be a key nothing can be stored under.
        require(profileId.isEmpty() || profileId.isNotBlank()) {
            "profileId must name a profile or be empty — the empty one is the account scope"
        }
    }

    /**
     * Whether this scope is the **account scope** — the rows that belong to the
     * account rather than to one of its profiles.
     */
    val isAccountScoped: Boolean get() = profileId.isEmpty()

    /**
     * The account scope of the same account: the same owner, and no profile.
     */
    fun accountScope(): SyncScope = SyncScope(ownerId = ownerId, profileId = "")

    companion object {
        /**
         * The account scope of [ownerId] — the scope the profile documents live in.
         */
        fun account(ownerId: String): SyncScope = SyncScope(ownerId = ownerId, profileId = "")
    }
}

/**
 * Per-scope sync state: where this scope's download stopped, when it last synced, and
 * the preferences that drive it.
 *
 * Replaces the flat DataStore keys, which could express "a cursor" but not "a cursor
 * per scope" without concatenating a key name — and whose writes were not
 * transactional with the entity writes they describe.
 */
@Entity(tableName = "sync_state", primaryKeys = ["owner_id", "profile_id"])
data class SyncStateEntity(
    @ColumnInfo("owner_id") val ownerId: String,
    @ColumnInfo("profile_id") val profileId: String,
    /** Last log sequence number that was actually applied. Not "received". */
    @ColumnInfo("last_lsn") val lastLsn: Long = 0,
    @ColumnInfo("last_successful_sync_at") val lastSuccessfulSyncAt: Long? = null,
    /**
     * Identifies this install to the server.
     *
     * Preserved across a sign-out: the device does not become a different device, and
     * regenerating this would make the server treat the next sync as a fresh client.
     */
    @ColumnInfo("device_id") val deviceId: String? = null,
    @ColumnInfo("auto_sync_enabled") val autoSyncEnabled: Boolean = true,
    @ColumnInfo("scheduled_interval_minutes") val scheduledIntervalMinutes: Int = DEFAULT_INTERVAL_MINUTES,
    /** Comma-separated [SyncTrigger] names; empty means "all". */
    @ColumnInfo("enabled_triggers") val enabledTriggers: String = "",
    /**
     * Whether this scope's pre-existing local data has already been queued for
     * upload (REQ-OS-013).
     *
     * Per scope, not per device: the requirement is that a *second sign-in on the
     * same account* uploads nothing further, and a flag keyed by anything local
     * would answer a different question. Set only after the enqueue completes, so
     * an interrupted seed resumes rather than being declared done.
     */
    @ColumnInfo("seed_completed", defaultValue = "0") val seedCompleted: Boolean = false,
    /**
     * Whether this scope uploads attachment payloads alongside its documents.
     *
     * Per scope, for the same reason as [autoSyncEnabled]: the data the flag
     * describes belongs to one account/profile pair, so a global flag would let
     * one profile's choice describe another's attachments.
     *
     * Defaults to `false` rather than to "on": there is no binary transport yet
     * (see ADR `2026-10-07-attachment-sync-is-staged-behind-a-server-blocker`),
     * so the only value that can be honoured today is "off". Storing `true` would
     * record a promise the client cannot keep.
     */
    @ColumnInfo("attachments_sync_enabled", defaultValue = "0")
    val attachmentsSyncEnabled: Boolean = false,
) {
    val triggers: Set<SyncTrigger>
        get() = SyncTrigger.parseCsv(enabledTriggers)

    companion object {
        const val DEFAULT_INTERVAL_MINUTES = 30
    }
}

// One function per settable column is what a DAO is; splitting it to satisfy a count
// would scatter one table's write surface across several interfaces and make the
// cross-field invariants harder to read, not easier. The twelfth member is
// `attachmentsSyncEnabled`, which is scoped like every other setting on this table.

/**
 * DAO for [SyncStateEntity], keyed by owner and profile.
 *
 * Reads use a nullable argument and fall back to a default row rather than returning
 * null: sync has to work on a device that has never synced this scope, and a missing
 * row is the normal first-run state, not an error to propagate.
 */
@Suppress("TooManyFunctions")
@Dao
interface SyncStateDao : SyncLifetimeQueries {
    @Query(
        "INSERT OR IGNORE INTO sync_owner_incarnations(owner_id, token, legacy_cursor_allowed) " +
            "VALUES(:ownerId, lower(hex(randomblob(16))), 1)",
    )
    suspend fun createOwnerIncarnation(ownerId: String)

    @Query(
        "INSERT INTO sync_owner_incarnations(owner_id, token, legacy_cursor_allowed) " +
            "VALUES(:ownerId, lower(hex(randomblob(16))), 0) " +
            "ON CONFLICT(owner_id) DO UPDATE SET token = excluded.token, legacy_cursor_allowed = 0",
    )
    suspend fun rotateOwnerIncarnation(ownerId: String)

    @Query("SELECT * FROM profile_incarnations")
    suspend fun profileIncarnations(): List<ProfileIncarnation>

    @Transaction
    suspend fun capturePull(
        scope: SyncScope,
        adopted: SyncStateEntity,
    ): PullStart {
        createOwnerIncarnation(scope.ownerId)
        val owner = checkNotNull(ownerIncarnation(scope.ownerId))
        val profiles = profileIncarnations().associate { it.profileId to it.token }
        val state = ensureRowForLiveProfile(scope.ownerId, scope.profileId, adopted)
        return PullStart(state?.lastLsn ?: 0, InboundLifetime(scope, owner.token, profiles))
    }

    private suspend fun adoptedForLifetime(row: SyncStateEntity): SyncStateEntity {
        val ownerAllows = ownerIncarnation(row.ownerId)?.legacyCursorAllowed != false
        val profileAllows =
            row.profileId == DEFAULT_PROFILE_ID || profileIncarnation(row.profileId)?.legacyCursorAllowed != false
        return if (ownerAllows && profileAllows) row else row.copy(lastLsn = 0, lastSuccessfulSyncAt = null)
    }

    @Query("SELECT * FROM sync_state WHERE owner_id = :ownerId AND profile_id = :profileId")
    suspend fun get(
        ownerId: String,
        profileId: String,
    ): SyncStateEntity?

    @Query("SELECT * FROM sync_state WHERE owner_id = :ownerId AND profile_id = :profileId")
    fun observe(
        ownerId: String,
        profileId: String,
    ): Flow<SyncStateEntity?>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(entity: SyncStateEntity)

    /**
     * Whether the profile a scope names is still there.
     *
     * The profile's row is the truth about a profile's life: the delete removes the
     * row, and nothing else does. A cursor written after the delete would be a row
     * under a profile that no longer exists — and a cursor that says "this account
     * has read up to here" for a profile nobody holds any more is a statement about a
     * history that is gone.
     *
     * The guard asks whether the row is there, not whose it is: see
     * [DEFAULT_PROFILE_ID] for why the owner column cannot answer that question.
     *
     * The account scope names no profile — its profile id is empty — so there is
     * no row to ask about and nothing that could have been deleted. The callers
     * below therefore ask the question only for a scope that names a profile.
     */
    @Query("SELECT EXISTS(SELECT 1 FROM profiles WHERE id = :profileId)")
    suspend fun profileRowExists(profileId: String): Boolean

    /**
     * The scope's row, created when it has none — for a scope whose profile is still
     * there.
     *
     * The liveness check and the insert are one transaction, for the same reason
     * [setLastLsnForLiveProfile] gives: a row created after the profile delete is an
     * orphan under a profile nobody holds any more. The profile's row is the truth
     * about the profile's life — the delete removes it, and nothing else does — so
     * that row is what the check asks about, inside this transaction.
     *
     * The account scope is exempt: it names no profile, so it has no liveness to
     * check, and a pull in the account scope would otherwise never get a row to
     * keep its cursor in.
     *
     * @return the scope's row, or null when the profile is gone.
     */
    @Transaction
    suspend fun ensureRowForLiveProfile(
        ownerId: String,
        profileId: String,
        adopted: SyncStateEntity,
    ): SyncStateEntity? {
        if (!acceptsInbound(SyncScope(ownerId, profileId))) return null
        if (profileId.isNotEmpty() && profileId != DEFAULT_PROFILE_ID && !profileRowExists(profileId)) return null
        // IGNORE, not REPLACE: two scopes can initialise concurrently, and whichever
        // loses the race must not overwrite the row that won with a different one.
        val row = adoptedForLifetime(adopted)
        insertIfAbsent(row)
        return get(ownerId, profileId) ?: row
    }

    /**
     * Moves the cursor of a scope whose profile is still there.
     *
     * The liveness check and the write are one transaction, and that is the whole
     * point of the operation. A read of the profile followed by a write of the cursor
     * is two statements with a window between them, and the profile delete walks
     * straight through that window: the delete commits, the write lands afterwards,
     * and the cursor of a deleted profile is recreated with a position that says the
     * events before it are done — for a history that has just been erased.
     *
     * So the check and the write are one transaction, and the database serializes the
     * delete against it: either the cursor is committed first and the delete takes the
     * row with it, or the delete is committed first and the cursor is not written.
     *
     * The account scope is exempt, for the reason [ensureRowForLiveProfile] gives:
     * it names no profile, so no profile can have been deleted under it.
     *
     * @param adopted the row to create when the scope has no state yet. Null when the
     *   caller has no row to adopt — and then a scope whose row is missing is not
     *   created: a row that was erased must not be resurrected by a pull that is
     *   still running, and the profile's row is gone by then.
     * @return whether the cursor was moved.
     */
    @Transaction
    suspend fun setLastLsnForLiveProfile(
        ownerId: String,
        profileId: String,
        lsn: Long,
        adopted: SyncStateEntity?,
    ): Boolean {
        val lifetimeAllows = acceptsInbound(SyncScope(ownerId, profileId))
        val profileAllows = profileId.isEmpty() || profileId == DEFAULT_PROFILE_ID || profileRowExists(profileId)
        if (!lifetimeAllows || !profileAllows) return false
        if (get(ownerId, profileId) == null) {
            val row = adopted ?: return false
            insertIfAbsent(adoptedForLifetime(row))
        }
        setLastLsn(ownerId, profileId, lsn)
        return true
    }

    @Query(
        "SELECT EXISTS(SELECT 1 FROM sync_outbox WHERE owner_id = :ownerId) OR " +
            "EXISTS(SELECT 1 FROM sync_dead_letter WHERE owner_id = :ownerId AND patch_id NOT LIKE 'pull:%')",
    )
    suspend fun hasPendingChanges(ownerId: String): Boolean

    /**
     * Records a successful sync for a scope whose profile is still there.
     *
     * The same transaction, for the same reason: the mark says "this account is up to
     * date", and it must not be stamped for a profile that is gone.
     *
     * The account scope is exempt, for the reason [ensureRowForLiveProfile] gives:
     * it names no profile, so no profile can have been deleted under it.
     *
     * @return whether the scope is still live. Outstanding outbound work leaves the timestamp untouched.
     */
    @Transaction
    suspend fun recordSuccessfulSyncForLiveProfile(
        ownerId: String,
        profileId: String,
        at: Long,
        adopted: SyncStateEntity?,
    ): Boolean {
        val lifetimeAllows = acceptsInbound(SyncScope(ownerId, profileId))
        val profileAllows = profileId.isEmpty() || profileId == DEFAULT_PROFILE_ID || profileRowExists(profileId)
        if (!lifetimeAllows || !profileAllows) return false
        // Verify the queue in the same transaction as the timestamp. A new edit
        // that committed during the pull cannot be reported as delivered.
        if (hasPendingChanges(ownerId)) return true
        if (get(ownerId, profileId) == null) {
            val row = adopted ?: return false
            insertIfAbsent(adoptedForLifetime(row))
        }
        setLastSuccessfulSyncAt(ownerId, profileId, at)
        return true
    }

    @Query("UPDATE sync_state SET last_lsn = :lsn WHERE owner_id = :ownerId AND profile_id = :profileId")
    suspend fun setLastLsn(
        ownerId: String,
        profileId: String,
        lsn: Long,
    )

    @Query(
        "UPDATE sync_state SET last_successful_sync_at = :at " +
            "WHERE owner_id = :ownerId AND profile_id = :profileId",
    )
    suspend fun setLastSuccessfulSyncAt(
        ownerId: String,
        profileId: String,
        at: Long,
    )

    @Query(
        "UPDATE sync_state SET device_id = :deviceId " +
            "WHERE owner_id = :ownerId AND profile_id = :profileId",
    )
    suspend fun setDeviceId(
        ownerId: String,
        profileId: String,
        deviceId: String,
    )

    @Query(
        "UPDATE sync_state SET auto_sync_enabled = :enabled " +
            "WHERE owner_id = :ownerId AND profile_id = :profileId",
    )
    suspend fun setAutoSyncEnabled(
        ownerId: String,
        profileId: String,
        enabled: Boolean,
    )

    @Query(
        "UPDATE sync_state SET scheduled_interval_minutes = :minutes " +
            "WHERE owner_id = :ownerId AND profile_id = :profileId",
    )
    suspend fun setScheduledIntervalMinutes(
        ownerId: String,
        profileId: String,
        minutes: Int,
    )

    @Query(
        "UPDATE sync_state SET enabled_triggers = :triggers " +
            "WHERE owner_id = :ownerId AND profile_id = :profileId",
    )
    suspend fun setEnabledTriggers(
        ownerId: String,
        profileId: String,
        triggers: String,
    )

    @Query(
        "UPDATE sync_state SET seed_completed = :completed " +
            "WHERE owner_id = :ownerId AND profile_id = :profileId",
    )
    suspend fun setSeedCompleted(
        ownerId: String,
        profileId: String,
        completed: Boolean,
    )

    @Query(
        "UPDATE sync_state SET attachments_sync_enabled = :enabled " +
            "WHERE owner_id = :ownerId AND profile_id = :profileId",
    )
    suspend fun setAttachmentsSyncEnabled(
        ownerId: String,
        profileId: String,
        enabled: Boolean,
    )

    @Query("DELETE FROM sync_state")
    suspend fun clearAll()

    @Query("DELETE FROM sync_state WHERE owner_id = :ownerId")
    suspend fun deleteForOwner(ownerId: String)
}
