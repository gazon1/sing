package com.singularity.todo.core.sync

import com.singularity.todo.core.ids.IdGenerator
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Per-scope sync state, as the rest of the sync core sees it.
 *
 * Reads never fail: a scope that has never synced has a row with `last_lsn = 0`, not a
 * missing record. The first-run state is the normal state, and a null here would push
 * a branch into every caller for a case that is not exceptional.
 */
interface SyncStateRepository {
    fun observe(scope: SyncScope): Flow<SyncState>

    suspend fun get(scope: SyncScope): SyncState

    suspend fun capturePull(scope: SyncScope): PullStart = PullStart(get(scope).lastLsn, null)

    /**
     * Moves the download cursor of a scope.
     *
     * @return whether the cursor was moved. False when the scope's profile is gone:
     *   the cursor of a profile that no longer exists is not written, and a caller
     *   that read a cursor it did not write must not report the cycle as a
     *   successful one.
     */
    suspend fun setLastLsn(
        scope: SyncScope,
        lsn: Long,
    ): Boolean

    /**
     * Records that a scope synced successfully.
     *
     * @return whether the scope accepts completion. An erased incarnation returns
     *   false; pending changes leave the successful-sync timestamp untouched.
     */
    suspend fun recordSuccessfulSync(
        scope: SyncScope,
        at: Long,
    ): Boolean

    suspend fun setAutoSyncEnabled(
        scope: SyncScope,
        enabled: Boolean,
    )

    suspend fun setScheduledInterval(
        scope: SyncScope,
        interval: Duration,
    )

    /**
     * Records whether this scope uploads attachment payloads.
     *
     * Scoped like every other setting here, and deliberately so: a single global
     * key is exactly the defect this repository was created to remove.
     *
     * The value is stored but not yet acted upon — see
     * [com.singularity.todo.core.sync.ATTACHMENTS_SYNC_TRANSPORT_AVAILABLE] for why,
     * and why adding a runner-side observer today would be a new inert surface
     * rather than a fix.
     */
    suspend fun setAttachmentsSyncEnabled(
        scope: SyncScope,
        enabled: Boolean,
    )

    suspend fun setEnabledTriggers(
        scope: SyncScope,
        triggers: Set<SyncTrigger>,
    )

    suspend fun isSeedCompleted(scope: SyncScope): Boolean

    suspend fun setSeedCompleted(
        scope: SyncScope,
        completed: Boolean,
    )

    suspend fun clearAll()
}

/** [SyncStateEntity] with the conveniences callers actually want. */
data class SyncState(
    val lastLsn: Long = 0,
    val lastSuccessfulSyncAt: Long? = null,
    val deviceId: String? = null,
    val autoSyncEnabled: Boolean = true,
    val scheduledInterval: Duration = SyncStateEntity.DEFAULT_INTERVAL_MINUTES.minutes,
    val enabledTriggers: Set<SyncTrigger> = SyncTrigger.entries.toSet(),
    val seedCompleted: Boolean = false,
    /**
     * Stored preference only. See [SyncStateRepository.setAttachmentsSyncEnabled]:
     * it is not yet acted on, because there is no binary transport to act with.
     */
    val attachmentsSyncEnabled: Boolean = false,
) {
    companion object {
        fun from(entity: SyncStateEntity): SyncState =
            SyncState(
                lastLsn = entity.lastLsn,
                lastSuccessfulSyncAt = entity.lastSuccessfulSyncAt,
                deviceId = entity.deviceId,
                autoSyncEnabled = entity.autoSyncEnabled,
                scheduledInterval = entity.scheduledIntervalMinutes.minutes,
                enabledTriggers = entity.triggers,
                seedCompleted = entity.seedCompleted,
                attachmentsSyncEnabled = entity.attachmentsSyncEnabled,
            )
    }
}

/**
 * Room-backed [SyncStateRepository].
 *
 * ## One-time migration from the flat DataStore keys
 *
 * Sync state used to live in `user_settings` under `sync/last_lsn` and friends — one
 * value for the whole app, which is the bug this class exists to remove. The values are
 * adopted into the current scope on first use rather than dropped, because the cursor
 * is the one field whose loss is visible (the device re-downloads its history) and
 * because `deviceId` is the one field whose loss is *not* visible: regenerating it
 * makes the server treat the next sync as a brand-new client.
 *
 * Adoption is one-shot per scope and only when the row does not exist yet, so a scope
 * that has genuinely reset its cursor does not get the old value written back.
 */
