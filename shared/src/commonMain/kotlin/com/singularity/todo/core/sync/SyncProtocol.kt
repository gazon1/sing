package com.singularity.todo.core.sync

import com.singularity.todo.core.error.AppError
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Batch push request — sent to the `sync_batch_apply` RPC.
 *
 * [profileId] names which of the account's profiles this cycle is for, and the
 * server requires it on every patch. It is a routing dimension *within* the
 * authenticated account, not an authorisation input: the owner comes from the
 * session, and no value here can widen that. It lives on the request rather than
 * on [DeltaPatch] because one push is one profile's cycle, and putting it on the
 * patch would let a patch outlive the profile that built it.
 *
 * The request carries NO protocol version of its own. The version lives on the
 * patch ([DeltaPatch.protocolVersion]), because that is where the server reads
 * it: a version on the batch would be a second source of truth, and the server
 * would ignore the one that is not the patch's.
 */
@Serializable
data class BatchPushRequest(val deviceId: String, val profileId: String, val patches: List<DeltaPatch>)

/**
 * Batch push response from server.
 */
@Serializable
data class BatchPushResponse(val results: List<PatchResult>)

/**
 * A delta patch representing a single entity change.
 *
 * Carries field operations and a logical clock, not a snapshot and a row checksum.
 * The checksum is gone: it existed so the server could reject a patch whose base had
 * moved, which resolves a whole-row conflict by arrival order. Per-field merge
 * (REQ-OS-003) needs the patch to say which fields changed, and a checksum says the
 * opposite — that the row as a whole did.
 */
@Serializable
data class DeltaPatch(
    val patchId: String,
    val entityId: String,
    val entityType: DocType,
    val baseVersion: Long,
    /**
     * The protocol version this patch speaks, or `null` when the patch says
     * nothing about it.
     *
     * A patch that says nothing is a LEGACY patch, and the server gives it the
     * oldest version it still accepts - which is not the same thing as a patch
     * that claims the current version. The value is nullable so that the three
     * states survive the trip from the wire to the server's arguments: absent,
     * a version, and a version the server will refuse.
     */
    val protocolVersion: Int? = 1,
    val isDelete: Boolean = false,
    val ops: List<FieldChange> = emptyList(),
    /** Hybrid logical clock the server orders this patch by. */
    val hlc: Hlc? = null,
    val timestampMs: Long? = null,
    /**
     * The scope the row this patch is about lives in.
     *
     * The server reads the scope from the **patch**, not from the request: the
     * request's profile id says which of the account's profiles the cycle belongs
     * to, and a patch that is about a row of another scope carries that row's
     * scope itself. That is what lets an account-scoped row — a profile document,
     * which belongs to the account and not to one of its profiles — travel in the
     * same request as the profile-scoped rows beside it.
     *
     * Null means "the request's scope": the patch does not say, and the request
     * decides. Every patch the client builds says, so null is what a patch that
     * was queued before this field existed carries.
     *
     * An empty string is the **account scope** — the scope whose profile id is
     * empty — and it is not the same as null. See ADR
     * `2026-12-16-the-profile-deletion-travels-as-a-document-at-account-scope`.
     */
    val profileId: String? = null,
)

/**
 * A single field change within a DeltaPatch.
 */
@Serializable
data class FieldChange(val field: String, val op: FieldOp, val value: JsonElement? = null)

/**
 * Field operation types.
 */
@Serializable
enum class FieldOp {
    @SerialName("set")
    SET,

    @SerialName("unset")
    UNSET,

    @SerialName("append")
    APPEND,

    @SerialName("remove")
    REMOVE,
}

/**
 * Result of a single patch operation.
 */
