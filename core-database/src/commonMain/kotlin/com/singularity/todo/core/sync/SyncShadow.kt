package com.singularity.todo.core.sync

import androidx.room3.ColumnInfo
import androidx.room3.Dao
import androidx.room3.Entity
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Transaction

/**
 * What the server is known to hold for one entity, per scope.
 *
 * ## Why the client has to remember this
 *
 * To send a diff rather than a snapshot, the client needs the state the diff should
 * be taken against — and after a push the server's state is the client's only copy
 * of it. Sending the whole entity on every edit works without any of this, which is
 * why it is tempting: it costs bandwidth, it overwrites a concurrent edit to a
 * field the user did not touch, and it makes the server's per-field merge
 * (REQ-OS-003) impossible to implement, because the patch no longer says which
 * fields the user actually changed.
 *
 * ## Two columns, not one, and why
 *
 * `confirmed_json` is what the server has. `in_flight_json` is what a queued patch
 * will bring it to. They differ while a patch is in the outbox, and the diff is
 * taken against `confirmed_json` — the state the server really holds. A patch
 * built against `in_flight_json` would drop the fields the queued patch carries:
 * coalescing replaces that patch's row in the outbox, so the fields it carried
 * have to be carried by its replacement.
 *
 * The in-flight column earns its place anyway: it is what a push response promotes
 * to confirmed, and the patch id beside it is the guard that tells a stale response
 * from the current one.
 *
 * A single "last uploaded" column cannot express the two, and the bug it produces is
 * invisible: every patch is applied correctly, and the fields only the queued patch
 * carried are quietly gone.
 */
@Entity(tableName = "sync_shadow", primaryKeys = ["owner_id", "profile_id", "entity_type", "entity_id"])
data class SyncShadowEntity(
    @ColumnInfo("owner_id") val ownerId: String,
    @ColumnInfo("profile_id") val profileId: String,
    @ColumnInfo("entity_type") val entityType: String,
    @ColumnInfo("entity_id") val entityId: String,
    /** Serialised entity state the server is known to hold. */
    @ColumnInfo("confirmed_json") val confirmedJson: String,
    /** State a queued patch will bring the server to, or null when nothing is queued. */
    @ColumnInfo("in_flight_json") val inFlightJson: String? = null,
    /** The patch that produced [inFlightJson]; the guard on promoting it. */
    @ColumnInfo("in_flight_patch_id") val inFlightPatchId: String? = null,
    /**
     * The row version the server reported for this entity, 0 when it has never
     * confirmed one.
     *
     * It lives here and not on the six entity tables because this is the sync layer's
     * own record of what the server holds — [confirmedJson] is already that, and a
     * version without the state it belongs to would be half a fact. Writing it to the
     * feature tables instead would mean the sync engine reaching into six repositories
     * to acknowledge a push, which is the direction the layering runs away from.
     */
    @ColumnInfo(name = "server_version", defaultValue = "0")
    val serverVersion: Long = 0,
)

/**
 * DAO for [SyncShadowEntity].
 *
 * The promotion query is guarded on `in_flight_patch_id` rather than on `entity_id`
 * alone. Without the guard, a response arriving for a superseded patch would promote
 * that patch's state over a newer queued one, and the newer patch's fields would
 * never be sent — a silent loss that no counter would show.
 */
@Dao
interface SyncShadowDao : SyncLifetimeQueries {
    /**
     * Whether the profile a scope names is still there.
     *
     * The profile's row is the truth about a profile's life: the delete removes the
     * row, and nothing else does. A shadow row written after the delete would be a
     * row about a profile nobody holds any more — and a shadow is what the next push
     * diffs against, so an orphan shadow is a patch built against a base that is not
     * there.
     *
     * The guard asks whether the row is there, not whose it is: see
     * [DEFAULT_PROFILE_ID] for why the owner column cannot answer that question.
     */
    @Query("SELECT EXISTS(SELECT 1 FROM profiles WHERE id = :profileId)")
    suspend fun profileRowExists(profileId: String): Boolean

