package com.singularity.todo.core.sync

import com.singularity.todo.core.ids.IdGenerator
import com.singularity.todo.core.serialization.StableJson
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

/**
 * Turns a local entity into a [DeltaPatch] carrying only the fields that changed.
 *
 * The previous version sent a full snapshot plus a row checksum, and the checksum
 * existed only so the server could reject a patch whose base no longer matched —
 * a whole-row conflict, resolved by whoever arrived last. That is a coarser
 * contract than the product wants: two people editing different fields of the same
 * task cannot both win, and REQ-OS-003 says they must.
 *
 * A diff needs a base, and the base is [SyncShadowEntity]. See it for why the
 * shadow has two columns.
 */
internal class SyncPatchBuilder(
    private val shadowDao: SyncShadowDao,
    private val hlcFactory: HlcFactory,
    private val idGenerator: IdGenerator,
) {
    private val json = StableJson

    /**
     * Builds the patch for [entity] and marks [scope] as having it in flight.
     *
     * The in-flight marker is written here rather than after the push, because the
     * push response promotes exactly this state to confirmed — guarded by the patch
     * id beside it, so a stale response cannot promote another patch's state. It is
     * cleared on success (promoted to confirmed) or on abandonment (released).
     *
     * The diff base is the CONFIRMED state, not this one: see the comment on `base`.
     */
    suspend fun build(
        entity: SyncableEntity,
        scope: SyncScope,
        nowMillis: Long,
    ): DeltaPatch {
        // The clock factory loads its node id and its stored clock in the
        // background; the first patch of a freshly started instance can be built
        // before those loads are done. Waiting for them here is what keeps a
        // startup race from failing a push with a clock that was not ready yet.
        hlcFactory.awaitReady()
        val shadow = shadowDao.get(scope.ownerId, scope.profileId, entity.docType.key, entity.syncId)
        val built = buildPatch(entity, scope, nowMillis, shadow, hlcFactory.tick())
        shadowDao.upsert(built.shadow)
        return built.patch
    }

    /**
     * Builds the patches of **many** entities, chunk by chunk, and hands each chunk
     * to [onChunk].
     *
     * The batched form of [build], and the reason a profile wipe of ten thousand rows
     * is seconds rather than minutes: the single path costs one shadow read, one
     * shadow write, one clock write and one outbox write **per entity** — and the
     * clock write is a DataStore file write, which is what turned a wipe into minutes
     * of waiting.
     *
     * The patches are the patches [build] would have produced: the same diff against
     * the same confirmed state, the same fields dropped for the server, one distinct
     * clock each.
     *
     * ## Why a chunk at a time
     *
     * A patch carries the entity's whole JSON state, and the shadow carries it a
     * second time; the outbox row carries it a third. Holding all of them at once is
     * what a wipe of fifty thousand rows cannot afford: the phone's heap is a couple
     * of hundred megabytes, and three copies of every row's JSON do not fit in it.
     * So the batch works in pieces of [SQL_BIND_CHUNK] entities — the same piece size
     * the `IN (…)` lists use — and each piece is built, written and released before
     * the next one starts.
     *
     * ## The clock
     *
     * The clocks are minted up front, in one batch, and the batch writes the clock to
     * disk once — **before** any patch is queued. A crash therefore leaves the clock
     * ahead of the queue rather than behind it: a clock that skipped ahead loses
     * nothing, and a clock that lagged behind could mint a patch older than one the
     * server already holds.
     */
    suspend fun forEachChunk(
        entities: List<SyncableEntity>,
        scope: SyncScope,
        nowMillis: Long,
        onChunk: suspend (chunk: List<SyncableEntity>, patches: List<DeltaPatch>) -> Unit,
    ) {
        if (entities.isEmpty()) return

        // The same readiness wait as in [build]: the clocks are minted up front,
        // so the wait belongs before the batch, not inside it.
        hlcFactory.awaitReady()
        val clocks = hlcFactory.batched { entities.map { hlcFactory.tick() } }

        var next = 0
        entities.chunked(SQL_BIND_CHUNK).forEach { chunk ->
            val shadows =
                shadowDao
                    .getAll(
                        scope.ownerId,
                        scope.profileId,
                        chunk.map { it.syncId }.distinct(),
                    ).associateBy { it.entityType to it.entityId }

            val built =
                chunk.map { entity ->
                    buildPatch(
                        entity = entity,
                        scope = scope,
                        nowMillis = nowMillis,
                        shadow = shadows[entity.docType.key to entity.syncId],
                        hlc = clocks[next++],
                    )
                }
            shadowDao.upsertAll(built.map { it.shadow })
            onChunk(chunk, built.map { it.patch })
        }
    }

    /**
     * The patch and the shadow row it leaves behind — no reads, no writes.
     *
     * Split out of [build] so the batched path can read the shadows once for the
     * whole chunk and still diff every entity against its own confirmed state.
     *
     * [hlc] is the clock the patch carries. The single-entity path mints it here;
     * the batched path mints the whole batch's clocks up front, so that the clock
     * file is written once and before any patch is queued.
     */
    private fun buildPatch(
        entity: SyncableEntity,
        scope: SyncScope,
        nowMillis: Long,
        shadow: SyncShadowEntity?,
        hlc: Hlc,
    ): BuiltPatch {
        val state = entity.toJson()
        val encoded = json.encodeToString(JsonObject.serializer(), state)
        val typeKey = entity.docType.key

        // Diff against what the server actually holds (confirmed), never the
        // in-flight state: the in-flight patch has not landed yet, so a base built
        // on it drops the fields the first patch carried. A new entity has no
        // confirmed state, so the base is empty and the patch carries every field.
        val base = decode(shadow?.confirmedJson ?: EMPTY_STATE)
        // The model goes on the wire whole, so the diff of a fresh entity names
        // every field of it — including the four the server owns: the row's `id`,
        // its `userId`, the `hlc` the patch carries beside its operations, and the
        // `serverVersion` the server counts itself.
        //
        // A patch that names one of them is refused **in full**: the server applies
        // the allowlist to the patch before it writes a single field, so one
        // server-owned field means the whole patch is rejected with
        // `field_not_writable` and nothing lands. The fields are dropped here,
        // where the patch is built: the client is the side that knows which fields
        // the server owns.
        //
        // ## Why the operations are restricted to the fields this client knows
        //
        // The base is the server's row, and the server's row can carry a field this
        // client has never heard of: a newer client wrote it, and this build's model
        // has nowhere to put it. The diff is symmetric — a field that is in the base
        // and not in the local state reads as "removed" — so without a restriction
        // this client would answer for a field it cannot even name, with an UNSET.
        //
        // The server would take that UNSET: its allowlist is the newest client's
        // contract, so the field *is* writable there, and the value is deleted. The
        // old client never intended to touch it — it simply cannot represent it —
        // and the user loses a field of their own document because another device ran
        // a newer build (#3758).
        //
        // So a client writes the fields it knows and is permitted to write, and
        // nothing else. A field the contract does not name is not unset, and a known
        // field the user cleared still is (a null value says so outright). Absence
        // is not a deletion; only an explicit removal of a known field is.
        val writable = SyncContract.SERVER_FIELDS[entity.docType]
        val ops =
            diff(base, state).filter { op ->
                if (writable == null) {
                    // A document type the contract does not name: there is nothing to
                    // restrict against, so only the server-owned fields are dropped —
                    // and the contract's own test says every syncable type is named.
                    op.field !in SyncContract.SERVER_OWNED
                } else {
                    op.field in writable
                }
            }

        val patch =
            DeltaPatch(
                patchId = idGenerator.next(),
                entityId = entity.syncId,
                entityType = entity.docType,
                // From the shadow, not from the entity. The entity's own copy is written
                // by the local repositories, which have no idea what the server said, so it
                // stayed 0 forever and every patch claimed the server had never seen the
                // row. The shadow is where the engine records what the server confirmed.
                baseVersion = shadow?.serverVersion ?: 0,
                isDelete = false,
                ops = ops,
                // The clock the server orders by. Taken from the factory rather than from the
                // wall clock, so two patches authored in the same millisecond still
                // have a total order — and so a patch authored on a device whose clock is
                // minutes behind wins against a field the ahead device never touched,
                // while losing against one it touched later. That is the hybrid part.
                hlc = hlc,
                timestampMs = nowMillis,
                // The scope the row lives in, said by the patch. The server reads the
                // scope from the patch, so a row of another scope — an account-scoped
                // profile document — is applied where it belongs rather than under
                // the scope of the request that carried it.
                profileId = scope.profileId,
            )

        val shadowRow =
            SyncShadowEntity(
                ownerId = scope.ownerId,
                profileId = scope.profileId,
                entityType = typeKey,
                entityId = entity.syncId,
                // NOT the local state. An entity with no shadow has never been
                // uploaded, so the server holds nothing; seeding `confirmed_json`
                // with the local state would claim the opposite, and the next edit
                // would then be diffed against a state the server does not have and
                // would send only the changed field — silently uploading a task with
                // no title.
                confirmedJson = shadow?.confirmedJson ?: EMPTY_STATE,
                inFlightJson = encoded,
                inFlightPatchId = patch.patchId,
                // Carried, not reset. This is a whole-row replace, so a new row built
                // here would default the version to 0 and the *next* patch would claim
                // the server had never seen the row — reintroducing, one step later,
                // exactly the defect the column exists to fix.
                serverVersion = shadow?.serverVersion ?: 0,
            )
        return BuiltPatch(patch = patch, shadow = shadowRow)
    }

    private fun decode(encoded: String): JsonObject = json.decodeFromString(JsonObject.serializer(), encoded)

    /**
     * Field-level difference between the base the server will have and the local state.
     *
     * The diff is symmetric — a field that disappeared is an `unset`, not an
     * omission. Sending only the changed fields and leaving removals implicit would
     * make a cleared field indistinguishable from one the client never knew about.
     */
    internal fun diff(
        base: JsonObject,
        next: JsonObject,
    ): List<FieldChange> {
        val ops = mutableListOf<FieldChange>()

        for ((field, value) in next) {
            if (base[field] != value) {
                ops += change(field, value)
            }
        }
        for (field in base.keys) {
            if (field !in next) {
                ops += FieldChange(field = field, op = FieldOp.UNSET, value = null)
            }
        }
        return ops.sortedBy { it.field }
    }

    /**
     * Builds the operation for one changed field.
     *
     * A null value is [FieldOp.UNSET] and carries no value at all, rather than a
     * `JsonNull`: "unset this field" and "set this field to null" are different
     * instructions, and a server that reads the value cannot tell them apart if the
     * unset also ships one.
     *
     * Arrays are replaced wholesale. Append and remove exist in the protocol for list
     * merging, but no entity here has a list whose order-independent merge is
     * correct, so choosing them would be an invented semantic rather than an
     * implemented one. The field's own clock decides the winner.
     */
    private fun change(
        field: String,
        value: JsonElement,
    ): FieldChange =
        if (value is JsonNull) {
            FieldChange(field = field, op = FieldOp.UNSET, value = null)
        } else {
            FieldChange(field = field, op = FieldOp.SET, value = value)
        }

    /** A patch and the shadow row that goes with it. */
    private data class BuiltPatch(val patch: DeltaPatch, val shadow: SyncShadowEntity)

    private companion object {
        /** "The server has nothing": the base for an entity that has never synced. */
        const val EMPTY_STATE = "{}"
    }
}