@Serializable
data class PatchResult(
    val patchId: String,
    val ok: Boolean,
    val cached: Boolean = false,
    val conflict: Boolean = false,
    val newVersion: Long? = null,
    val newState: JsonElement? = null,
    val serverState: JsonElement? = null,
    val error: String? = null,
    /**
     * The server kept a newer value for every field this patch carried.
     *
     * ## Why this arrives with `ok: true`
     *
     * Nothing went wrong. The server accepted the request, understood it, and applied
     * its own merge — per-field LWW, in which this patch's fields all lost to values
     * already held. `sync_batch_apply` reports it as `ok: true` plus this flag, and
     * verified against the live project on 2026-10-05: two writes to one field, the
     * second clock behind, answer `ok: true, lost: true` with `applied: 0, created: 0`.
     *
     * That combination is what made the signal invisible. `ok` alone said "landed", the
     * engine deleted the outbox row and settled the shadow as confirmed, and the
     * device promoted a state the server never took — after which the next diff was
     * computed against that fiction and the edit was never re-sent. `StableJson` sets
     * `ignoreUnknownKeys = true`, so before this field existed the answer was dropped
     * at the parse boundary without a word.
     *
     * See REQ-OS-026 and #203. Note the neighbouring [serverState] is **not** a
     * shortcut out of this: the server never populates it, which is why the resolution
     * reads the shadow's own confirmed state instead.
     */
    val lost: Boolean = false,
) {
    /**
     * Whether this result should be retried.
     *
     * ## The codes that must not be retried
     *
     * A retry re-sends the same patch to the same server, so it can only help when the
     * *server* would give a different answer next time. Three conditions satisfy that
     * and are terminal:
     *
     * - `shadow_mismatch` — the server holds a different state than the patch expected.
     *   Waiting does not make the two converge; only a fresh diff does, which is what the
     *   shadow does on the next local edit.
     * - `too_old` — the patch's clock is behind one the server already has. The same
     *   reason: a newer edit won, and re-sending the older one changes nothing.
     * - `not_found` — the row the patch targets is not there. It does not appear by
     *   waiting.
     * - `too_large` — the patch exceeds a server limit. Its size does not shrink by
     *   waiting, and the content is the user's, so retrying cannot succeed.
     *
     * ## Why an unknown code is still retried
     *
     * An unrecognised code is treated as transient, and that is a choice rather than an
     * omission. Retrying a permanent error costs a retry budget and ends in the dead
     * letter store, where a human can see it and the change is not lost. Dropping a
     * transient error instead loses the user's edit with no trace at all. So the
     * asymmetry is deliberate: the cost of being wrong is a delayed failure, not a
     * silent loss.
     *
     * What that makes necessary is that a *known* permanent code is in the set above
     * rather than merely absent from a denylist — and `SyncProtocolTest` asserts the
     * classification of every code the server can return, so a new one is added
     * deliberately instead of inheriting "retry forever".
     */
    val isRetriable: Boolean get() = !ok && error !in SyncProtocol.TERMINAL_ERRORS
}

/**
 * Sync event received from server during pull.
 */
@Serializable
data class SyncEvent(
    val serverLsn: Long,
    val entityId: String,
    val entityType: DocType,
    val eventType: SyncEventType,
    val data: JsonElement? = null,
    val createdAt: Long,
    /**
     * Hybrid Logical Clock the server received from the client that pushed this event.
     *
     * ## Why this field exists
     *
     * `HlcFactory.tock()` — the half of a Hybrid Logical Clock that merges a received
     * clock — is called in the pull loop so the local clock advances to meet remote
     * clocks. Without it, a device whose wall clock is behind never catches up: every
     * subsequent local edit loses field conflicts to the server because the local HLC
     * is still behind.
     *
     * ## What it is NOT
     *
     * This is not a server clock. The server does not compute a merged clock and echo
     * it back — it stores the clock the client sent. Per-field conflict resolution
     * (`sync_hlc_newer`) uses per-row `field_versions`, not a global clock.
     *
     * ## What to do when the received clock is far ahead
     *
     * `tock()` adopts it (the HLC spec). A large jump is the correct response to a
     * real clock difference, and the alternative (clamping) would leave the device
     * in a permanently behind state.
     *
     * @see HlcFactory.tock()
     * @see Hlc.tock()
     * @see <a href="https://github.com/gazon1/sing/issues/179">GH #179</a>
     */
    val hlc: Hlc? = null,
    /** Protocol version of this event. Events from a newer protocol hold the cursor. */
    val protocolVersion: Int = 1,
    /**
     * The local profile this event belongs to.
     *
     * Empty means the event predates the profile dimension — an older server, or an
     * older build's row — and such an event applies to whichever scope is pulling.
     * That default is what keeps an old server usable, and it is safe in one direction
     * only: an event that names a profile is never applied to a different one, so the
     * worst a stale server causes is a missing profile dimension, not another
     * profile's data.
     */
    val profileId: String = "",
) {
    /** Whether this event belongs to [scope]'s profile. */
    fun belongsTo(scope: SyncScope): Boolean = profileId.isEmpty() || profileId == scope.profileId
}