internal class RoomSyncStateRepository(
    private val dao: SyncStateDao,
    private val legacyPrefs: SyncPrefs,
    private val idGenerator: IdGenerator,
) : SyncStateRepository {
    override fun observe(scope: SyncScope): Flow<SyncState> =
        dao.observe(scope.ownerId, scope.profileId).map { it?.let(SyncState::from) ?: SyncState() }

    override suspend fun get(scope: SyncScope): SyncState = ensureRow(scope)?.let(SyncState::from) ?: SyncState()

    override suspend fun capturePull(scope: SyncScope): PullStart = dao.capturePull(scope, adoptedEntity(scope))

    override suspend fun setLastLsn(
        scope: SyncScope,
        lsn: Long,
    ): Boolean {
        val existing = dao.get(scope.ownerId, scope.profileId)
        val adopted = if (existing == null) adoptedEntity(scope) else null
        return dao.setLastLsnForLiveProfile(scope.ownerId, scope.profileId, lsn, adopted)
    }

    override suspend fun recordSuccessfulSync(
        scope: SyncScope,
        at: Long,
    ): Boolean {
        val existing = dao.get(scope.ownerId, scope.profileId)
        val adopted = if (existing == null) adoptedEntity(scope) else null
        return dao.recordSuccessfulSyncForLiveProfile(scope.ownerId, scope.profileId, at, adopted)
    }

    override suspend fun setAutoSyncEnabled(
        scope: SyncScope,
        enabled: Boolean,
    ) {
        ensureRow(scope)
        dao.setAutoSyncEnabled(scope.ownerId, scope.profileId, enabled)
    }

    override suspend fun setScheduledInterval(
        scope: SyncScope,
        interval: Duration,
    ) {
        ensureRow(scope)
        dao.setScheduledIntervalMinutes(
            scope.ownerId,
            scope.profileId,
            interval.inWholeMinutes.toInt().coerceAtLeast(1),
        )
    }

    override suspend fun setEnabledTriggers(
        scope: SyncScope,
        triggers: Set<SyncTrigger>,
    ) {
        ensureRow(scope)
        dao.setEnabledTriggers(scope.ownerId, scope.profileId, SyncTrigger.toCsv(triggers))
    }

    override suspend fun setAttachmentsSyncEnabled(
        scope: SyncScope,
        enabled: Boolean,
    ) {
        ensureRow(scope)
        dao.setAttachmentsSyncEnabled(scope.ownerId, scope.profileId, enabled)
    }

    override suspend fun isSeedCompleted(scope: SyncScope): Boolean = get(scope).seedCompleted

    override suspend fun setSeedCompleted(
        scope: SyncScope,
        completed: Boolean,
    ) {
        ensureRow(scope)
        dao.setSeedCompleted(scope.ownerId, scope.profileId, completed)
    }

    override suspend fun clearAll() = dao.clearAll()

    /**
     * The row of a scope that has never synced, or null when it already has one.
     *
     * The device id is generated, not adopted — the old one lived in the session store,
     * and inventing a second source of truth for it would be worse than generating a
     * fresh one. Generating it here rather than at first use means the row is complete
     * the moment it exists, so nothing ever sends a sync labelled with an empty
     * device.
     */
    private fun adoptedEntity(scope: SyncScope): SyncStateEntity =
        SyncStateEntity(
            ownerId = scope.ownerId,
            profileId = scope.profileId,
            lastLsn = legacyPrefs.lastLsn,
            lastSuccessfulSyncAt = legacyPrefs.lastSuccessfulSyncAt,
            deviceId = idGenerator.next(),
            autoSyncEnabled = legacyPrefs.autoSyncEnabled,
            scheduledIntervalMinutes =
                legacyPrefs.scheduledInterval
                    .inWholeMinutes
                    .toInt()
                    .coerceAtLeast(1),
            enabledTriggers = SyncTrigger.toCsv(legacyPrefs.enabledTriggers),
        )

    /**
     * The scope's row, created when it has none.
     *
     * A scope whose profile is gone gets no row: the row would be an orphan under a
     * profile nobody holds any more. The profile's row is the truth about the
     * profile's life — the delete removes it, and nothing else does — so a pull
     * that is still running when the profile is deleted must not put one back.
     */
    private suspend fun ensureRow(scope: SyncScope): SyncStateEntity? {
        val existing = dao.get(scope.ownerId, scope.profileId)
        if (existing != null) return existing
        return dao.ensureRowForLiveProfile(scope.ownerId, scope.profileId, adoptedEntity(scope))
    }
}

/**
 * Supplies the scope sync currently operates on.
 *
 * A port rather than a direct dependency, because `core` must not reach into
 * `feature/profile` to ask which profile is active. The binding lives where both the
 * auth session and the profile are already known.
 */
interface SyncScopeProvider {
    val current: Flow<SyncScope?>
}
