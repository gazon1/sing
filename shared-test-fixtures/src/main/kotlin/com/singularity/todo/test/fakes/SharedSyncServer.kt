@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.test.fakes

import com.singularity.todo.core.sync.BatchPushRequest
import com.singularity.todo.core.sync.BatchPushResponse
import com.singularity.todo.core.sync.DeltaPatch
import com.singularity.todo.core.sync.DeviceRegistration
import com.singularity.todo.core.sync.DeviceRegistrySnapshot
import com.singularity.todo.core.sync.DocType
import com.singularity.todo.core.sync.FieldChange
import com.singularity.todo.core.sync.FieldOp
import com.singularity.todo.core.sync.Hlc
import com.singularity.todo.core.sync.LegacyClientObservation
import com.singularity.todo.core.sync.PatchResult
import com.singularity.todo.core.sync.ProfileSnapshot
import com.singularity.todo.core.sync.RegisteredSyncDevice
import com.singularity.todo.core.sync.SyncApiClient
import com.singularity.todo.core.sync.SyncContract
import com.singularity.todo.core.sync.SyncDeviceApi
import com.singularity.todo.core.sync.SyncEvent
import com.singularity.todo.core.sync.SyncEventType
import com.singularity.todo.core.sync.SyncEventsPage
import com.singularity.todo.core.sync.SyncOutboxEntity
import com.singularity.todo.core.sync.SyncProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Clock

/**
 * In-memory sync server shared by several [SyncApiClient] instances.
 *
 * Each instance wraps the same [SharedSyncServer] but is authenticated as a
 * different account, so a push on one device reaches the other devices of that
 * account — and nobody else's.
 *
 * ## What it mirrors
 *
 * The server the app really talks to is the Postgres schema captured in
 * `supabase/migrations/2026-10-07-sync_schema.sql`, and the part of it a test
 * can observe is the merge. This fixture reproduces that merge:
 *
 * - **Per-field last-writer-wins.** A field is written only when the patch's
 *   clock beats the clock stored for *that field* — [Hlc] orders by physical
 *   time, then counter, then node id. Two devices that edit different fields
 *   both keep their edit; two devices that edit the same field keep the later
 *   one, and the loser is told so (`lost`) rather than being told it landed.
 * - **A version in every answer.** The row's version moves only when a patch
 *   changed something, and the answer carries the row's version as it stands
 *   afterwards. It is the row's number, not the patch's, so the same field is
 *   filled whether the patch won, lost, or was refused: the losing device is
 *   still told where the row stands, which is what its next diff needs.
 * - **A refusal.** A patch that names a field the server does not accept is
 *   refused whole with `field_not_writable` and writes nothing. Whole, not in
 *   part: applying the operations the allowlist accepts and dropping the rest
 *   would answer `ok` for a patch the server half threw away, and the device
 *   would settle the outbox row that carried the dropped operation.
 * - **Idempotency.** A patch id already applied for that account is answered
 *   from the cache and is not applied twice.
 * - **Scoping.** The account is the owner: another account's rows and events
 *   are invisible. A profile is a dimension inside an account — the same entity
 *   id in two profiles is two documents.
 * - **The kind of each operation.** A field's clock decides whether the
 *   operation is applied at all; once it is, the kind decides what the document
 *   does. `set` states a value, `unset` clears the field, `append` extends a
 *   list and `remove` shrinks it.
 * - **A whole row on the wire.** A pull event carries the whole row, not the
 *   operations that changed it, so the receiving device applies the merged
 *   state rather than replaying somebody else's diff. "The whole row" means
 *   every field the type has — null for the ones no patch ever wrote — not only
 *   the fields some patch happened to mention. A device that pulls this feed
 *   writes `data` as the row (see `PullEventHandler`): it is the row, not a
 *   diff, so two devices that both pull converge on the same document.
 * - **A write is a change, or it is not a write.** An operation whose clock wins
 *   but whose effect on the document is nil — an `unset` of a field that was
 *   never set, a `set` of a null value to a field that is already clear, a
 *   `remove` of an element no list holds — leaves the row's version and the
 *   field's clock exactly as they were, and the patch is answered with
 *   `ok, lost` because the row kept what it had. Otherwise a patch that changed
 *   nothing would move the version and put an event on the feed carrying a
 *   document identical to the one already there.
 * - **A deletion that is part of the row.** A delete patch writes the server's
 *   own tombstone, the `deletedAt` document field, with the patch's clock. The
 *   deletion therefore takes part in the per-field comparison like any other
 *   write: a later edit to another field changes that field but cannot bring
 *   the row back, and a deletion whose clock is older than the stored one loses.
 * - **A deletion that is delivered even for a row the server never held.** A
 *   delete creates the row it names when the server has none, writes the
 *   tombstone into it and puts it on the feed. The deleting device holds a copy
 *   of that row, which is proof the row exists on some device — answering `ok`
 *   with no event would leave every other device's copy alive and settle the
 *   sender's outbox row, so nothing would ever retry it.
 *
 * ## What it deliberately does not do
 *
 * - **It does not check the patch's base version.** The server does not either:
 *   the merge is per field, and the base version is the client's own bookkeeping.
 * - **It does not reproduce the server's hardcoded version.** The SQL answers
 *   `newVersion` with the number of operations that were applied, which the
 *   schema file itself records as a defect (#207). This fixture answers with
 *   the row's version, because the client records that number as the row's
 *   version and would otherwise be told a fiction. The number is the row's in
 *   every answer, refused and lost included, so a device is never told that a
 *   patch which changed nothing produced a version of its own.
 * - **It does not reproduce the server's silent half-apply.** The SQL filters
 *   out the operations the allowlist refuses and answers `ok` for the rest, so
 *   the dropped operation is settled along with the outbox row that carried it.
 *   This fixture refuses the patch instead, and the difference is the one a
 *   carrier test can see: a device that names a field the server will not take
 *   is told so, rather than being told that its patch landed.
 *
 * ## Why it is not a replacement for Supabase
 *
 * It is a fixture. It has no rows table, no field allowlist table read from the
 * seed, no RLS, no `owner_id` derived from a session — the account is the
 * transport's identity and nothing else. It is enough for a test to assert that
 * two devices really merge, and it is not enough to be the server.
 *
 * @param clock the clock the server stamps its events with. Defaults to [FakeClock]
 *   so the server reads no wall clock: the detekt rule `NoDirectClockSystem` bans
 *   `Clock.System` in every source set, and a fake that reached for it would fail
 *   the rule's own check that nothing under `test/fakes/` reads the system clock.
 *   Nothing reads the events' `createdAt`, so a fixed epoch is enough.
 */
