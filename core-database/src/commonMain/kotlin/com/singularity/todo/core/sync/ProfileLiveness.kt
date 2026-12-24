package com.singularity.todo.core.sync

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Query
import com.singularity.todo.core.database.ProfileEntity
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/** The per-device default profile has no deletable profile incarnation. */
const val DEFAULT_PROFILE_ID = "default"

/** Identity of an account's local sync history. Erasure rotates this row atomically. */
@Entity(tableName = "sync_owner_incarnations", primaryKeys = ["owner_id"])
data class OwnerIncarnation(
    @ColumnInfo("owner_id") val ownerId: String,
    @ColumnInfo("token") val token: String,
    @ColumnInfo("legacy_cursor_allowed") val legacyCursorAllowed: Boolean,
)

/** A local identity, deleted with its profile and excluded from backup and wire documents. */
@Entity(
    tableName = "profile_incarnations",
    primaryKeys = ["profile_id"],
    foreignKeys = [
        ForeignKey(
            entity = ProfileEntity::class,
            parentColumns = ["id"],
            childColumns = ["profile_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class ProfileIncarnation(
    @ColumnInfo("profile_id") val profileId: String,
    @ColumnInfo("token") val token: String,
    @ColumnInfo("legacy_cursor_allowed") val legacyCursorAllowed: Boolean,
)

/** Immutable identities read with the cursor, before the cycle performs network I/O. */
class InboundLifetime(
    val requestedScope: SyncScope,
    val ownerToken: String,
    val profiles: Map<String, String>,
    val deleteScope: SyncScope? = null,
) : AbstractCoroutineContextElement(Key) {
    val ownerId: String get() = requestedScope.ownerId

    companion object Key : CoroutineContext.Key<InboundLifetime>
}

data class PullStart(val lastLsn: Long, val lifetime: InboundLifetime?)

/** The checks are called inside the same Room write transaction as the guarded mutation. */
interface SyncLifetimeQueries {
    @Query("SELECT * FROM sync_owner_incarnations WHERE owner_id = :ownerId")
    suspend fun ownerIncarnation(ownerId: String): OwnerIncarnation?

    @Query("SELECT * FROM profile_incarnations WHERE profile_id = :profileId")
    suspend fun profileIncarnation(profileId: String): ProfileIncarnation?

    suspend fun acceptsInbound(scope: SyncScope): Boolean {
        val lifetime = coroutineContext[InboundLifetime] ?: return true
        return admits(lifetime, scope)
    }

    /**
     * The lifetime's own answer about a scope, without the coroutine context.
     *
     * The checks are the same as the ones the guard has always made, in the same
     * order: a delete under way refuses every scope but its own, an owner whose
     * incarnation moved on refuses every scope of its own, and a profile that was
     * deleted while the pull was running refuses the scope that named it.
     */
    private suspend fun admits(
        lifetime: InboundLifetime,
        scope: SyncScope,
    ): Boolean {
        if (lifetime.deleteScope != null && lifetime.deleteScope != scope) return false
        if (scope.ownerId != lifetime.ownerId || ownerIncarnation(scope.ownerId)?.token != lifetime.ownerToken) {
            return false
        }
        if (scope.isAccountScoped || scope.profileId == DEFAULT_PROFILE_ID) return true
        val captured = lifetime.profiles[scope.profileId]
        val current = profileIncarnation(scope.profileId)?.token
        return captured != null && current == captured
    }
}
