package com.singularity.todo.core.sync

import androidx.room3.ColumnInfo
import androidx.room3.Dao
import androidx.room3.Entity
import androidx.room3.Index
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.PrimaryKey
import androidx.room3.Query
import kotlinx.coroutines.flow.Flow

/**
 * Outbox entity for pending sync patches.
 *
 * [attempts] and [nextAttemptAt] are what keep a failing patch from being retried
 * forever. The first version of this table had [attempts] and nothing read it, so a
 * patch the server kept rejecting was re-sent on every cycle with no delay and no
 * deadline — the worst possible retry policy against a server that is already
 * struggling, and a guaranteed amplifier of whatever was wrong.
 */
@Entity(
    tableName = "sync_outbox",
    indices = [Index(value = ["owner_id", "profile_id", "next_attempt_at", "created_at"])],
)
data class SyncOutboxEntity(
    @PrimaryKey @ColumnInfo("patch_id") val patchId: String,
    /**
     * The account this patch belongs to.
     *
     * Required and without a default, so no construction site can leave it unset — the
     * failure mode this column exists to prevent is precisely a row nobody can attribute.
     *
     * Without it the outbox is a bag of work rather than per-account work: `getPending`
     * returned every row regardless of who wrote it, and `planPush` built one request
     * from all of them under the *active* scope. So work queued by one account left the
     * device inside another account's authenticated request — and REQ-UA-018, which
     * discards the answer, cannot un-send the request. #209.
     */
    @ColumnInfo("owner_id", defaultValue = "''") val ownerId: String,
    @ColumnInfo("profile_id", defaultValue = "''") val profileId: String = "",
    @ColumnInfo("entity_id") val entityId: String,
    @ColumnInfo("entity_type") val entityType: String,
    val payload: String, // Serialized DeltaPatch JSON
    @ColumnInfo("created_at") val createdAt: Long,
    val attempts: Int = 0,
    @ColumnInfo("last_error") val lastError: String? = null,
    /**
     * Epoch millis before which this patch must not be sent. Null means "now".
     * Backoff writes it; the push query filters on it.
     */
    @ColumnInfo("next_attempt_at") val nextAttemptAt: Long? = null,
    @ColumnInfo("claim_token") val claimToken: String? = null,
)

data class PendingSyncDocumentRow(
    @ColumnInfo("profile_id") val profileId: String,
    @ColumnInfo("entity_type") val entityType: String,
    @ColumnInfo("entity_id") val entityId: String,
    val rejected: Boolean,
)

data class PendingSyncSummary(val count: Int, val hasRejected: Boolean)

/**
 * DAO for sync outbox operations.
 */
@Dao
@Suppress("TooManyFunctions")
interface SyncOutboxDao {
    /**
     * Read pending documents for the owner in one observable query across queue and shelf.
     *
     * The `rejected` flag is the one thing this query has to get right, because it is
     * the difference between "your change is waiting" and "your change was refused".
     * Only a **terminal** refusal is one:
     *
     * - a queued row is never refused. `last_error` is the record of the last attempt
     *   ([markFailed] writes it together with the next attempt time), and the row stays
     *   on the queue to be sent again. The server said it was busy, not no;
     * - a shelf row whose key carries no `reject:` prefix is a patch whose retry
     *   budget ran out. It is **returnable** — the next reachable cycle puts it back
     *   on the queue — so it is waiting, not refused;
     * - a shelf row filed under [SyncDeadLetterEntity.REJECTED_PREFIX] is the one
     *   refusal the server made for good. The prefix in this query and the constant
     *   in the entity must agree, and the DAO contract test pins that agreement by
     *   building the key with the constant and asking the real database what it is.
     */
    @Query(
        "SELECT profile_id, entity_type, entity_id, MAX(rejected) AS rejected FROM (" +
            "SELECT profile_id, entity_type, entity_id, 0 AS rejected " +
            "FROM sync_outbox WHERE owner_id = :ownerId " +
            "UNION ALL SELECT profile_id, entity_type, entity_id, " +
            "patch_id LIKE 'reject:%' AS rejected FROM sync_dead_letter " +
            "WHERE owner_id = :ownerId AND patch_id NOT LIKE 'pull:%') " +
            "GROUP BY profile_id, entity_type, entity_id",
    )
    fun watchPendingDocuments(ownerId: String): Flow<List<PendingSyncDocumentRow>>

    /** Watch all pending patches ordered by creation time */
    @Query("SELECT * FROM sync_outbox ORDER BY created_at ASC")
    fun watchPending(): Flow<List<SyncOutboxEntity>>