class SharedSyncServer(private val clock: Clock = FakeClock()) {
    private val mutex = Mutex()

    /** The rows the server holds, keyed by owner, profile, type and entity. */
    private val rows = mutableMapOf<RowKey, ServerRow>()

    /** The event feed, one list per owner. The lsn counter is global. */
    private val events = mutableMapOf<String, MutableList<SyncEvent>>()

    /** Registered devices per account, keyed by device id. */
    private val devices = mutableMapOf<String, MutableMap<String, StoredDevice>>()

    /** Last time an account called the legacy pull RPC without capabilities. */
    private val legacyObservations = mutableMapOf<String, Long>()

    /**
     * The answers already given, keyed by [PatchKey]: the owner, the profile,
     * the row's type and entity, and the patch id. The row's dimensions are in
     * the key because an answer is an answer about a row; [PatchKey] carries the
     * reason for each one.
     *
     * Bounded: see [MAX_RETAINED_ANSWERS]. Insertion ordered so the oldest
     * answer is the one evicted.
     *
     * Bounded idempotency: an answer older than the window is evicted, and a
     * replay of that patch id is applied again. SET operations are protected by
     * per-field HLC comparison, but APPEND is not intrinsically idempotent, so
     * a replay after eviction can append the same element twice.
     */
    private val answers = LinkedHashMap<PatchKey, PatchResult>()

    private var lsn: Long = 0L

    /**
     * The gate a paused pull waits at, or null when no pull is paused.
     *
     * Read and written from the test's thread and the pull's thread alike, so
     * it is volatile: a pull that is armed must see the gate, and a pull that
     * is released must see the release.
     */
    @Volatile
    private var pullGate: PullPause? = null

    /** One client transport authenticated as [account]. */
    fun client(account: String): SharedSyncClient = SharedSyncClient(this, account)

    /**
     * Suspends every pull until it is released.
     *
     * The seam a carrier needs to interleave a device-side action with a pull
     * that is in flight: the profile switch happens on the device, the pull is
     * on the server, and only the test decides which of them comes first.
     *
     * The pause is taken *before* the server's lock, so a paused pull does not
     * block the other device's push — the scenario needs the other device to
     * keep working while this one waits.
     */
    fun pausePulls(): PullPause {
        val gate = PullPause()
        pullGate = gate
        return gate
    }

