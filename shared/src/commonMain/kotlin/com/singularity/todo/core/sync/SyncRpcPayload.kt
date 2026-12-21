package com.singularity.todo.core.sync

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject

/*
 * The payloads the sync RPCs take, and the answers they give.
 *
 * ## Why these live in one file
 *
 * The sync protocol now has two transports: the JSON one the app has always
 * spoken, and the Protobuf one the binary ingress speaks. Two transports that
 * each build their own request would be two implementations of the same
 * request — and the difference between them would show up as a document that
 * merges differently on one transport than on the other, which is exactly the
 * defect the second transport exists to avoid.
 *
 * So the payload is built ONCE, here, and both transports call it:
 *
 *   * the JSON client sends it to PostgREST as it is;
 *   * the Protobuf ingress decodes the Protobuf request into the same
 *     [BatchPushRequest] and sends it as it is.
 *
 * The server therefore receives byte-identical arguments from both, and the
 * merge, the idempotency cache and the validation are the server's - once.
 *
 * ## What is here and what is not
 *
 * The PARAMETERS of the RPCs and the reading of their answers. The failure
 * vocabulary is not here: a transport failure is an [com.singularity.todo.core.error.AppError]
 * and each transport decides what its own failures mean, because they are
 * different transports with different failure modes.
 */

/**
 * The arguments of `sync_batch_apply`.
 *
 * The patch list is built here rather than at the call site because it is the
 * one thing that must be identical on both transports: the server reads
 * `p_patches` and merges what it finds, and a patch that arrives in a
 * different shape is a patch that merges differently.
 */
fun BatchPushRequest.toRpcPayload(): JsonObject =
    buildJsonObject {
        put("p_patches", toWirePatches())
    }

/**
 * The patch list of a batch, in the shape the server's function reads.
 *
 * ## What is dropped, and why it is dropped on purpose
 *
 * An operation that clears a field carries no value: `unset` names a field
 * and says the field goes away, and sending an explicit `null` instead would
 * state that the field's *value* is null, which is a different claim about the
 * row and one the merge would take literally. The same holds for `remove`,
 * which names a value that is no longer in the list.
 *
 * So the value is written for the operations that carry one (`set` and
 * `append`) and not for the ones that do not. This is the JSON transport's
 * rule, and the Protobuf transport follows it: the two agree on what the
 * server is told, which is the whole point of sharing this builder.
 *
 * ## The clock is required
 *
 * A patch without a clock is refused rather than sent. Omitting the key is
 * not neutral: the server reads an absent `hlc` as an older client sending a
 * full snapshot, expands the also-absent document into zero operations, and
 * rejects the patch as `field_not_writable`. The local cause of that would be
 * a builder that forgot a clock, so the builder says so.
 */
fun BatchPushRequest.toWirePatches(): JsonArray =
    buildJsonArray {
        patches.forEach { patch ->
            val clock =
                patch.hlc
                    ?: throw com.singularity.todo.core.error.AppError.Validation(
                        "Patch ${patch.patchId} carries no logical clock and cannot be merged.",
                        code = "sync.patch_without_clock",
                    )
            add(
                buildJsonObject {
                    put("patchId", JsonPrimitive(patch.patchId))
                    put("entityId", JsonPrimitive(patch.entityId))
                    put("entityType", JsonPrimitive(patch.entityType.key))
                    put("profileId", JsonPrimitive(patch.profileId ?: profileId))
                    // The version is written only when the patch states one. A
                    // patch that says nothing about its version is a LEGACY
                    // patch, and the server reads an absent key as such - the
                    // oldest version it still accepts. Writing the current
                    // version into it instead would turn a legacy patch into a
                    // patch that claims to speak the current protocol, and the
                    // two are not the same request.
                    patch.protocolVersion?.let { version ->
                        put("protocolVersion", JsonPrimitive(version))
                    }
                    put("isDelete", JsonPrimitive(patch.isDelete))
                    put("ops", patch.toWireOps())
                    put("hlc", clock.toWire())
                },
            )
        }
    }

/**
 * The operations of one patch, in the shape the server's function reads.
 */
fun DeltaPatch.toWireOps(): JsonArray =
    buildJsonArray {
        ops.forEach { op ->
            add(
                buildJsonObject {
                    put("field", JsonPrimitive(op.field))
                    put("op", JsonPrimitive(op.op.wireName))
                    if (op.op.carriesValue) put("value", op.value ?: JsonPrimitive(null))
                },
            )
        }
    }

