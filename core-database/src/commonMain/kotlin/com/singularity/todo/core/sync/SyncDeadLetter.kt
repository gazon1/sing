package com.singularity.todo.core.sync

import androidx.room3.ColumnInfo
import androidx.room3.Dao
import androidx.room3.Entity
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.PrimaryKey
import androidx.room3.Query
import androidx.room3.Transaction
import kotlinx.coroutines.flow.Flow

/**
 * A patch that failed [PatchRetryPolicy.maxAttempts] times and was set aside.
 *
 * Set aside, never deleted. The alternative — a patch that has been retried ten times
 * in a row failing silently — is strictly worse than one that is visibly stuck: a user
 * can act on a failure they can see, and a change they made should not be destroyed
 * because the system could not deliver it.
 *
 * Lives in its own table, and behind its own DAO, rather than as more columns or
 * queries on the outbox. A queue of things waiting to be sent and a shelf of things
 * that gave up are different things with different owners, and merging them means
 * every push query has to remember to exclude the shelf.
 */
@Entity(tableName = "sync_dead_letter")
data class SyncDeadLetterEntity(
    @PrimaryKey @ColumnInfo("patch_id") val patchId: String,
    /**
     * The account this patch belongs to.
     *
     * Required, and without a *Kotlin* default, so every construction site has to state
     * who the work is for. It was optional for the life of this table, and the queue was
     * therefore unattributable: a switch could not deliver one account's set-aside work
     * without risking another's, and an owner-scoped erase had nothing to scope to —
     * it would have taken the incoming account's work with the outgoing one's. #209.
     *
     * ## The two kinds of default, and why only one of them is absent
     *
     * `defaultValue = "''"` above is a *SQL* default, and it is deliberate: SQLite will
     * not `ALTER TABLE ... ADD COLUMN` a `NOT NULL` column without one, and Room
     * validates the migrated schema against the entity, so a mismatch between the
     * migration and this declaration is a crash on upgrade rather than a warning.
     *
     * It is not a backfill, and it cannot leave an unattributable row behind. Migration
     * 37→38 supplies the same `DEFAULT ''` for the `ALTER` and then runs
     * `DELETE FROM sync_dead_letter` immediately after it, in the same migration
     * (`Migration37To38`), so the default is never the value of a live row: pre-existing
     * patches are *cleared* rather than attributed to a guess. There is consequently no
     * `owner_id = ''` row for `deleteForOwner` or `countForOwner` to miss — which is why
     * the guard set below holds without a special case for it.
     *
     * `sync_outbox.owner_id` carries the identical pair — no Kotlin default, the same
     * `defaultValue = "''"` — for the same reason (`SyncOutboxEntity`). The two columns
     * are not different in this respect, and neither is the weaker of the two.
     */
    @ColumnInfo("owner_id", defaultValue = "''") val ownerId: String,
    /**
     * The profile the work was queued under.
     *
     * The outbox row names the profile it belongs to and the shadow's key is
     * `(owner, profile)`, so a shelved patch was the one row of the three sync tables
     * that could not say where it came from — and putting it back on the outbox had to
     * *choose* a profile rather than know one. #2138.
     *
     * The profile is part of what a row says, not a new filter on the queries: an
     * account's shelved work is still the account's, whatever profile it was queued
     * under, so `deleteForOwner` and `countForOwner` keep their owner-scoped meaning.
     *
     * A SQL default of `''` and a Kotlin default of `""`, like the outbox's own
     * `profile_id`: rows written before the column existed are carried forward
     * *unassigned* rather than attributed to a guess (see `Migration59To60`), and a
     * legacy row's profile is simply unknown.
     */
    @ColumnInfo("profile_id", defaultValue = "''") val profileId: String = "",
    @ColumnInfo("entity_id") val entityId: String,
    @ColumnInfo("entity_type") val entityType: String,
    val payload: String,
    @ColumnInfo("created_at") val createdAt: Long,
    @ColumnInfo("failed_at") val failedAt: Long,
    /**
     * How many times this row has been *seen*.
     *
     * For an outbound patch that is the number of failed deliveries it took to exhaust
     * the retry budget. For an inbound row it is the number of deliveries of the same
     * unreadable event — the server sends the same bytes every time, so the count is
     * how often this device was told about a change it cannot read.
     */
    val attempts: Int,
    @ColumnInfo("last_error") val lastError: String? = null,
) {
    companion object {
        /**
         * The prefix every inbound row's key carries.
         *
         * The shelf holds two kinds of row in one table, told apart by the key:
         *
         * - an **outbound patch** this device could not deliver (key = the patch id,
         *   which is a uuid, and can be put back on the outbox);
         * - an **inbound event** this device could not read (key = `pull:…`, and
         *   cannot be retried — the server sends the same bytes on every delivery).
         *
         * The prefix is written into the SQL of the kind-scoped statements below, so the
         * two copies of it must agree: the DAO tests pin that agreement, by building a
         * key with this constant and asking the real database what kind it is.
         */
        const val INBOUND_PREFIX = "pull:"

        /**
         * The prefix a **terminally rejected** outbound patch is filed under.
         *
         * The shelf holds work that is not on the server, and the three kinds of it
         * are told apart by the key, the way the inbound kind already is:
         *
         * - an outbound patch whose retry budget ran out (key = the patch id) — the
         *   server was unreachable or busy, so the change is **returnable**: the next
         *   reachable cycle puts it back on the queue;
         * - an inbound event this device could not read (key = `pull:…`) — the server
         *   sends the same bytes again, so it is never returned;
         * - an outbound patch the server refused for good (key = `reject:…`) — the
         *   server said this change will not be accepted as it stands, so re-sending
         *   the same bytes cannot help. It is **not** returnable: the user decides
         *   what happens to it (see ADR
         *   `2026-12-21-a-terminally-rejected-change-is-kept-and-never-resent`).
         *
         * A prefix rather than a column, because the table already tells its kinds
         * apart by the key and a new column would mean a new schema version for a
         * distinction the key can already carry.
         */
        const val REJECTED_PREFIX = "reject:"

        /** Whether [patchId] names an inbound event rather than an outbound patch. */
        fun isInboundKey(patchId: String): Boolean = patchId.startsWith(INBOUND_PREFIX)

        /** Whether [patchId] names a terminally rejected outbound patch. */
        fun isRejectedKey(patchId: String): Boolean = patchId.startsWith(REJECTED_PREFIX)

        /**
         * The key a terminally rejected patch is filed under.
         *
         * The patch id is kept inside the key so the row still says which patch it
         * was — the payload, the owner and the reason travel with it, and the key
         * says what kind of row this is.
         */
        fun rejectedKey(patchId: String): String = "$REJECTED_PREFIX$patchId"

        /**
         * The key an unreadable inbound event is shelved under.
         *
         * Deterministic in the event itself, so the same event delivered twice is the
         * same row: the second sighting is ignored rather than replacing the first.
         */
        fun corruptEventId(
            ownerId: String,
            profileId: String,
            lsn: Long,
            entityType: String,
            entityId: String,
        ): String = "$INBOUND_PREFIX$ownerId:$profileId:$lsn:$entityType:$entityId"
    }
}