    internal suspend fun push(
        request: BatchPushRequest,
        account: String,
    ): BatchPushResponse =
        mutex.withLock {
            BatchPushResponse(
                // The scope of a row is the **patch's** scope, not the request's: one
                // request carries the active profile's rows and the account's — the
                // profile documents, which belong to the account — and each patch says
                // which scope its row lives in. The real server reads it the same way
                // (`sync_batch_apply` takes the profile id from the patch), and a fake
                // that filed every row under the request's scope would put a profile
                // document in a profile's namespace.
                request.patches.map { patch ->
                    applyPatch(patch.profileId ?: request.profileId, patch, account)
                },
            )
        }

    internal suspend fun pull(
        sinceLsn: Long,
        limit: Int,
        account: String,
    ): List<SyncEvent> = pullPage(sinceLsn, limit, account, capabilities = null, recordLegacy = true).events

    /**
     * Capabilities-aware pull page, mirroring the production server: the window is
     * the first [limit] rows after the cursor regardless of type, the returned events
     * are the supported subset, [SyncEventsPage.nextLsn] advances over rows the
     * client does not support, and [SyncEventsPage.hasMore] reports whether any row
     * remains after that position.
     */
    internal suspend fun pullPage(
        sinceLsn: Long,
        limit: Int,
        account: String,
        capabilities: Set<String>?,
        recordLegacy: Boolean,
    ): SyncEventsPage {
        // Before the lock: a pull that waits here must not hold the server,
        // or the other device could not push while this one is paused.
        pullGate?.enter()
        return mutex.withLock {
            val now = clock.now().toEpochMilliseconds()
            if (recordLegacy && capabilities == null) {
                legacyObservations[account] = now
            }
            // No sort: the feed is append-only and [prune] only removes entries,
            // so it is already ordered by `serverLsn` — filtering preserves that
            // order, and the first `limit` of it is the window.
            val accountEvents = events[account].orEmpty()
            val window = accountEvents.filter { it.serverLsn > sinceLsn }.take(limit)
            val allowed =
                capabilities
                    ?: SyncContract.wireCapabilityKeys(SyncContract.LEGACY_CAPABILITIES).toSet()
            val supported = window.filter { it.entityType.key in allowed }
            val nextLsn = window.maxOfOrNull { it.serverLsn } ?: sinceLsn
            val hasMore = accountEvents.any { it.serverLsn > nextLsn }
            SyncEventsPage(events = supported, nextLsn = nextLsn, hasMore = hasMore)
        }
    }

    internal suspend fun registerDevice(
        registration: DeviceRegistration,
        account: String,
    ) {
        mutex.withLock {
            val now = clock.now().toEpochMilliseconds()
            val byAccount = devices.getOrPut(account) { mutableMapOf() }
            val existing = byAccount[registration.deviceId]
            byAccount[registration.deviceId] =
                StoredDevice(
                    registration = registration,
                    lastSeenAt = now,
                    createdAt = existing?.createdAt ?: now,
                )
        }
    }

    internal suspend fun listDevices(account: String): DeviceRegistrySnapshot =
        mutex.withLock {
            val now = clock.now().toEpochMilliseconds()
            val windowMillis =
                SyncContract.DEVICE_ACTIVE_WINDOW_DAYS.toLong() * MILLIS_PER_DAY
            val currentKeys = SyncContract.wireCapabilityKeys(SyncContract.CURRENT_CAPABILITIES).toSet()
            val registered =
                devices[account]
                    .orEmpty()
                    .values
                    .sortedByDescending { it.lastSeenAt }
                    .map { stored ->
                        val registration = stored.registration
                        val missing = (currentKeys - registration.capabilities).sorted().toSet()
                        RegisteredSyncDevice(
                            deviceId = registration.deviceId,
                            deviceName = registration.deviceName,
                            platform = registration.platform,
                            appVersion = registration.appVersion,
                            protocolVersion = registration.protocolVersion,
                            capabilities = registration.capabilities,
                            missingCapabilities = missing,
                            needsUpdate = missing.isNotEmpty(),
                            isActive = now - stored.lastSeenAt <= windowMillis,
                            lastSeenAt = stored.lastSeenAt,
                            createdAt = stored.createdAt,
                        )
                    }
            val legacy =
                legacyObservations[account]
                    ?.takeIf { now - it <= windowMillis }
                    ?.let { LegacyClientObservation(lastSeenAt = it) }
            DeviceRegistrySnapshot(devices = registered, legacyObservation = legacy)
        }