    /**
     * Patches eligible for a push right now, oldest first.
     *
     * The [nextAttemptAt] filter is what makes backoff real: without it a failed
     * patch is re-sent on the very next cycle regardless of how recently it failed.
     *
     * The `ownerId` filter is REQ-UA-019 and is not a refinement of the backoff filter
     * — it is what makes the result *addressable*. Queues from different accounts
     * coexist on purpose (REQ-UA-006 keeps work across a sign-out), so an unscoped
     * read is every account's work in one list, and the caller builds one request from
     * all of it under whichever scope happens to be active.
     */
    @Query(
        "SELECT * FROM sync_outbox " +
            "WHERE owner_id = :ownerId " +
            "AND profile_id = :profileId " +
            "AND claim_token IS NULL " +
            "AND (next_attempt_at IS NULL OR next_attempt_at <= :now) " +
            "ORDER BY created_at ASC",
    )
    suspend fun getPending(
        now: Long,
        ownerId: String,
        profileId: String,
    ): List<SyncOutboxEntity>

    /**
     * The account-scoped patches that are eligible for a push right now.
     *
     * The account scope is the scope whose profile id is empty, and it holds the
     * rows that belong to the account rather than to one of its profiles — the
     * profile documents. A push takes both, and the patch says which scope its row
     * lives in, so the two kinds of row travel in one request without the request
     * having to name one scope for both.
     *
     * The filter is the same as [getPending]'s, down to the backoff and the claim:
     * a row that is waiting for a retry or that another cycle holds is not offered.
     */
    @Query(
        "SELECT * FROM sync_outbox " +
            "WHERE owner_id = :ownerId " +
            "AND profile_id = '' " +
            "AND claim_token IS NULL " +
            "AND (next_attempt_at IS NULL OR next_attempt_at <= :now) " +
            "ORDER BY created_at ASC",
    )
    suspend fun getPendingAccountScope(
        now: Long,
        ownerId: String,
    ): List<SyncOutboxEntity>

    /**
     * Claims rows for pushing: sets claim_token where it is still null.
     *
     * Scoped by owner, like every other read of this queue. The ids come from
     * [getPending], which is owner-scoped, so the scope is redundant for an honest
     * caller — and that is the point: the write itself can no longer reach another
     * account's row, whatever the caller passed in. A patch id is a uuid, so the
     * collision is improbable; "improbable" is not a scope.
     */
    @Query(
        "UPDATE sync_outbox SET claim_token = :token " +
            "WHERE patch_id IN (:ids) AND owner_id = :ownerId AND claim_token IS NULL",
    )
    suspend fun claim(
        ids: List<String>,
        ownerId: String,
        token: String,
    )

    /**
     * Releases rows back onto the queue: clears `claim_token` so they can be pushed again,
     * but only where the claim is still the one this cycle took. A row whose claim was
     * taken over by another cycle (after this one deferred it via markFailed) is left
     * untouched, so this cycle's release cannot strip another cycle's claim.
     *
     * The owner is the one the claim was taken under, not the one that is active when
     * the release runs: the account can change under a cycle, and a release that
     * followed the current scope would find no rows to give back — leaving the user's
     * edits claimed for good.
     */
    @Query(
        "UPDATE sync_outbox SET claim_token = NULL " +
            "WHERE patch_id IN (:ids) AND owner_id = :ownerId AND claim_token = :token",
    )
    suspend fun release(
        ids: List<String>,
        ownerId: String,
        token: String,
    )

    /**
     * How many patches an account still owes the server.
     *
     * The switch needs this to know whether a delivery can be attempted at all, and
     * it has to be an owner's own count: a queue holding another account's work is not
     * a reason to refuse a switch, and treating it as one would make switching
     * impossible on any device that had ever held two accounts.
     */
    @Query("SELECT COUNT(*) FROM sync_outbox WHERE owner_id = :ownerId")
    suspend fun countPendingFor(ownerId: String): Int

    /**
     * Drops an account's whole queue, and only that account's.
     *
     * Part of REQ-UA-017's erase. Scoped by owner rather than by patch id because the
     * caller has no list of patch ids — the point is to remove what the owner queued,
     * and the owner is the only thing known about all of it.
     */
    @Query("DELETE FROM sync_outbox WHERE owner_id = :ownerId")
    suspend fun deleteForOwner(ownerId: String): Int

    /** Count rows owned by [ownerId], without deleting. For preview before erase. */
    @Query("SELECT COUNT(*) FROM sync_outbox WHERE owner_id = :ownerId")
    suspend fun countForOwner(ownerId: String): Int