    /**
     * Records what the server holds for an entity the pull has just applied.
     *
     * The liveness check and the write are one transaction: a shadow written after
     * the profile delete would outlive the profile it describes, and the delete and
     * the write are two writes to one database, so the database serializes them.
     *
     * The in-flight marker is left alone: only the confirmed state moves.
     *
     * The account scope is exempt from the liveness check: it names no profile — it
     * belongs to the account itself — so there is no profile row to ask about. The
     * profile scopes ask about their row, and the default profile is always alive.
     *
     * @return whether the shadow was written.
     */
    @Transaction
    suspend fun confirmPulledEntity(
        ownerId: String,
        profileId: String,
        entityType: String,
        entityId: String,
        json: String,
    ): Boolean {
        if (!acceptsInbound(SyncScope(ownerId, profileId))) return false
        if (profileId.isNotEmpty() && profileId != DEFAULT_PROFILE_ID && !profileRowExists(profileId)) {
            return false
        }
        val updated = updateConfirmed(ownerId, profileId, entityType, entityId, json)
        if (updated == 0) {
            // No shadow yet: this entity was never pushed by this device, and one is
            // inserted so the first push diffs against the server's state instead of
            // an empty base.
            upsert(
                SyncShadowEntity(
                    ownerId = ownerId,
                    profileId = profileId,
                    entityType = entityType,
                    entityId = entityId,
                    confirmedJson = json,
                ),
            )
        }
        return true
    }