    internal suspend fun deleteDevice(
        deviceId: String,
        account: String,
    ): Boolean =
        mutex.withLock {
            devices[account]?.remove(deviceId) != null
        }

    /**
     * The account's current profile documents, and the LSN the snapshot was taken at.
     *
     * The boundary is the account's newest event, which is what the server states: an
     * event at or below it was committed before the snapshot was read, so the snapshot
     * already carries it.
     */
    internal suspend fun profileSnapshot(account: String): ProfileSnapshot =
        mutex.withLock {
            val documents =
                rows.entries
                    .filter { (key, _) ->
                        key.account == account && key.entityType == DocType.Profile && key.profileId.isEmpty()
                    }.sortedBy { it.key.entityId }
                    .map { (key, row) ->
                        JsonObject(
                            row.storedDocument() +
                                mapOf(
                                    "id" to JsonPrimitive(key.entityId),
                                    "userId" to JsonPrimitive(account),
                                ),
                        )
                    }
            val boundaryLsn = events[account].orEmpty().maxOfOrNull { it.serverLsn } ?: 0L
            ProfileSnapshot(documents = documents, boundaryLsn = boundaryLsn)
        }

    // Not a `suspend` function: there is nothing to suspend for. The client's own
    // `testConnection` is the suspending one — it is the port's method.
    internal fun testConnection(): Result<Unit> = Result.success(Unit)

    /**
     * Answers one patch, from the cache when the same patch id was already
     * applied for this account, profile and entity.
     *
     * The cache is the server's idempotency table: a client that retries after
     * a timeout gets the original answer back instead of applying twice. A
     * refused patch is not remembered — the server refuses it again, and the
     * answer costs nothing to recompute.
     *
     * The key carries the profile because the row does: the same entity id in
     * two profiles is two documents, so an answer given in one profile must not
     * be replayed as the answer for the other — that would settle a patch
     * against a row it never touched, silently. It carries the entity too, for
     * the same reason one step further out: a patch id names one patch, and a
     * patch names one entity.
     */
    private fun applyPatch(
        profileId: String,
        patch: DeltaPatch,
        account: String,
    ): PatchResult {
        val key = PatchKey(account, profileId, patch.entityType, patch.entityId, patch.patchId)
        val cached = answers[key]
        if (cached != null) return cached.copy(cached = true)
        val answer =
            if (patch.isDelete) {
                deleteRow(profileId, patch, account)
            } else {
                mergePatch(profileId, patch, account)
            }
        if (answer.ok) remember(key, answer)
        return answer
    }

    /**
     * Records one answer, evicting the oldest once [MAX_RETAINED_ANSWERS] are
     * held.
     *
     * A remembered answer only matters for the retry window, so an answer older
     * than the window is worthless; without the bound a fixture driven in a loop
     * keeps one [PatchResult] per patch for the life of the JVM.
     */
    private fun remember(
        key: PatchKey,
        answer: PatchResult,
    ) {
        answers[key] = answer
        while (answers.size > MAX_RETAINED_ANSWERS) {
            val oldest = answers.keys.first()
            answers.remove(oldest)
        }
    }