    /**
     * How many patches one profile of one account still owes the server.
     *
     * The queue is per scope — the push path takes the rows of the *active*
     * profile only — so a profile's own count is what says whether that profile
     * still holds changes the server has not seen. Zero means the profile's
     * changes are all sent; a positive number means they are still queued, and
     * a profile that is deleted while they are queued strands them: the scope
     * they belong to is never active again, so nothing pushes them.
     *
     * Scoped by both halves of the key, like every other read of this queue.
     * The profile id alone is not enough — two accounts may hold the same
     * profile id, and one account's queue is not the other's business.
     */
    @Query(
        "SELECT COUNT(*) FROM sync_outbox WHERE owner_id = :ownerId AND profile_id = :profileId",
    )
    suspend fun countForScope(
        ownerId: String,
        profileId: String,
    ): Int

    @Query("SELECT * FROM sync_outbox WHERE patch_id = :id")
    suspend fun getByPatchId(id: String): SyncOutboxEntity?

    /**
     * The row of one patch **inside one scope**.
     *
     * The unscoped [getByPatchId] answers "which row carries this patch id", and a
     * patch id is a uuid, so the answer is almost always the right row. "Almost
     * always" is not a scope: the adapter that settles a batch has to find the row
     * *it* claimed, in the scope *it* claimed it in, and a row of another account
     * that happens to carry the same id must not be settled, claimed or released.
     *
     * Both halves of the key are named, because the account scope is a scope like any
     * other: the empty profile is a value, not an absence.
     */
    @Query(
        "SELECT * FROM sync_outbox WHERE patch_id = :patchId " +
            "AND owner_id = :ownerId AND profile_id = :profileId",
    )
    suspend fun getByPatchIdInScope(
        patchId: String,
        ownerId: String,
        profileId: String,
    ): SyncOutboxEntity?

    /**
     * The rows claimed under one claim token, oldest first.
     *
     * The claim token names the lease that took the rows, so the answer is "the rows
     * this cycle holds" — the rows a release has to give back and the rows a
     * settlement has to find.
     */
    @Query(
        "SELECT * FROM sync_outbox WHERE owner_id = :ownerId AND claim_token = :claimToken " +
            "ORDER BY created_at ASC",
    )
    suspend fun getClaimed(
        ownerId: String,
        claimToken: String,
    ): List<SyncOutboxEntity>

    /**
     * Removes one patch of one scope.
     *
     * The scoped form of [delete]. A patch that was accepted is gone from the queue,
     * and the queue holds several accounts' work at once: the removal has to name the
     * scope the row was recorded in, or it removes a row of another account that
     * carries the same patch id.
     */
    @Query(
        "DELETE FROM sync_outbox WHERE patch_id = :patchId " +
            "AND owner_id = :ownerId AND profile_id = :profileId",
    )
    suspend fun deleteInScope(
        patchId: String,
        ownerId: String,
        profileId: String,
    ): Int

    /**
     * Counts one failed delivery of a patch and gives its claim back.
     *
     * The increment is in SQL, like [markFailed]'s, so two cycles that overlap cannot
     * both read the same count and write the same increment. The claim is given back
     * here, because the delivery is over: the patch stays on the queue with its
     * identity and its budget, and it is offered again.
     *
     * The claim token is part of the condition: a row another cycle has taken over is
     * not this cycle's row to count, and counting it would spend the user's retry
     * budget without a delivery of theirs having failed.
     */
    @Query(
        "UPDATE sync_outbox SET attempts = attempts + 1, claim_token = NULL " +
            "WHERE patch_id = :patchId AND owner_id = :ownerId AND profile_id = :profileId " +
            "AND claim_token = :claimToken",
    )
    suspend fun bumpAttempt(
        patchId: String,
        ownerId: String,
        profileId: String,
        claimToken: String,
    ): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(entity: SyncOutboxEntity): Long