/**
 * One event the server sent with a document or event type this build cannot decode.
 *
 * The server filters events by capabilities, so a violation means a server or a
 * response is wrong. The violation carries its LSN so the readable prefix can be applied and the
 * pull can stop before the unknown event.
 */
data class SyncProtocolViolation(
    val serverLsn: Long,
    val entityTypeKey: String,
    val entityId: String,
    val reason: String,
    val code: String = "sync.unknown_entity_type",
)

/**
 * The account's current profile documents, and the position the snapshot was taken at.
 *
 * ## Why the snapshot carries an LSN
 *
 * A snapshot is the account's state *now*, and the feed is a stream of events *since the
 * client's cursor*. The two overlap: an event the feed delivers may be older than the
 * state the snapshot holds, and applying it after the snapshot would put the older
 * document back on top of the newer one — a regression the cursor would then make
 * permanent.
 *
 * The boundary is what tells the two apart. Every event at or below [boundaryLsn] was
 * committed before the snapshot was read, so the snapshot already carries it and the
 * event is superseded; every event above it was committed after, so the snapshot does
 * not carry it and the event applies.
 *
 * The server states the boundary as the LSN of the account's newest event at the moment
 * it read the snapshot. A server that does not state it answers zero, which means
 * "nothing is superseded" — the old behaviour, and the safe one to fall back to.
 */
data class ProfileSnapshot(val documents: List<JsonObject>, val boundaryLsn: Long)

/**
 * One page of the capabilities-aware feed.
 *
 * [nextLsn] is the position the cursor may advance to — it covers rows the server
 * scanned and filtered out for this client. A returned unsupported event or
 * protocol violation still stops the pull before that event. [hasMore] says whether any row (supported or not) remains after
 * [nextLsn].
 */
data class SyncEventsPage(
    val events: List<SyncEvent>,
    val nextLsn: Long,
    val hasMore: Boolean,
    val protocolViolations: List<SyncProtocolViolation> = emptyList(),
)

object SyncProtocol {
    /**
     * Current protocol version. An event with protocolVersion > CURRENT is not
     * applied by this build, and the cursor holds at it rather than dropping it
     * (see [ApplyOutcome.Unsupported]).
     */
    const val CURRENT_PROTOCOL_VERSION = SyncContract.CURRENT_PROTOCOL_VERSION

    // ── The server's error vocabulary ────────────────────────────────────────
    //
    // Kept as named constants because three places need to agree on the spelling: the
    // classifier below, the tests that pin it, and the SQL that produces it. A string
    // literal repeated in each of those is how one of them drifts.

    /** The server holds a different state than this patch expected. */
    const val SHADOW_MISMATCH = "shadow_mismatch"

    /** The patch's clock is behind one the server already has. */
    const val TOO_OLD = "too_old"

    /** The row the patch targets is not there. */
    const val NOT_FOUND = "not_found"

    /** The patch exceeds a server limit. */
    const val TOO_LARGE = "too_large"

    /** A field the server will not accept a value for. */
    const val FIELD_NOT_WRITABLE = "field_not_writable"