    /**
     * Merges one patch into the row it names, field by field.
     *
     * The merge is the server's own: a field is written when the patch's clock
     * beats the clock stored for that field, the operation's kind decides what
     * the write does to the document, and the clocks and the values are read and
     * written from the same row — there is no window between them.
     *
     * The allowlist is applied to the patch as a whole, before any field is
     * written, so a patch the server cannot take in full writes nothing. A patch
     * that names no clock is refused for the same reason: it is the legacy shape,
     * whose absent document the server expands into zero operations.
     *
     * A patch that carries a clock and no operations is *not* a refusal. Nothing
     * changed, so there is nothing to refuse, and the answer is the one a patch
     * whose every field lost gets: `ok`, `lost`, and the row's version. Refusing
     * it would land in [SyncProtocol.TERMINAL_ERRORS] and dead-letter a patch
     * that says only "nothing happened".
     */
    private fun mergePatch(
        profileId: String,
        patch: DeltaPatch,
        account: String,
    ): PatchResult {
        val key = RowKey(account, profileId, patch.entityType, patch.entityId)
        val clock = patch.hlc
        val allowed = SyncContract.serverFieldsFor(patch.entityType)
        // The allowlist is the whole rule, and the contract derives it: a field the
        // type's list names is a field the server may write, `deletedAt` among them.
        // The real server applies the same list and nothing else — a merge patch
        // that writes `deletedAt` is accepted, and the row's `deleted_at` column is
        // filled from the merged document. A fake that refused that write would be
        // the thing standing between a carrier and the truth: the profile's deletion
        // travels as that very field.
        val outsideTheAllowlist = patch.ops.any { it.field !in allowed }
        if (clock == null || outsideTheAllowlist) {
            return PatchResult(
                patchId = patch.patchId,
                ok = false,
                error = SyncProtocol.FIELD_NOT_WRITABLE,
                newVersion = rows[key]?.serverVersion,
            )
        }
        val existing = rows[key]
        val row = existing ?: ServerRow(patch.entityType)
        var applied = 0
        patch.ops.forEach { op ->
            if (row.write(op, clock)) applied += 1
        }
        if (applied == 0) {
            // Nothing this patch carried beat what the row already held — or it
            // carried nothing at all. The server took the patch, understood it,
            // and kept what it had — which is what `lost` says, and it is why the
            // answer is still ok. A row that does not exist has no version to
            // report, so a no-op against one answers null rather than a zero.
            return PatchResult(
                patchId = patch.patchId,
                ok = true,
                lost = true,
                newVersion = existing?.serverVersion,
            )
        }
        row.serverVersion += 1
        rows[key] = row
        recordEvent(account, profileId, patch, row.snapshot(), SyncEventType.UPDATED, clock)
        return PatchResult(
            patchId = patch.patchId,
            ok = true,
            newVersion = row.serverVersion,
        )
    }

    /**
     * Writes the deletion into the row and puts it on the feed.
     *
     * A deletion is not a flag on the feed: it is the server's own tombstone
     * field, `deletedAt`, written into the document with the patch's clock. That
     * is what makes it survive a later edit — the edit changes its own field, the
     * document still carries `deletedAt`, and the row stays deleted. It also
     * makes a deletion subject to the same per-field comparison as any other
     * write: a deletion whose clock is older than the stored one loses.
     *
     * The tombstone is written whichever type it is. A delete is not a patch
     * operation, so the field allowlist does not govern it; the tombstone is the
     * server's own record that the row is gone.
     *
     * The row is created when the server has none. The deleting device holds a
     * copy of it, so other devices of the account hold one too, and a deletion
     * that produced no event would leave those copies alive while settling the
     * sender's outbox row — nothing would ever retry it.
     *
     * The clock is the patch's own. A delete that carries none is ordered by its
     * timestamp under the server's legacy node, and the tombstone records that
     * same timestamp — never a zero, because `deletedAt: 0` is a value no real
     * push produces and later snapshots would carry it as if it were one. A
     * delete that carries neither a clock nor a timestamp cannot be ordered at
     * all and is refused rather than given an invented place in the merge.
     */
    private fun deleteRow(
        profileId: String,
        patch: DeltaPatch,
        account: String,
    ): PatchResult {
        val key = RowKey(account, profileId, patch.entityType, patch.entityId)
        val clock = patch.hlc ?: patch.timestampMs?.let { Hlc.of(it, 0, LEGACY_NODE) }
        if (clock == null) {
            return PatchResult(
                patchId = patch.patchId,
                ok = false,
                error = SyncProtocol.FIELD_NOT_WRITABLE,
                newVersion = rows[key]?.serverVersion,
            )
        }
        val existing = rows[key]
        val row = existing ?: ServerRow(patch.entityType)
        val tombstone =
            FieldChange(
                field = DELETED_AT,
                op = FieldOp.SET,
                value = JsonPrimitive(patch.timestampMs ?: clock.physical),
            )
        if (!row.write(tombstone, clock)) {
            // The stored deletion is newer than this one; nothing changed.
            return PatchResult(
                patchId = patch.patchId,
                ok = true,
                lost = true,
                newVersion = existing?.serverVersion,
            )
        }
        row.serverVersion += 1
        rows[key] = row
        recordEvent(account, profileId, patch, row.snapshot(), SyncEventType.DELETED, clock)
        return PatchResult(
            patchId = patch.patchId,
            ok = true,
            newVersion = row.serverVersion,
        )
    }