/**
 * DAO for patches that exhausted their retries, and for the inbound events this
 * device could not read.
 *
 * ## The guards, and where they come from
 *
 * The outbox is the reference, and this DAO wears the same guard set:
 *
 * - **global reads** — `watch`, `getAll`, `watchCount`. The shelf holds several
 *   accounts' work at once (REQ-UA-006 keeps work across a sign-out), and a read
 *   that is not scoped to an account is the outbox's `watchPending` under another
 *   name — that is `SyncOutboxDao.watchPending`, whose query is
 *   `SELECT * FROM sync_outbox ORDER BY created_at ASC` with no owner in it, and not
 *   `getPending`, the sending path, which filters on `owner_id` *and* `profile_id`.
 *   Nothing here moves a patch: the shelf's job is to hold work, not to deliver it.
 * - **owner-scoped erase and count** — `deleteForOwner`, `countForOwner`. REQ-UA-017's
 *   erase, and the preview that precedes it. Both kinds of row are the account's, so
 *   the erase takes both.
 * - **patch-id-keyed** — `delete`. A patch id is a UUID, so it names one row; the
 *   outbox's `delete` is keyed the same way. An inbound key is refused, because
 *   the delete exists so a patch can be put back on the outbox.
 * - **global** — `clearAll`, the wholesale drain. No production path calls it: a
 *   sign-out keeps local data (REQ-UA-006, `SignOutKeepsLocalDataTest`), and the
 *   account switch erases one owner through `deleteForOwner` — a path
 *   `OwnerScopedEraserTest` pins to the owner-scoped delete. It is the counterpart
 *   of the outbox's own `clearAll` — a reset with no owner to name — and not a
 *   substitute for the scoped erase.
 *
 * ## No unattributable rows, so no guard has to special-case one
 *
 * Every row states its owner at construction (see `SyncDeadLetterEntity.ownerId`), and
 * the one empty-string owner the schema can produce — the SQL default that
 * `Migration37To38` needs for its `ALTER` — is never the owner of a live row:
 * that migration deletes the table's contents in the same migration, before the default
 * can address anything. So `deleteForOwner` and `countForOwner` scope every row that
 * exists, and a switch cannot leave a row behind that neither would see. `sync_outbox`
 * is identical on both counts, which is what makes this the same guard set rather than
 * a simulation of it.
 *
 * ## The two kinds of row
 *
 * The shelf holds an outbound patch (this device could not deliver it) and an inbound
 * event (this device could not read it) in one table, told apart by the key. The
 * difference is not cosmetic — the two kinds cannot be treated alike:
 *
 * - an outbound patch **can** be put back on the outbox, so `deleteOutbound` deletes it
 *   and refuses an inbound key: a restore must not put somebody else's change on the
 *   outbox, where it would be sent as this device's own work;
 * - an inbound event **cannot** be retried — the server sends the same bytes on every
 *   delivery — so it is written once, with the ignored insert, and every later
 *   delivery of the same event only bumps its delivery count;
 * - the delivery count only ever moves an inbound row: `bumpInboundDelivery` names the
 *   kind as well as the owner, because `attempts` is the failed-delivery count of an
 *   outbound patch and the delivery count of an inbound one, and a bump that reached
 *   the wrong kind would spend the user's retry budget without a delivery failing;
 * - the inbound rows are capped per account ([trimInboundForOwner]), because the pull
 *   path writes one per unreadable event and nothing ever removes them.
 */