    /** The row exists but is not this owner's to change. */
    const val ROW_UNAVAILABLE = "row_unavailable"

    /**
     * The profile this patch belongs to has been deleted on the server.
     *
     * The server holds the tombstone, and a tombstone is final: the profile id is
     * never given back, so a patch that targets it can never be delivered. The
     * client shelves the patch in the dead letter store instead of retrying it —
     * a retry would ask the same question and get the same answer.
     */
    const val PROFILE_DELETED = "profile_deleted"

    /**
     * The server refused the whole batch because its protocol version is not one the
     * server accepts.
     *
     * A batch-level refusal and not a per-patch result: the server checks the
     * versions of the whole batch before it applies any of it, so nothing in the
     * batch was applied and a result per patch would say nothing about the patches
     * that were not applied either.
     */
    const val UNSUPPORTED_PROTOCOL_VERSION = "unsupported_protocol_version"

    /**
     * The app-level code for that refusal.
     *
     * Distinct from the server's own code, because the two answer different
     * questions: the server says *what* it refused, and this says *what the app
     * does about it*. A client that sees this one knows the request was not a
     * transient failure and that waiting will not make it succeed.
     */
    const val PROTOCOL_UNSUPPORTED = "sync.protocol_unsupported"

    /**
     * Codes a retry cannot fix.
     *
     * A retry re-sends the same patch to the same server, so it can only help when the
     * server would answer differently next time. Each of these says the answer is a
     * property of the request rather than of the moment: the state moved, the clock was
     * behind, the row is not there, the payload is too big, or the server is refusing
     * deliberately. None improves by waiting.
     *
     * An unrecognised code is **not** in here, and that is a choice. Retrying an error
     * that turns out to be permanent costs a retry budget and ends in the dead letter
     * store, where it is visible and the change is not lost. Dropping a transient one
     * loses the user's edit with no trace. So the asymmetry is deliberate, and the
     * obligation it creates is that a code which becomes permanently unfixable has to be
     * added here deliberately — which `SyncProtocolTest` pins over the whole table.
     */
    val TERMINAL_ERRORS: Set<String> =
        setOf(
            SHADOW_MISMATCH,
            TOO_OLD,
            NOT_FOUND,
            TOO_LARGE,
            FIELD_NOT_WRITABLE,
            ROW_UNAVAILABLE,
            PROFILE_DELETED,
        )
}

/**
 * The server's refusal of a whole batch.
 *
 * ## What the fields are for
 *
 * - [error] is the machine-readable reason the server gives.
 * - [protocolVersion] is the version the batch spoke, [minProtocolVersion] and
 *   [maxProtocolVersion] are the versions the server accepts.
 * - [updateRequired] says whether the caller can fix this by being a newer
 *   client. It is true for a protocol-version refusal and false for anything the
 *   server refuses for a reason the client cannot act on.
 */
data class BatchRejection(
    val error: String,
    val protocolVersion: Int? = null,
    val minProtocolVersion: Int? = null,
    val maxProtocolVersion: Int? = null,
    val updateRequired: Boolean = false,
)

/**
 * What the server did with a whole batch of patches.
 *
 * ## Why this is two arms and not a field
 *
 * A refusal carries no results, and an answer with no results is the answer
 * to an empty batch. The two are told apart by a flag on the wire, and this
 * type is what the flag becomes: the reader of a response says which of the
 * two it is, rather than each transport re-deriving it from a shape.
 *
 * The JSON client turns a refusal into an [AppError]; the Protobuf ingress
 * carries it in its answer so that the client can turn it into the very same
 * error. Both read it from here, so the two transports cannot disagree about
 * what a refusal is.
 */
sealed interface BatchPushOutcome {
    /** The batch was applied, and this is what happened to each of its patches. */
    data class Applied(val results: List<PatchResult>) : BatchPushOutcome

    /** The batch was refused whole, and none of it was applied. */
    data class Rejected(val rejection: BatchRejection) : BatchPushOutcome
}