/**
 * The answer of `sync_batch_apply`, as one of two things.
 *
 * A refused batch is not an empty answer: nothing in it was applied, and the
 * queued work is still queued. The two are told apart here, so that each
 * transport can say what it means: the JSON client throws the refusal as an
 * [com.singularity.todo.core.error.AppError], and the Protobuf ingress carries it
 * in the answer so that the client can throw the very same error.
 */
fun readBatchPushOutcome(body: JsonObject): BatchPushOutcome =
    body.rejectedBatchOrNull()?.let { BatchPushOutcome.Rejected(it) }
        ?: BatchPushOutcome.Applied(
            body
                .requiredArray("results", "the batch push response")
                .map { it.jsonObject.toPatchResult() },
        )

/**
 * The arguments of `sync_events_since`, without a capability list.
 *
 * The legacy shape: no `p_capabilities`, so the server treats the caller as
 * a client that predates the capability negotiation and answers in the old
 * array shape, filtered to the document types such a client knows.
 */
fun legacyEventsSincePayload(
    sinceLsn: Long,
    limit: Int,
): JsonObject =
    buildJsonObject {
        put("p_since_lsn", JsonPrimitive(sinceLsn))
        put("p_limit", JsonPrimitive(limit))
    }

/**
 * The arguments of `sync_events_since`, with a capability list.
 *
 * The capabilities-aware shape: the server filters the feed by the types the
 * caller understands and answers with a page that carries a cursor, so that an
 * event the caller cannot decode does not pin the cursor forever.
 */
fun eventsSincePayload(
    sinceLsn: Long,
    limit: Int,
    capabilities: Set<DocType>,
): JsonObject =
    buildJsonObject {
        put("p_since_lsn", JsonPrimitive(sinceLsn))
        put("p_limit", JsonPrimitive(limit))
        put(
            "p_capabilities",
            buildJsonArray {
                SyncContract.wireCapabilityKeys(capabilities).forEach { key ->
                    add(JsonPrimitive(key))
                }
            },
        )
    }

/**
 * The arguments of `sync_profile_snapshot`.
 *
 * The function takes no parameters — the snapshot is account-scoped — so the
 * payload is empty. It is written out rather than inlined so that the two
 * transports send the same thing, and so that the day the function grows a
 * parameter, there is one place to change.
 */
fun profileSnapshotPayload(): JsonObject = JsonObject(emptyMap())

/**
 * The answer of `sync_profile_snapshot`: the account's profile documents.
 */
fun readProfileSnapshot(body: JsonObject): ProfileSnapshot {
    val documents =
        body
            .requiredArray("profiles", "the profile snapshot")
            .map { it.asObjectOrMalformed("the profile snapshot contains a non-object document") }
    // A server that does not state a boundary states none: nothing is superseded,
    // and the feed's events apply exactly as they did before the boundary existed.
    val boundaryLsn = body.optionalLong("boundaryLsn") ?: 0L
    return ProfileSnapshot(documents = documents, boundaryLsn = boundaryLsn)
}

/**
 * A page of the event feed, in the shape the server's function returns.
 *
 * Two shapes are read, because the server has two: the legacy array (a client
 * that sent no capabilities) and the page with a cursor (a client that did).
 * The cursor is clamped to the position the page started at, so that a server
 * answering with a cursor behind the one the caller asked from cannot move the
 * caller's cursor backwards.
 */
fun readEventsPage(
    body: String,
    sinceLsn: Long,
    limit: Int,
): SyncEventsPage {
    val parsed = body.readJson("the event page")
    if (parsed is kotlinx.serialization.json.JsonArray) {
        val events = parsed.map { it.jsonObject.toSyncEvent() }
        return SyncEventsPage(
            events = events,
            nextLsn = events.maxOfOrNull { it.serverLsn } ?: sinceLsn,
            hasMore = events.size >= limit,
        )
    }
    val page = parsed.asObjectOrMalformed("the event page was not an object or a list")
    val events = mutableListOf<SyncEvent>()
    val violations = mutableListOf<SyncProtocolViolation>()
    page.requiredArray("events", "the event page").forEach { element ->
        val eventObject = element.asObjectOrMalformed("the event page contains a non-object event")
        when (val event = eventObject.toSyncEventOrViolation()) {
            is ParsedEvent.Known -> events += event.event
            is ParsedEvent.Violation -> violations += event.violation
        }
    }
    val nextLsn = page.requiredLong("nextLsn", "the event page")
    val hasMore = page.requiredBoolean("hasMore", "the event page")
    return SyncEventsPage(
        events = events,
        nextLsn = maxOf(sinceLsn, nextLsn),
        hasMore = hasMore,
        protocolViolations = violations,
    )
}