    /**
     * Appends one event to the owner's feed.
     *
     * The event carries the merged document, not the operations: the receiving
     * device applies the row as it stands on the server, which is what makes
     * two devices converge rather than replay each other's diffs.
     *
     * The type is `updated` for a merge, because the client never sends one and
     * the server defaults it. A device that creates a row sees the same event
     * as a device that edits it, and applies it the same way.
     */
    private fun recordEvent(
        account: String,
        profileId: String,
        patch: DeltaPatch,
        data: JsonObject,
        eventType: SyncEventType,
        clock: Hlc?,
    ) {
        lsn += 1
        val feed = events.getOrPut(account) { mutableListOf() }
        feed +=
            SyncEvent(
                serverLsn = lsn,
                entityId = patch.entityId,
                entityType = patch.entityType,
                eventType = eventType,
                data = data,
                createdAt = this.clock.now().toEpochMilliseconds(),
                hlc = clock,
                // An event carries the version the SERVER speaks, not the one
                // the patch claimed: a patch that says nothing about its
                // version is a legacy patch, and the server answers it with
                // its own version - which is what the real server writes.
                protocolVersion = patch.protocolVersion ?: SyncContract.CURRENT_PROTOCOL_VERSION,
                profileId = profileId,
            )
        prune(account, feed)
    }

    /**
     * Keeps the feed from growing without a bound, without forgetting a row.
     *
     * The bound exists because a fixture driven in a loop would otherwise keep
     * every snapshot it ever emitted. What it must not do is drop the only word
     * on a row: a puller whose cursor is below the floor never asks again for
     * what it missed, [pull] answers it with what is retained, and [SyncEvent]
     * has no field in which to say "something is missing" — so an event dropped
     * while it was the newest event for its row would leave that puller
     * converged on a row that is not there, silently.
     *
     * So an event goes only when a later event for the same row is still on the
     * feed. That later event carries the whole row ([ServerRow.snapshot]), not a
     * diff, so every puller that misses the dropped event receives its successor
     * and applies the row as it stands — which is what makes the retained feed
     * sufficient rather than merely truncated. The newest event for a row is
     * never dropped, so the feed can outgrow the bound only by holding one event
     * per row, which is the same order of memory [rows] already uses.
     *
     * Pruning removes entries without adding or reordering any, so the feed
     * stays ordered by `serverLsn` — the order [pull] relies on.
     */
    private fun prune(
        account: String,
        feed: MutableList<SyncEvent>,
    ) {
        if (feed.size <= TARGET_RETAINED_EVENTS) return
        // The feed is ascending by lsn, so the last write per row wins.
        val newest = mutableMapOf<RowKey, Long>()
        feed.forEach { event -> newest[rowKeyOf(account, event)] = event.serverLsn }
        var index = 0
        while (feed.size > TARGET_RETAINED_EVENTS && index < feed.size) {
            val event = feed[index]
            if (newest[rowKeyOf(account, event)] == event.serverLsn) index += 1 else feed.removeAt(index)
        }
    }

    private fun rowKeyOf(
        account: String,
        event: SyncEvent,
    ): RowKey = RowKey(account, event.profileId, event.entityType, event.entityId)

    /**
     * The row one entity is stored as.
     *
     * The document is the merged state; the field versions are the clock of
     * every field in it, and they are what the next patch is compared against.
     */
    private class ServerRow(private val entityType: DocType) {
        val doc = mutableMapOf<String, JsonElement>()
        val fieldVersions = mutableMapOf<String, Hlc>()
        var serverVersion: Long = 0L

        /**
         * Writes one operation, when its clock beats the stored clock for that
         * field **and** the operation changes the document.
         *
         * A field with no stored clock is written by any patch: there is nothing
         * to beat. A field whose stored clock is newer keeps both its value and
         * its clock, and the patch's answer says the field was lost.
         *
         * ## A clock that wins and changes nothing is not a write
         *
         * The clock moves only when the document moved. An operation that leaves
         * the document exactly as it was — a `remove` of an element the list does
         * not hold, an `unset` of a field that was never set, an `append` to a
         * field the row holds as something other than a list — reports `false`,
         * so it is not counted as applied: the patch changes nothing, the row's
         * version does not move, and no event is emitted. Stamping the field's
         * clock there would claim the field was written at a time nothing was
         * written to it, and would give a patch that changed nothing a version of
         * its own — the one thing the row's version must not do.
         */
        fun write(
            op: FieldChange,
            clock: Hlc,
        ): Boolean {
            val stored = fieldVersions[op.field]
            if (stored != null && clock <= stored) return false
            if (!apply(op)) return false
            fieldVersions[op.field] = clock
            return true
        }

