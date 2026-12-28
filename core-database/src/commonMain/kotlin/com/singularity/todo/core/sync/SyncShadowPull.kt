package com.singularity.todo.core.sync

import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query

/**
 * The writes a pulled document makes to the shadow.
 *
 * These two statements are the inbound half of the shadow's contract: the pull that
 * applied a document has to say what the server holds, and it has to say it without
 * overwriting a newer state.
 *
 * They live in a parent interface rather than in [SyncShadowDao] itself for one reason:
 * the shadow's DAO is read by the whole application, and every statement it declares is
 * a promise the whole application holds. A wider interface is a wider contract to keep
 * in one's head. The shape is the one [SyncLifetimeQueries] already uses — a set of
 * statements the shadow's DAO inherits — and the two surfaces are used together, which
 * is the price of keeping each of them narrow.
 */
interface SyncShadowPullQueries {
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
}