    /** Insert a new patch */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: SyncOutboxEntity)

    /**
     * Inserts many patches at once.
     *
     * The list form of [insert]: Room runs one statement per row inside **one**
     * transaction, so a profile wipe pays for the transaction once instead of once per
     * removed task. The rows are the same rows [insert] would have written — the only
     * difference is how many times the transaction opens.
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(entities: List<SyncOutboxEntity>)

    /** Delete a patch by ID */
    @Query("DELETE FROM sync_outbox WHERE patch_id = :id")
    suspend fun delete(id: String)

    /**
     * Records a failed attempt and the earliest time it may be retried.
     *
     * `attempts + 1` in SQL rather than a value from Kotlin so that two cycles that
     * overlap cannot both read the same count and write the same increment.
     */
    @Query(
        "UPDATE sync_outbox SET attempts = attempts + 1, last_error = :error, " +
            "next_attempt_at = :nextAttemptAt, claim_token = NULL " +
            "WHERE patch_id = :id AND (claim_token IS NULL OR claim_token = :claimToken)",
    )
    suspend fun markFailed(
        id: String,
        error: String,
        nextAttemptAt: Long,
        claimToken: String? = null,
    )

    /** Current attempt count for a patch. */
    @Query("SELECT attempts FROM sync_outbox WHERE patch_id = :id")
    suspend fun attemptsOf(id: String): Int?

    /**
     * Delete all patches an account has queued for one entity.
     *
     * Owner-scoped because coalescing must not reach across accounts. Entity ids are
     * UUIDs so two accounts rarely share one, but "rarely" is not "never" — and the
     * unscoped form, if it ever fired, would have one account's enqueue silently
     * discard another account's unsent work, which is the failure REQ-UA-019 exists to
     * prevent, reached from the other direction.
     */
    @Query("DELETE FROM sync_outbox WHERE owner_id = :ownerId AND profile_id = :profileId AND entity_id = :entityId")
    suspend fun deleteByEntity(
        ownerId: String,
        profileId: String,
        entityId: String,
    )

    /**
     * Deletes the queued patches of **many** entities at once — the batched form of
     * [deleteByEntity], with the same owner scope.
     *
     * The scope is the same for the same reason: coalescing must not reach across
     * accounts, and the batch deletes exactly the rows the per-entity delete would have
     * deleted, in one statement instead of one per entity.
     */
    @Query(
        "DELETE FROM sync_outbox WHERE owner_id = :ownerId AND profile_id = :profileId " +
            "AND entity_id IN (:entityIds)",
    )
    suspend fun deleteByEntities(
        ownerId: String,
        profileId: String,
        entityIds: List<String>,
    ): Int

    /** Clear the entire outbox */
    @Query("DELETE FROM sync_outbox")
    suspend fun clearAll()
}

/**
 * Retry policy for a patch the server refused.
 *
 * Delay grows exponentially and is capped, and after [maxAttempts] the patch leaves
 * the outbox for the dead-letter store. The cap matters as much as the growth: an
 * uncapped doubling reaches an interval longer than the feature's lifetime, which
 * is a way of saying "never" while looking like a policy.
 *
 * The first attempt is retried after [baseDelay], not immediately. Retrying a
 * rejected patch straight away is how one bad row becomes a hot loop.
 *
 * The budget is the CALLER's: the constructor takes it, and it has no default
 * of its own. A default here would be a second declaration of the same
 * number — one in the persistence layer, one in the application configuration
 * (`config/app-config/parts/Sync.pkl`) — and the two could disagree about how
 * long a refused change is worth retrying. The application reads the budget
 * from its configuration and hands it over.
 */
open class PatchRetryPolicy(private val baseDelayMs: Long, private val maxDelayMs: Long, val maxAttempts: Int) {
    init {
        // The policy is public and open, so its constructor values are an input
        // somebody can get wrong. An invalid configuration is rejected here rather
        // than producing a schedule nobody can reason about: a zero base delay is a
        // hot loop, a cap below the base delay is a schedule that never grows, and
        // a zero attempt budget shelves the first failure without ever trying.
        require(baseDelayMs > 0) { "baseDelayMs must be positive, was $baseDelayMs" }
        require(maxDelayMs > 0) { "maxDelayMs must be positive, was $maxDelayMs" }
        require(maxDelayMs >= baseDelayMs) {
            "maxDelayMs ($maxDelayMs) must be at least baseDelayMs ($baseDelayMs)"
        }
        require(maxAttempts > 0) { "maxAttempts must be positive, was $maxAttempts" }
    }

    /** Delay before attempt number [attempts] (1-based: the first failure is 1). */
    open fun delayFor(attempts: Int): Long {
        require(attempts >= 1) { "attempts must be at least 1, was $attempts" }
        // Doubling with the cap checked *before* the multiply, not after: the old
        // shift-based arithmetic overflowed into a negative delay, and a negative
        // delay is shorter than the base — the opposite of what a cap is for.
        var delay = baseDelayMs
        var step = 1
        while (step < attempts && delay < maxDelayMs) {
            delay = if (delay > maxDelayMs / 2) maxDelayMs else delay * 2
            step++
        }
        return delay
    }

    /** Whether a patch that has failed [attempts] times has run out of retries. */
    open fun isExhausted(attempts: Int): Boolean = attempts >= maxAttempts
}