        /**
         * Applies the operation's kind to the document, and says whether the
         * document changed.
         *
         * `set` states the value, `unset` removes the key, `append` extends the
         * list already there and `remove` drops the named element — or empties
         * the list when it names none.
         *
         * Clearing is `doc.remove`, for both spellings of it: an `unset`, and a
         * `set` whose value is null. The two are one claim about the row — "this
         * field holds nothing" — and this fixture stores them as one state so a
         * device cannot clear a field and have a peer read it as a value.
         *
         * Nothing here invents a value the patch did not state. An `append` with
         * no value, and an `append` to a field held as a non-list, are no-ops
         * rather than "the field becomes a list": replacing a scalar with a list
         * the patch never named is a loss dressed up as a change.
         */
        private fun apply(op: FieldChange): Boolean =
            when (op.op) {
                FieldOp.SET -> {
                    val next = op.value
                    if (next == null || next is JsonNull) {
                        // A `set` of a null value is not a value: it is the same
                        // claim `unset` makes — the field holds nothing — and it is
                        // treated as one here so the two spellings of "cleared"
                        // cannot disagree. JSON Merge Patch (RFC 7386) reads a null
                        // member the same way, by removing it, and [snapshot] renders
                        // an absent field as `JsonNull` anyway, so storing one would
                        // be a state the feed cannot distinguish from absent while
                        // the document here could.
                        //
                        // Counting it as a change is what this used to do, and it was
                        // wrong twice over: `doc[field]` is `null` for a field that
                        // was never written while `next` is `JsonNull`, so the two
                        // compared unequal, and a clear with nothing to clear moved
                        // the row's version and put an event on the feed carrying a
                        // document identical to the one already there.
                        doc.remove(op.field) != null
                    } else if (doc[op.field] == next) {
                        false
                    } else {
                        doc[op.field] = next
                        true
                    }
                }

                FieldOp.UNSET -> {
                    doc.remove(op.field) != null
                }

                FieldOp.APPEND -> {
                    append(op)
                }

                FieldOp.REMOVE -> {
                    remove(op)
                }
            }

        /** `append` extends the list already there; it never turns a scalar into one. */
        private fun append(op: FieldChange): Boolean {
            val value = op.value ?: return false
            val current = doc[op.field]
            val list =
                when (current) {
                    null -> emptyList()

                    is JsonArray -> current.toList()

                    // Every other element is a scalar or an object, and neither is a
                    // list: `append` extends the list already there and never turns a
                    // scalar into one.
                    is JsonPrimitive, is JsonObject -> return false
                }
            doc[op.field] = JsonArray(list + value)
            return true
        }

        /** `remove` drops the named element, or empties the list when it names none. */
        private fun remove(op: FieldChange): Boolean {
            val current = doc[op.field] as? JsonArray ?: return false
            val value = op.value
            val kept = if (value == null) emptyList() else current.filterNot { it == value }
            if (kept.size == current.size) return false
            doc[op.field] = JsonArray(kept)
            return true
        }

        /**
         * The row as it stands, as a document the feed can carry.
         *
         * Every field the type has is in the document — null where no patch ever
         * set it — because the receiving device applies the event as a whole
         * row. A sparse document would read as "the server says nothing about
         * the other fields", which is not what a server row means.
         *
         * The document's own keys are included too. The type's field list does
         * not mention `deletedAt` for every type, and a tombstone must not be
         * dropped from the event that carries it.
         */
        fun snapshot(): JsonObject {
            val fields = (SyncContract.serverFieldsFor(entityType) + doc.keys).toSet()
            return JsonObject(fields.associateWith { field -> doc[field] ?: JsonNull })
        }

        fun storedDocument(): Map<String, JsonElement> = doc.toMap()
    }

    /** The device id a device row was registered under and its clocks. */
    private data class StoredDevice(val registration: DeviceRegistration, val lastSeenAt: Long, val createdAt: Long)

    /** The identity of a row: the owner, the profile, the type and the entity. */
    private data class RowKey(
        val account: String,
        val profileId: String,
        val entityType: DocType,
        val entityId: String,
    )