    @Query(
        "SELECT * FROM sync_shadow WHERE owner_id = :ownerId AND profile_id = :profileId " +
            "AND entity_type = :entityType AND entity_id = :entityId",
    )
    suspend fun get(
        ownerId: String,
        profileId: String,
        entityType: String,
        entityId: String,
    ): SyncShadowEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: SyncShadowEntity)

    /**
     * Writes a shadow that is not there yet, and ignores the write when it is.
     *
     * The ignored insert is the point: a document this device never pushed has no
     * shadow until the server holds it, and two writers that confirm the same
     * document at the same time must not overwrite each other's row. The caller reads
     * the row back to find out which of the two happened.
     *
     * @return the id of the new row, or `-1` when the row was already there.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(entity: SyncShadowEntity): Long

    /**
     * Writes the confirmed state of a pulled document, but only over an older one.
     *
     * The guard is in the statement rather than in the caller: the check and the write
     * are one statement, so a confirmation that arrives while another confirmation is
     * being written cannot read an old version and then write an old version over a
     * new one.
     *
     * The in-flight marker and the in-flight fields are left alone. A pull
     * confirmation moves the confirmed state only: it must neither clear nor promote a
     * local pending mutation, and a pending mutation that is newer than the
     * confirmation keeps its marker.
     *
     * @return how many rows were written — zero when there is no shadow yet, or when
     *   the shadow holds a newer confirmed version.
     */
    @Query(
        "UPDATE sync_shadow SET confirmed_json = :json, server_version = :version " +
            "WHERE owner_id = :ownerId AND profile_id = :profileId " +
            "AND entity_type = :entityType AND entity_id = :entityId " +
            "AND server_version <= :version",
    )
    suspend fun confirmPulled(
        ownerId: String,
        profileId: String,
        entityType: String,
        entityId: String,
        json: String,
        version: Long,
    ): Int

    /**
     * The shadows of **many** entities, read in one statement.
     *
     * The batched form of [get]. The scope is the same; the ids are the ones the caller
     * is about to write patches for, and the rows that come back are the ones those
     * patches have to be diffed against.
     */
    @Query(
        "SELECT * FROM sync_shadow WHERE owner_id = :ownerId AND profile_id = :profileId " +
            "AND entity_id IN (:entityIds)",
    )
    suspend fun getAll(
        ownerId: String,
        profileId: String,
        entityIds: List<String>,
    ): List<SyncShadowEntity>

    /**
     * Writes many shadows at once — the batched form of [upsert].
     *
     * Same rows, same conflict strategy, one transaction.
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<SyncShadowEntity>)

    /**
     * Replaces only the confirmed state, leaving any in-flight marker untouched.
     *
     * Used by the pull path to keep the shadow current with the server's state
     * (and its claims) without clobbering a queued patch's base. Returns the
     * number of rows changed: 0 means no shadow exists yet for this entity, and
     * the caller inserts a fresh row instead.
     */
    @Query(
        "UPDATE sync_shadow SET confirmed_json = :json " +
            "WHERE owner_id = :ownerId AND profile_id = :profileId " +
            "AND entity_type = :entityType AND entity_id = :entityId",
    )
    suspend fun updateConfirmed(
        ownerId: String,
        profileId: String,
        entityType: String,
        entityId: String,
        json: String,
    ): Int

    /**
     * Promotes the in-flight state to confirmed, but only if [patchId] is still the
     * patch that owns the in-flight state.
     *
     * Returns the number of rows changed: 0 means a newer patch superseded this one,
     * and the promotion must not happen.
     */
    @Query(
        "UPDATE sync_shadow SET confirmed_json = :json, in_flight_json = NULL, " +
            "in_flight_patch_id = NULL, server_version = COALESCE(:serverVersion, server_version) " +
            "WHERE owner_id = :ownerId AND profile_id = :profileId AND entity_type = :entityType " +
            "AND entity_id = :entityId AND in_flight_patch_id = :patchId",
    )
    suspend fun confirm(
        ownerId: String,
        profileId: String,
        entityType: String,
        entityId: String,
        patchId: String,
        json: String,
        /**
         * The version the server reported, or null to leave the stored one alone.
         *
         * Null rather than 0 because a response may legitimately carry no version,
         * and a default of 0 would silently reset a version the client already had —
         * which puts the next patch's base back to "the server has never seen this row",
         * and that is the condition `not_found` answers. The query uses
         * `COALESCE` for it, because binding a null into the column would store a null
         * rather than skip the assignment.
         */
        serverVersion: Long? = null,
    ): Int

    /**
     * Drops the in-flight marker without advancing the confirmed state.
     *
     * Used when a patch is abandoned — dead-lettered, or rejected as permanently
     * unapplicable. The next local edit then re-diffs from [SyncShadowEntity.confirmedJson]
     * and re-sends the fields the abandoned patch would have carried, which is the
     * whole point of not advancing `confirmed_json` optimistically.
     */
    @Query(
        "UPDATE sync_shadow SET in_flight_json = NULL, in_flight_patch_id = NULL " +
            "WHERE owner_id = :ownerId AND profile_id = :profileId AND entity_type = :entityType " +
            "AND entity_id = :entityId AND in_flight_patch_id = :patchId",
    )
    suspend fun release(
        ownerId: String,
        profileId: String,
        entityType: String,
        entityId: String,
        patchId: String,
    ): Int

    @Query("DELETE FROM sync_shadow WHERE owner_id = :ownerId AND profile_id = :profileId")
    suspend fun clearScope(
        ownerId: String,
        profileId: String,
    )

    /**
     * Drops an account's shadow rows across **every** profile it owns.
     *
     * REQ-UA-017's erase, and the reason it is not [clearScope]: the shadow is keyed by
     * `(owner_id, profile_id)`, and a switch must take every profile the owner has, not
     * the one that happens to be active.
     *
     * The owner here is the account id, which is what `SyncScope.ownerId` carries — not a
     * composed `"profile/owner"` id. Leaving a shadow behind would make the next sync for
     * that owner believe the server had already confirmed a document the device no
     * longer holds.
     */
    @Query("DELETE FROM sync_shadow WHERE owner_id = :ownerId")
    suspend fun deleteForOwner(ownerId: String): Int

    /** Count rows owned by [ownerId], without deleting. For preview before erase. */
    @Query("SELECT COUNT(*) FROM sync_shadow WHERE owner_id = :ownerId")
    suspend fun countForOwner(ownerId: String): Int

    @Query("DELETE FROM sync_shadow")
    suspend fun clearAll()
}