/**
 * The failure this refusal becomes.
 *
 * ## Why it is a failure and not an empty answer
 *
 * A batch the server refused was not applied, and the client's queued work is
 * still queued. Reporting "nothing to report" would let the client believe the
 * cycle succeeded while its edits sat in the outbox — a silent loss of the
 * appearance of progress. So the refusal fails the push, and the rows stay in
 * the outbox where the next cycle finds them.
 *
 * ## Why the message names the versions
 *
 * The person reading it cannot act on "unsupported_protocol_version" alone. The
 * versions are what says whether this build is too old, and they are the one part
 * of the answer that is not a code.
 */
fun BatchRejection.toAppError(): AppError =
    when (error) {
        SyncProtocol.UNSUPPORTED_PROTOCOL_VERSION -> {
            AppError.Rejected(
                message =
                    "This build speaks sync protocol v${protocolVersion ?: SyncContract.CURRENT_PROTOCOL_VERSION}, " +
                        "and the server accepts v${minProtocolVersion ?: 0}..v${maxProtocolVersion ?: 0}. " +
                        "Update the app to sync again.",
                code = SyncProtocol.PROTOCOL_UNSUPPORTED,
            )
        }

        else -> {
            AppError.Rejected(
                message = "The server refused the batch: $error.",
                code = "sync.batch_rejected",
            )
        }
    }

/**
 * Type of sync event.
 */
@Serializable
enum class SyncEventType {
    @SerialName("created")
    CREATED,

    @SerialName("updated")
    UPDATED,

    @SerialName("deleted")
    DELETED,

    @SerialName("restored")
    RESTORED,
}

// ─── Helpers ──────────────────────────────────────────────────────────────────

/**
 * Builds a DeltaPatch that sets a single field.
 */
fun deltaPatchSet(
    patchId: String,
    entityId: String,
    entityType: DocType,
    baseVersion: Long,
    field: String,
    value: JsonElement,
): DeltaPatch =
    DeltaPatch(
        patchId = patchId,
        entityId = entityId,
        entityType = entityType,
        baseVersion = baseVersion,
        ops = listOf(FieldChange(field, FieldOp.SET, value)),
    )

/**
 * Builds a delete DeltaPatch.
 *
 * ## The clock is required, and the compiler is what says so
 *
 * A deletion is merged like any other write — the server records it as the
 * `deletedAt` field and compares it per field — so it cannot be built without a
 * clock to be ordered by. [hlc] is therefore non-nullable and carries no
 * default, on purpose: a nullable parameter with a `null` default would let
 * every existing call site keep compiling unchanged while emitting a patch the
 * server answers with [SyncProtocol.FIELD_NOT_WRITABLE]. That code is in
 * [SyncProtocol.TERMINAL_ERRORS], so the patch is not retried and the outbox row
 * carrying it is dead-lettered — a quieter loss than the one this helper used to
 * cause, not a smaller one. Requiring the argument moves the mistake to the
 * call site, where the compiler names it, instead of into the outbox, where
 * only a log line does.
 *
 * The shape it replaces: this helper used to take neither a clock nor a
 * timestamp, and every deletion built here reached the server with
 * `hlc == null, timestampMs == null`. The tombstone was stored as
 * `deletedAt: 0` and ordered under the legacy node at time zero, so the first
 * real deletion of a row lost to a clock of one, and later snapshots carried
 * `deletedAt: 0` as though a device had pushed it.
 *
 * [timestampMs] defaults to the clock's physical time, which is the value the
 * legacy path orders and records.
 */
fun deltaPatchDelete(
    patchId: String,
    entityId: String,
    entityType: DocType,
    baseVersion: Long,
    hlc: Hlc,
    timestampMs: Long? = hlc.physical,
): DeltaPatch =
    DeltaPatch(
        patchId = patchId,
        entityId = entityId,
        entityType = entityType,
        baseVersion = baseVersion,
        isDelete = true,
        hlc = hlc,
        timestampMs = timestampMs,
    )