@Dao
@Suppress("TooManyFunctions")
interface SyncDeadLetterDao : SyncLifetimeQueries {
    /**
     * Watch dead-lettered patches, newest first — for a settings screen.
     *
     * Every account's shelved work, like the outbox's `watchPending`. The shelf is
     * a transport queue that gave up, and the outbox's queue is read the same way.
     */
    @Query("SELECT * FROM sync_dead_letter ORDER BY failed_at DESC")
    fun watch(): Flow<List<SyncDeadLetterEntity>>

    /** Every shelved patch, newest first. Unscoped, as [watch] is. */
    @Query("SELECT * FROM sync_dead_letter ORDER BY failed_at DESC")
    suspend fun getAll(): List<SyncDeadLetterEntity>

    /** How many patches are shelved, across every account. Unscoped, as [watch] is. */
    @Query("SELECT COUNT(*) FROM sync_dead_letter")
    fun watchCount(): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: SyncDeadLetterEntity)

    /**
     * Writes an inbound row, and ignores the write when that row is already there.
     *
     * The inbound rows are keyed by the event they came from, so the same event
     * delivered twice is the same row. The second sighting must not replace the first:
     * the row says when this device first saw the change, and how many deliveries there
     * have been since. Replacing it would move its timestamps and reset its count.
     *
     * @return the new row's id, or `-1` when the row was already there — which is the
     *   signal to count the delivery instead of writing the row.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertInbound(entity: SyncDeadLetterEntity): Long

    /**
     * Counts one more delivery of an inbound row.
     *
     * Owner-scoped: a key that belongs to another account is not this account's row to
     * count, and the bump must not reach it.
     *
     * **Inbound-only, and the reason is the `attempts` column.** The owner's filter
     * alone is not enough: `attempts` means two different things depending on the kind
     * of row, and only one of them is a delivery count. For an outbound patch it is the
     * number of *failed deliveries* — the number that decides when the user's own patch
     * is moved to the shelf — and for an inbound row it is the number of times the
     * server delivered an event this device cannot read. A bump that reached an
     * outbound patch would raise the user's retry budget without a single delivery
     * having failed, and the patch would be shelved sooner than its own policy says.
     * So the statement names the kind as well as the owner: `pull:%` is the inbound
     * prefix (see [SyncDeadLetterEntity.INBOUND_PREFIX]), and an outbound key matches
     * no row at all.
     *
     * @return how many rows were updated — zero when this owner has no such row.
     */
    @Query(
        "UPDATE sync_dead_letter SET attempts = attempts + 1 " +
            "WHERE patch_id = :id AND owner_id = :ownerId AND patch_id LIKE 'pull:%'",
    )
    suspend fun bumpInboundDelivery(
        id: String,
        ownerId: String,
    ): Int

    /**
     * Drops an account's oldest inbound rows, keeping the newest [keep] of them.
     *
     * The pull path writes a row per unreadable event, and nothing ever removes one,
     * so the shelf would grow for as long as the account kept pulling. The cap is per
     * account, because one account's unreadable events are not another's business.
     *
     * Only the inbound rows are touched: an outbound patch is the user's own work and
     * is never trimmed away by a policy about rows this device could not read.
     *
     * ## The row that must survive
     *
     * [protectedPatchId] is the row the caller has just written and is about to
     * report as shelved. It is never a candidate for deletion, and it is counted
     * among the [keep] rows that stay.
     *
     * The reason is that "the newest [keep] rows" is not a set the caller can
     * rely on: `failed_at` has millisecond resolution, so several unreadable
     * events can carry the same timestamp, and SQLite does not promise an order
     * among rows that tie. A row written at the cap could therefore fall outside
     * the limit and be deleted by the very trim that followed its insert — and
     * the caller, which saw the insert succeed, would report a diagnostic row that
     * is no longer on record. The cursor remains blocked independently of the shelf.
     *
     * So the protected row sorts first and the rest are the newest of what is
     * left, with `patch_id` as the tie-break so the choice is deterministic and
     * two devices trimming the same shelf keep the same rows.
     *
     * [keep] must be at least one, and the operation says so rather than
     * assuming it: a limit of zero would make the sub-query empty, and the delete
     * would then take every inbound row of the account - the protected one included.
     *
     * @return how many rows were dropped.
     */
    @Transaction
    suspend fun trimInboundForOwner(
        ownerId: String,
        keep: Int,
        protectedPatchId: String,
    ): Int {
        require(keep >= 1) {
            "the inbound shelf keeps at least one row, so keep must be at least one, not $keep"
        }
        return trimInboundForOwnerRows(ownerId, keep, protectedPatchId)
    }

    /**
     * The statement behind [trimInboundForOwner].
     *
     * The check that `keep` is at least one lives in the operation above, not here:
     * a limit of zero would make the sub-query empty and the delete would then take
     * every inbound row of the account - the protected one included. The statement
     * itself is the database's business; the contract of the limit is the caller's.
     */
    @Query(
        "DELETE FROM sync_dead_letter " +
            "WHERE owner_id = :ownerId AND patch_id LIKE 'pull:%' " +
            "AND patch_id NOT IN (" +
            "SELECT patch_id FROM sync_dead_letter " +
            "WHERE owner_id = :ownerId AND patch_id LIKE 'pull:%' " +
            "ORDER BY CASE WHEN patch_id = :protectedPatchId THEN 0 ELSE 1 END, " +
            "failed_at DESC, patch_id DESC LIMIT :keep)",
    )
    suspend fun trimInboundForOwnerRows(
        ownerId: String,
        keep: Int,
        protectedPatchId: String,
    ): Int

    /**
     * Counts the rows filed under [id] that belong to [ownerId].
     *
     * The check that a shelved event is really on the shelf, and really is this
     * account's row: an id alone would find another account's row too.
     */
    @Query("SELECT COUNT(*) FROM sync_dead_letter WHERE patch_id = :id AND owner_id = :ownerId")
    suspend fun countShelvedRow(
        id: String,
        ownerId: String,
    ): Int

    /**
     * Whether the profile a scope names is still there.
     *
     * The profile's row is the truth about a profile's life: the delete removes the
     * row, and nothing else does. A write that lands after the delete would put a row
     * under a profile that no longer exists — a row nobody reads, and a row that says
     * a change is on record when the change was erased with its profile.
     *
     * The guard asks whether the row is there, not whose it is: see
     * [DEFAULT_PROFILE_ID] for why the owner column cannot answer that question.
     */
    @Query("SELECT EXISTS(SELECT 1 FROM profiles WHERE id = :profileId)")
    suspend fun profileRowExists(profileId: String): Boolean

    /**
     * Shelves an inbound event and trims the shelf around it, in one transaction.
     *
     * ## Why this is one operation and not three
     *
     * The pull writes the row of an event it could not read, and then trims the
     * shelf it just wrote to. Written as separate statements, the shelf could
     * change in between: an erase of the account (a switch of user) can delete
     * the row between the write and the trim, and the trim of a row that is no
     * longer there is not an error - it deletes nothing and reports success. The
     * pull would then report the event as shelved while the row is gone. The same hole is open on the redelivery path: the
     * insert is ignored because the row is already there, the delivery count is
     * bumped, and a bump that reaches nothing says nothing about the row.
     *
     * So the whole sequence is one transaction, and the last thing it does is
     * look at the shelf: if the row is not there, the event is not on record, and
     * the caller is told so instead of being told that the event was shelved.
     *
     * The steps:
     *
     * 1. write the row, ignoring the write when the row is already there;
     * 2. on a redelivery, count one more delivery - and check that the count
     *    reached a row, because a bump that reaches nothing means the row is
     *    not this account's;
     * 3. check that the row is on the shelf;
     * 4. trim the rows over the cap, keeping this one.
     *
     * @param row the row to shelve - its key says which event it is;
     * @param keep how many inbound rows the account may keep, this one included;
     * @return whether the event is on the shelf when the transaction ends.
     */
    @Transaction
    suspend fun shelveInboundAndTrim(
        row: SyncDeadLetterEntity,
        keep: Int,
    ): Boolean {
        require(keep >= 1) {
            "the inbound shelf keeps at least one row, so keep must be at least one, not $keep"
        }
        // The profile has to be alive for the row to mean anything. A profile that
        // was deleted while the pull was running takes its shelf rows with it, and a
        // row written after that would be a row about a profile nobody holds: the
        // pull would report a successful diagnostic write for a deleted namespace.
        //
        // The check and the write are one transaction, so the delete and this write
        // are two writes to one database and the database serializes them: either the
        // row is committed first and the delete takes it with it, or the delete is
        // committed first and this write is refused.
        //
        // The account scope is not one of those profiles: it names no profile at all
        // (its profile id is empty), so there is no row to ask about and nothing to
        // have been deleted. Asking anyway would find nothing and refuse every row
        // the account scope writes - the pull would stop on the first unreadable
        // event the account itself sent, and it would stop there for good, because
        // the event is delivered again on every cycle. The default profile is exempt
        // for the same reason as elsewhere: it cannot be deleted, and its row may not
        // exist yet on a fresh install.
        if (!scopeIsAlive(row.ownerId, row.profileId)) return false
        val inserted = insertInbound(row)
        // The row is already there when the insert was ignored: this is another
        // delivery of the same event. The row keeps its first sighting's timestamps,
        // and the delivery count goes up by one. A bump that reaches no row means the
        // row is not this account's - the event is not on this shelf, and the caller
        // must hear about that rather than hear that the event was shelved.
        if (inserted < 0 && bumpInboundDelivery(row.patchId, row.ownerId) == 0) return false
        // The write succeeded, but the shelf is shared with everything else that
        // touches it. The row has to be there when this transaction ends, or the
        // event is not on record and the caller must report the diagnostic failure.
        if (countShelvedRow(row.patchId, row.ownerId) == 0) return false
        trimInboundForOwnerRows(row.ownerId, keep, row.patchId)
        return true
    }

    /**
     * Whether the profile a shelved row names is still there.
     *
     * The account scope names no profile at all, and the default profile cannot be
     * deleted, so neither of them has a row to ask about.
     */
    private suspend fun scopeIsAlive(
        ownerId: String,
        profileId: String,
    ): Boolean =
        acceptsInbound(SyncScope(ownerId, profileId)) &&
            (profileId.isEmpty() || profileId == DEFAULT_PROFILE_ID || profileRowExists(profileId))

    /**
     * Removes a dead-lettered patch so it can be put back on the outbox.
     *
     * An inbound row is refused, the same way [deleteOutbound] refuses it, and so
     * is a terminally rejected one: a refusal leaves the shelf when the user's
     * newer edit of the same document is accepted ([deleteRejectedForEntity]) or
     * when the owner is erased ([deleteForOwner]) — not through a delete that
     * names a patch id. The
     * put-back path is the reason: a restore puts a row on the outbox, and an
     * inbound row is a remote change this device could not read - on the outbox
     * it would travel as this device's own work. No production path calls this
     * yet, and the guard is here so that the first one cannot get it wrong.
     *
     * @return how many rows were removed, so a caller can tell "restored" from
     *   "there was nothing there". An explicit retry of a patch that is not on the
     *   shelf should say so rather than appear to succeed.
     */
    @Query(
        "DELETE FROM sync_dead_letter WHERE patch_id = :id " +
            "AND patch_id NOT LIKE 'pull:%' AND patch_id NOT LIKE 'reject:%'",
    )
    suspend fun delete(id: String): Int

    /**
     * Removes an outbound patch of the specified owner and refuses an inbound key.
     *
     * The put-back path is the reason: an inbound row is a remote change this device
     * could not read, and putting it on the outbox would send somebody else's change
     * as this device's own work. The delete therefore reports nothing deleted rather
     * than doing it. A terminally rejected row is refused as well — it is not
     * waiting to go back on the outbox, it is waiting for the user.
     *
     * @return how many rows were removed — zero for an inbound key or another owner.
     */
    @Query(
        "DELETE FROM sync_dead_letter WHERE patch_id = :id AND owner_id = :ownerId " +
            "AND patch_id NOT LIKE 'pull:%' AND patch_id NOT LIKE 'reject:%'",
    )
    suspend fun deleteOutbound(
        id: String,
        ownerId: String,
    ): Int

    @Query("SELECT * FROM sync_dead_letter WHERE patch_id = :id")
    suspend fun getByPatchId(id: String): SyncDeadLetterEntity?

    /**
     * The owner's outbound patches that a reachable cycle may **return** to the queue.
     *
     * A terminally rejected patch is not among them: the server said it will not be
     * accepted as it stands, so putting it back on the queue would send the very same
     * bytes at a server that already refused them. The rejection waits for the user,
     * not for the next cycle (ADR
     * `2026-12-21-a-terminally-rejected-change-is-kept-and-never-resent`).
     */
    @Query(
        "SELECT * FROM sync_dead_letter WHERE owner_id = :ownerId " +
            "AND patch_id NOT LIKE 'pull:%' AND patch_id NOT LIKE 'reject:%' " +
            "ORDER BY created_at, patch_id",
    )
    suspend fun outboundForOwner(ownerId: String): List<SyncDeadLetterEntity>

    /** The owner's terminally rejected patches — kept, never returned, waiting for the user. */
    @Query(
        "SELECT * FROM sync_dead_letter WHERE owner_id = :ownerId " +
            "AND patch_id LIKE 'reject:%' ORDER BY created_at, patch_id",
    )
    suspend fun rejectedForOwner(ownerId: String): List<SyncDeadLetterEntity>

    /** How many of the owner's patches the server refused for good. */
    @Query("SELECT COUNT(*) FROM sync_dead_letter WHERE owner_id = :ownerId AND patch_id LIKE 'reject:%'")
    suspend fun countRejectedForOwner(ownerId: String): Int

    /**
     * How many of the owner's shelved patches a reachable cycle may return to the queue.
     *
     * The reachability probe asks this question and not the total: a shelf that holds
     * nothing but terminally rejected patches has nothing to return, so it must not
     * make the cycle probe the server for nothing.
     */
    @Query(
        "SELECT COUNT(*) FROM sync_dead_letter WHERE owner_id = :ownerId " +
            "AND patch_id NOT LIKE 'pull:%' AND patch_id NOT LIKE 'reject:%'",
    )
    suspend fun countReturnableForOwner(ownerId: String): Int

    /**
     * Drops the terminally rejected patches of one document.
     *
     * This is the user's decision, and it is the only way a rejection leaves the
     * shelf: the user edited the document again, so the rejected change was replaced
     * by a newer one — the user's own action, not a cleanup a successful cycle did
     * on its own.
     *
     * @return how many rows were removed.
     */
    @Query(
        "DELETE FROM sync_dead_letter WHERE owner_id = :ownerId AND profile_id = :profileId " +
            "AND entity_type = :entityType AND entity_id = :entityId " +
            "AND patch_id LIKE 'reject:%'",
    )
    suspend fun deleteRejectedForEntity(
        ownerId: String,
        profileId: String,
        entityType: String,
        entityId: String,
    ): Int

    @Transaction
    suspend fun pendingSummary(
        ownerId: String,
        outboxDao: SyncOutboxDao,
    ): PendingSyncSummary {
        // The count is the work that is not on the server: the queue, the shelved
        // patches that will return by themselves, and the terminally rejected ones
        // that wait for the user. All three are pending for the user, so all three
        // are counted — a rejection the user has not dealt with is not a success.
        val shelved = countOutboundForOwner(ownerId)
        return PendingSyncSummary(
            count = shelved + outboxDao.countForOwner(ownerId),
            // A rejection is what the server refused for good, and the shelf is the
            // only place that is recorded: the `reject:` prefix is the single source
            // of truth about it. A queued patch with a `last_error` is not a
            // rejection — it is a change that could not be sent yet and that will be
            // offered again.
            hasRejected = countRejectedForOwner(ownerId) > 0,
        )
    }

    /**
     * Move the same patch into the queue and remove its shelf copy in one Room
     * transaction.
     *
     * Only the patches that may return are moved: a terminally rejected patch is not
     * among them, because the server refused it for good and the same bytes would be
     * refused again. It waits for the user instead.
     */
    @Transaction
    suspend fun restoreOutboundForOwner(
        ownerId: String,
        outboxDao: SyncOutboxDao,
    ) {
        if (!acceptsInbound(SyncScope.account(ownerId))) return
        for (row in outboundForOwner(ownerId)) {
            // Legacy rows without a profile are unassigned. Only a profile document
            // has a known account scope when its profile id is empty.
            val scope = SyncScope(ownerId, row.profileId)
            val knownScope = !scope.isAccountScoped || row.entityType == DocType.Profile.key
            if (!knownScope || !acceptsOutboundScope(scope)) continue
            outboxDao.insertIfAbsent(
                SyncOutboxEntity(
                    patchId = row.patchId,
                    ownerId = row.ownerId,
                    profileId = row.profileId,
                    entityId = row.entityId,
                    entityType = row.entityType,
                    payload = row.payload,
                    createdAt = row.createdAt,
                    lastError = row.lastError,
                ),
            )
            val queued = outboxDao.getByPatchId(row.patchId)
            if (queued != null && row.matches(queued)) {
                // An existing matching row keeps its own claim, retry budget and backoff.
                deleteOutbound(row.patchId, ownerId)
            }
        }
    }

    /**
     * A retry-budget exhaustion transfers the claimed patch atomically in the other direction.
     *
     * The transfer is one transaction, so the three stores cannot end up half moved. The
     * order of the statements is the shelf, then the marker, then the queue: the shelf is
     * where the patch becomes durable, the marker says that nothing is in flight, and the
     * queue is the last copy of the user's work until the shelf holds it.
     */
    @Transaction
    suspend fun shelveOutbound(
        failed: SyncDeadLetterEntity,
        claimToken: String?,
        outboxDao: SyncOutboxDao,
        shadowDao: SyncShadowDao,
    ): Boolean {
        require(!failed.patchId.startsWith(SyncDeadLetterEntity.INBOUND_PREFIX))
        val queued = outboxDao.getByPatchId(failed.patchId) ?: return false
        val scope = SyncScope(failed.ownerId, failed.profileId)
        val existing = getByPatchId(failed.patchId)
        val canMove =
            failed.matches(queued) && queued.claimToken == claimToken && acceptsOutboundScope(scope) &&
                (existing == null || existing.matches(queued))
        if (canMove) {
            insert(failed)
            shadowDao.release(failed.ownerId, failed.profileId, failed.entityType, failed.entityId, failed.patchId)
            outboxDao.delete(failed.patchId)
        }
        return canMove
    }

    /**
     * Files a patch the server refused for good, and takes it off the queue — in one
     * transaction.
     *
     * ## Why it is not [shelveOutbound]
     *
     * The two transfers look alike and are not. [shelveOutbound] files a patch whose
     * retry budget ran out: the server was busy or unreachable, so the same bytes may
     * well be accepted next time, and the row goes back to the queue by itself when a
     * reachable cycle runs. A **terminal rejection** is the opposite case — the server
     * said this change will not be accepted as it stands (`too_old`, `not_found`,
     * `shadow_mismatch`, `too_large`, `field_not_writable`, `row_unavailable`), and
     * re-sending the same bytes cannot change that answer.
     *
     * So the row is filed under [SyncDeadLetterEntity.REJECTED_PREFIX]: the payload,
     * the owner, the profile and the reason are kept — the user's change is not thrown
     * away — and the row is never returned to the queue on its own. The user decides
     * what happens to it: a newer edit of the same document replaces it
     * ([deleteRejectedForEntity]). See ADR
     * `2026-12-21-a-terminally-rejected-change-is-kept-and-never-resent`.
     *
     * ## Why the transfer is one transaction
     *
     * The outbox row is the only copy of the change until the server takes it. A
     * transfer that wrote the shelf row first and deleted the outbox row second could
     * lose the change between the two statements; one that deleted first and wrote
     * second could lose it the other way round. Both halves move together or not at
     * all.
     *
     * The row is released from the shadow as well: the change was not applied, so the
     * next local edit re-diffs from what the server really holds and carries the
     * fields again.
     *
     * @return whether the patch is on the shelf when the transaction ends.
     */
    @Transaction
    suspend fun shelveRejected(
        failed: SyncDeadLetterEntity,
        claimToken: String?,
        outboxDao: SyncOutboxDao,
        shadowDao: SyncShadowDao,
    ): Boolean {
        require(!SyncDeadLetterEntity.isInboundKey(failed.patchId))
        require(!SyncDeadLetterEntity.isRejectedKey(failed.patchId))
        val queued = outboxDao.getByPatchId(failed.patchId) ?: return false
        val scope = SyncScope(failed.ownerId, failed.profileId)
        val key = SyncDeadLetterEntity.rejectedKey(failed.patchId)
        val existing = getByPatchId(key)
        val canMove =
            failed.matches(queued) && queued.claimToken == claimToken && acceptsOutboundScope(scope) &&
                (existing == null || existing.matches(queued, key))
        if (!canMove) return false
        // A newer refusal of the same document replaces the older one: the shelf
        // holds one record per document, not a history of every refusal.
        deleteRejectedForEntity(
            failed.ownerId,
            failed.profileId,
            failed.entityType,
            failed.entityId,
        )
        insert(failed.copy(patchId = key))
        shadowDao.release(
            failed.ownerId,
            failed.profileId,
            failed.entityType,
            failed.entityId,
            failed.patchId,
        )
        outboxDao.delete(failed.patchId)
        return true
    }

    private suspend fun acceptsOutboundScope(scope: SyncScope): Boolean =
        acceptsInbound(scope) &&
            (scope.isAccountScoped || scope.profileId == DEFAULT_PROFILE_ID || profileRowExists(scope.profileId))

    private fun SyncDeadLetterEntity.matches(
        queued: SyncOutboxEntity,
        key: String = patchId,
    ): Boolean =
        patchId == key && ownerId == queued.ownerId && profileId == queued.profileId &&
            entityId == queued.entityId && entityType == queued.entityType && payload == queued.payload

    /**
     * Drops every account's shelved patches.
     *
     * The wholesale drain, and no substitute for [deleteForOwner]: the account switch
     * erases one account's shelf and leaves the rest, while this empties every
     * account's. Nothing in production calls it — a sign-out keeps local data
     * (REQ-UA-006), so the shelf outlives the account that left — and it exists as the
     * counterpart of the outbox's `clearAll`, for a reset with no owner to name.
     *
     * A switch that reached for this would take the incoming account's shelved work
     * with the outgoing one's, which is the failure [deleteForOwner] exists to prevent.
     */
    @Query("DELETE FROM sync_dead_letter")
    suspend fun clearAll()

    /**
     * Drops an account's shelved patches, and only that account's.
     *
     * REQ-UA-017's erase. Without the owner filter this would take the incoming
     * account's shelved work with it — the shelf can hold rows from several accounts,
     * since REQ-UA-006 keeps work across a sign-out.
     *
     * Both kinds of row go: an outbound patch and an inbound unreadable event are
     * both that account's work, and an erase that left one behind would leave a row
     * that nothing can ever remove.
     */
    @Query("DELETE FROM sync_dead_letter WHERE owner_id = :ownerId")
    suspend fun deleteForOwner(ownerId: String): Int

    /** Count rows owned by [ownerId], without deleting. For preview before erase. */
    @Query("SELECT COUNT(*) FROM sync_dead_letter WHERE owner_id = :ownerId")
    suspend fun countForOwner(ownerId: String): Int

    /**
     * Count the owner's **outbound** patches — the ones that could be put back on the
     * outbox.
     *
     * The erase's summary has to say what it will remove, and "12 shelved patches"
     * is a lie when three of them are remote changes this device could not read.
     */
    @Query("SELECT COUNT(*) FROM sync_dead_letter WHERE owner_id = :ownerId AND patch_id NOT LIKE 'pull:%'")
    suspend fun countOutboundForOwner(ownerId: String): Int

    /**
     * Count the owner's **inbound** unreadable events — the ones that cannot be
     * retried and are not this device's own work.
     */
    @Query("SELECT COUNT(*) FROM sync_dead_letter WHERE owner_id = :ownerId AND patch_id LIKE 'pull:%'")
    suspend fun countInboundForOwner(ownerId: String): Int
}