    /**
     * The identity of an answer: the row's own dimensions plus the patch id.
     *
     * It is [RowKey] plus the patch id because an idempotency answer is an
     * answer about a row. Keyed by account alone, the same patch id replayed in
     * another profile of the same account would be answered from the cache and
     * never applied to the row that profile names.
     */
    private data class PatchKey(
        val account: String,
        val profileId: String,
        val entityType: DocType,
        val entityId: String,
        val patchId: String,
    )

    private companion object {
        /** The document field the server expresses a deletion as. */
        const val DELETED_AT = "deletedAt"

        /**
         * How many events one account's feed holds before [prune] starts
         * dropping the ones a later event has restated.
         *
         * The real server keeps every event (`sync_events` has no pruning), so
         * this bound is the fixture's own, and it is chosen so that a fixture
         * driven in a loop stays bounded without ever dropping the only event
         * that carries a row: see [prune] for why that is the property that
         * matters and what a puller below the floor is owed.
         */
        const val TARGET_RETAINED_EVENTS = 4096

        /** How many idempotency answers are remembered before the oldest go. */
        const val MAX_RETAINED_ANSWERS = 4096

        /** Milliseconds in a day, for the shared device registry freshness window. */
        const val MILLIS_PER_DAY = 86_400_000L

        /**
         * The node id the server's legacy path orders a clockless patch under.
         *
         * A patch that carries no clock is not ordered by a node, so the server
         * uses this one name for all of them — which is why two clockless
         * deletions that carry the same timestamp compare equal, and the second
         * loses.
         */
        const val LEGACY_NODE = "legacy"
    }
}

/**
 * A pause a pull waits at, and the release that ends it.
 *
 * One pull at a time is what the gate is for: [awaitPull] returns when a pull
 * is inside the gate, and [release] lets it — and every pull after it —
 * through. The pause is armed by [SharedSyncServer.pausePulls] and is not
 * one-shot: a released gate stays open, so the pull that follows the one the
 * test was waiting for is not paused again by accident.
 */
class PullPause internal constructor() {
    private val paused = CompletableDeferred<Unit>()
    private val released = CompletableDeferred<Unit>()

    /** Suspends until a pull is waiting at the gate. */
    suspend fun awaitPull() {
        paused.await()
    }

    /** Lets the waiting pull — and every pull after it — continue. */
    fun release() {
        released.complete(Unit)
    }

    /** What a pull does when it reaches the gate. */
    internal suspend fun enter() {
        paused.complete(Unit)
        released.await()
    }
}

/**
 * One client transport, authenticated as an account.
 *
 * The account is a property of the transport and not of a call, the way the
 * real transport's account is a property of the session it was built from.
 * It is mutable because a device that signs in as another account moves its
 * transport with it: a transport that stayed on the old account would answer
 * with the old account's events, and the client filters events by profile but
 * not by owner — so the two have to agree.
 */
class SharedSyncClient(private val server: SharedSyncServer, authenticatedAs: String) :
    SyncApiClient,
    SyncDeviceApi {
    /** The account this transport is authenticated as. */
    var authenticatedAs: String = authenticatedAs

    override var onBeforeResponseLoop: (MutableList<SyncOutboxEntity>, BatchPushResponse) -> Unit = { _, _ -> }

    override suspend fun batchPush(request: BatchPushRequest): BatchPushResponse = server.push(request, authenticatedAs)

    override suspend fun getEventsSince(
        sinceLsn: Long,
        limit: Int,
    ): List<SyncEvent> = server.pull(sinceLsn, limit, authenticatedAs)

    override suspend fun getEventsSincePage(
        sinceLsn: Long,
        limit: Int,
        capabilities: Set<DocType>,
    ): SyncEventsPage =
        server.pullPage(
            sinceLsn = sinceLsn,
            limit = limit,
            account = authenticatedAs,
            capabilities = SyncContract.wireCapabilityKeys(capabilities).toSet(),
            recordLegacy = false,
        )

    override suspend fun getProfileSnapshot(): ProfileSnapshot = server.profileSnapshot(authenticatedAs)

    override suspend fun registerDevice(registration: DeviceRegistration) {
        server.registerDevice(registration, authenticatedAs)
    }

    override suspend fun listDevices(): DeviceRegistrySnapshot = server.listDevices(authenticatedAs)

    override suspend fun deleteDevice(deviceId: String): Boolean = server.deleteDevice(deviceId, authenticatedAs)

    override suspend fun testConnection(): Result<Unit> = server.testConnection()

    override suspend fun getRemoteConfig(): kotlinx.serialization.json.JsonObject? = null
}
