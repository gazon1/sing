package com.singularity.todo.core.sync.binary

import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.sync.BatchPushRequest
import com.singularity.todo.core.sync.BatchPushResponse
import com.singularity.todo.core.sync.BatchRejection
import com.singularity.todo.core.sync.DeltaPatch
import com.singularity.todo.core.sync.DocType
import com.singularity.todo.core.sync.FieldChange
import com.singularity.todo.core.sync.FieldOp
import com.singularity.todo.core.sync.Hlc
import com.singularity.todo.core.sync.ParsedEvent
import com.singularity.todo.core.sync.PatchResult
import com.singularity.todo.core.sync.ProfileSnapshot
import com.singularity.todo.core.sync.SyncContract
import com.singularity.todo.core.sync.SyncEvent
import com.singularity.todo.core.sync.SyncEventType
import com.singularity.todo.core.sync.SyncEventsPage
import com.singularity.todo.core.sync.SyncProtocolViolation
import com.singularity.todo.core.sync.docTypeOrNull
import com.singularity.todo.sync.proto.v1.toJsonOrNull
import com.singularity.todo.sync.proto.v1.toValueOrNull
import com.singularity.todo.sync.proto.v1.AppendOperation as ProtoAppendOperation
import com.singularity.todo.sync.proto.v1.BatchRejection as ProtoRejection
import com.singularity.todo.sync.proto.v1.EventEnvelope as ProtoEvent
import com.singularity.todo.sync.proto.v1.EventType as ProtoEventType
import com.singularity.todo.sync.proto.v1.FieldOperation as ProtoFieldOperation
import com.singularity.todo.sync.proto.v1.Hlc as ProtoHlc
import com.singularity.todo.sync.proto.v1.NullValue as ProtoNullValue
import com.singularity.todo.sync.proto.v1.Patch as ProtoPatch
import com.singularity.todo.sync.proto.v1.PatchResult as ProtoPatchResult
import com.singularity.todo.sync.proto.v1.ProtocolViolation as ProtoViolation
import com.singularity.todo.sync.proto.v1.PullRequest as ProtoPullRequest
import com.singularity.todo.sync.proto.v1.PullResponse as ProtoPullResponse
import com.singularity.todo.sync.proto.v1.PushRequest as ProtoPushRequest
import com.singularity.todo.sync.proto.v1.PushResponse as ProtoPushResponse
import com.singularity.todo.sync.proto.v1.RemoveOperation as ProtoRemoveOperation
import com.singularity.todo.sync.proto.v1.SetOperation as ProtoSetOperation
import com.singularity.todo.sync.proto.v1.SnapshotResponse as ProtoSnapshotResponse
import com.singularity.todo.sync.proto.v1.UnsetOperation as ProtoUnsetOperation
import com.singularity.todo.sync.proto.v1.Value as ProtoValue
import com.singularity.todo.sync.proto.v1.ValueObject as ProtoValueObject

/*
 * The sync protocol's own model, and the contract's.
 *
 * ## What this file is
 *
 * The mapping between the protocol the application speaks (the data classes in
 * `com.singularity.todo.core.sync`) and the contract on the wire (the messages
 * the generator writes from `proto/sync/v1/sync.proto`).
 *
 * It lives in its own package, `core.sync.binary`, because it is the seam
 * between the two transports: the JSON client never sees it, and the Protobuf
 * client and the binary ingress both go through it. That is why it is public
 * — the ingress is another module — and why nothing under `feature/` may name
 * it (`SyncProtobufTypesStayOutOfFeaturesTest`).
 *
 * ## What this file is not
 *
 * It does not translate the application's documents. A Task is not a message,
 * and a Note is not a message: the documents travel as VALUES (the contract's
 * own dynamic value type), and the application's model never appears on the
 * wire. The model the contract speaks about is the document, and the document
 * is JSON.
 *
 * ## Presence is not optional here
 *
 * Most of the mapping is a field for a field. The parts that are not are the
 * parts where the protocol says "this is absent" and the contract has to say
 * the same thing - a patch without a scope, a field without a value, a result
 * without a version. Those are the `optional` fields of the schema, and they
 * are mapped to and from the protocol's own nulls, so that a round trip does
 * not turn an absent thing into an empty one.
 */

// ── Push ─────────────────────────────────────────────────────────────────────

/**
 * The contract's form of a batch of patches.
 */
fun BatchPushRequest.toProto(): ProtoPushRequest =
    ProtoPushRequest(
        device_id = deviceId,
        profile_id = profileId,
        patches = patches.map { it.toProto() },
    )

/**
 * The protocol's form of a batch of patches.
 *
 * A patch whose document type this build does not know is refused rather than
 * guessed: the type names a table on the server, and a wrong guess would write
 * the user's data into the wrong row.
 *
 * The request carries no protocol version: the version of a patch is the
 * version, and the server reads it there. A patch that says nothing about its
 * version keeps saying nothing: the version is not filled in here. The server
 * reads an absent version as a LEGACY patch - the oldest version it still
 * accepts - and filling the current version in would change what it says.
 */
fun ProtoPushRequest.toBatchPushRequest(): BatchPushRequest =
    BatchPushRequest(
        deviceId = device_id,
        profileId = profile_id,
        patches = patches.map { it.toDeltaPatch() },
    )

/**
 * The contract's form of the answer to a batch of patches.
 */
fun BatchPushResponse.toProto(): ProtoPushResponse = ProtoPushResponse(results = results.map { it.toProto() })

/**
 * The contract's form of a refused batch.
 */
fun BatchRejection.toProto(): ProtoRejection =
    ProtoRejection(
        error = error,
        protocol_version = protocolVersion,
        min_protocol_version = minProtocolVersion,
        max_protocol_version = maxProtocolVersion,
        update_required = updateRequired,
    )

/**
 * The protocol's form of a refused batch.
 */
fun ProtoRejection.toBatchRejection(): BatchRejection =
    BatchRejection(
        error = error,
        protocolVersion = protocol_version,
        minProtocolVersion = min_protocol_version,
        maxProtocolVersion = max_protocol_version,
        updateRequired = update_required,
    )

/**
 * The contract's form of one patch's result.
 */
fun PatchResult.toProto(): ProtoPatchResult =
    ProtoPatchResult(
        patch_id = patchId,
        ok = ok,
        cached = cached,
        conflict = conflict,
        new_version = newVersion,
        new_state = newState.toValueOrNull(),
        server_state = serverState.toValueOrNull(),
        error = error,
        lost = lost,
    )

/**
 * The protocol's form of one patch's result.
 */
fun ProtoPatchResult.toPatchResult(): PatchResult =
    PatchResult(
        patchId = patch_id,
        ok = ok,
        cached = cached,
        conflict = conflict,
        newVersion = new_version,
        newState = new_state.toJsonOrNull(),
        serverState = server_state.toJsonOrNull(),
        error = error,
        lost = lost,
    )

// ── Patches ──────────────────────────────────────────────────────────────────

/**
 * The contract's form of one patch.
 */
fun DeltaPatch.toProto(): ProtoPatch =
    ProtoPatch(
        patch_id = patchId,
        entity_id = entityId,
        entity_type = entityType.key,
        base_version = baseVersion,
        protocol_version = protocolVersion,
        is_delete = isDelete,
        ops = ops.map { it.toProto() },
        hlc = hlc?.toProto(),
        timestamp_ms = timestampMs,
        profile_id = profileId,
    )

/**
 * The protocol's form of one patch.
 *
 * @throws AppError.Validation when the patch names a document type this build
 *   does not know. The type names a table on the server, and a guess would
 *   write the user's data into the wrong row.
 *
 * A patch that says nothing about its protocol version keeps saying nothing:
 * the absence is the LEGACY state the server reads, and a version put in its
 * place would be a claim the patch never made.
 */
fun ProtoPatch.toDeltaPatch(): DeltaPatch =
    DeltaPatch(
        patchId = patch_id,
        entityId = entity_id,
        entityType = entity_type.toDocTypeOrThrow(),
        baseVersion = base_version,
        protocolVersion = protocol_version,
        isDelete = is_delete,
        ops = ops.map { it.toFieldChange() },
        hlc = hlc?.toHlc(),
        timestampMs = timestamp_ms,
        profileId = profile_id,
    )

/**
 * The contract's form of one field operation.
 *
 * The value travels with the operations that carry one. An `unset` carries
 * none: it names a field and says the field goes away, and a value with it
 * would state two things about the row at once. The protocol's own model may
 * hold a value on an `unset` - it never does - and it is dropped here, which
 * is what the JSON transport does with it too.
 */
fun FieldChange.toProto(): ProtoFieldOperation =
    when (op) {
        FieldOp.SET -> {
            ProtoFieldOperation(
                field_name = field,
                set_operation = ProtoSetOperation(field_value = value.toValueOrNull()),
            )
        }

        FieldOp.UNSET -> {
            ProtoFieldOperation(
                field_name = field,
                unset_operation = ProtoUnsetOperation(),
            )
        }

        FieldOp.APPEND -> {
            ProtoFieldOperation(
                field_name = field,
                append_operation = ProtoAppendOperation(field_value = value.toValueOrNull()),
            )
        }

        FieldOp.REMOVE -> {
            ProtoFieldOperation(
                field_name = field,
                remove_operation = ProtoRemoveOperation(field_value = value.toValueOrNull()),
            )
        }
    }

/**
 * The protocol's form of one field operation.
 *
 * An operation with no case is refused: the contract's oneof says which kind
 * of operation it is, and an operation that says none of them is not an
 * operation.
 */
fun ProtoFieldOperation.toFieldChange(): FieldChange {
    val set = set_operation
    val append = append_operation
    val remove = remove_operation
    val operation =
        when {
            set != null -> {
                FieldOp.SET to set.field_value.toJsonOrNull()
            }

            unset_operation != null -> {
                FieldOp.UNSET to null
            }

            append != null -> {
                FieldOp.APPEND to append.field_value.toJsonOrNull()
            }

            remove != null -> {
                FieldOp.REMOVE to remove.field_value.toJsonOrNull()
            }

            else -> {
                throw AppError.Validation(
                    "The patch names the field '$field_name' but says no operation for it.",
                    code = "sync.malformed_operation",
                )
            }
        }
    return FieldChange(field = field_name, op = operation.first, value = operation.second)
}

// ── The clock ────────────────────────────────────────────────────────────────

/**
 * The contract's form of a clock.
 */
fun Hlc.toProto(): ProtoHlc =
    ProtoHlc(
        physical = physical,
        counter = counter,
        node = node,
    )

/**
 * The protocol's form of a clock.
 *
 * The protocol's clock is one string - `physical:counter:node` - and the
 * contract's is three fields. The string is rebuilt from the parts, which is
 * exact: the parts are what the string is parsed from.
 */
fun ProtoHlc.toHlc(): Hlc = Hlc("$physical:$counter:$node")

// ── Pull ─────────────────────────────────────────────────────────────────────

/**
 * The contract's form of a request for a page of the feed.
 */
fun toPullRequest(
    sinceLsn: Long,
    limit: Int,
    capabilities: Set<DocType>,
): ProtoPullRequest =
    ProtoPullRequest(
        since_lsn = sinceLsn,
        limit = limit,
        capabilities = SyncContract.wireCapabilityKeys(capabilities),
    )

/**
 * The contract's form of a page of the feed.
 */
fun SyncEventsPage.toProto(): ProtoPullResponse =
    ProtoPullResponse(
        events = events.map { it.toProto() },
        next_lsn = nextLsn,
        has_more = hasMore,
        violations = protocolViolations.map { it.toProto() },
    )

/**
 * The protocol's form of a page of the feed.
 *
 * The cursor is clamped to the position the page started at, exactly as the
 * JSON reader clamps it: a server that answers with a cursor behind the one
 * the caller asked from must not move the caller's cursor backwards.
 */
fun ProtoPullResponse.toSyncEventsPage(sinceLsn: Long): SyncEventsPage {
    val known = mutableListOf<SyncEvent>()
    val violations = violations.map { it.toSyncProtocolViolation() }.toMutableList()
    events.forEach { envelope ->
        when (val parsed = envelope.toSyncEventOrViolation()) {
            is ParsedEvent.Known -> known += parsed.event
            is ParsedEvent.Violation -> violations += parsed.violation
        }
    }
    return SyncEventsPage(
        events = known,
        nextLsn = maxOf(sinceLsn, next_lsn),
        hasMore = has_more,
        protocolViolations = violations,
    )
}

/**
 * The contract's form of one event.
 */
fun SyncEvent.toProto(): ProtoEvent =
    ProtoEvent(
        server_lsn = serverLsn,
        entity_id = entityId,
        entity_type = entityType.key,
        event_type = eventType.toProto(),
        document = data.toValueOrNull(),
        created_at = createdAt,
        hlc = hlc?.toProto(),
        protocol_version = protocolVersion,
        profile_id = profileId,
    )

/**
 * The protocol's form of one event, or the violation it is.
 *
 * An event of a type this build does not know is a violation and not a
 * failure: the rest of the page can still be applied, and the violation can
 * be reported.
 */
fun ProtoEvent.toSyncEventOrViolation(): ParsedEvent {
    val docType = docTypeOrNull(entity_type)
    if (docType == null) {
        return ParsedEvent.Violation(
            SyncProtocolViolation(
                serverLsn = server_lsn,
                entityTypeKey = entity_type,
                entityId = entity_id,
                reason =
                    "The server sent an event of unknown type '$entity_type' for entity $entity_id; " +
                        "this build understands ${DocType.entries.joinToString { it.key }}.",
                code = "sync.unknown_entity_type",
            ),
        )
    }
    val eventType = event_type.toSyncEventTypeOrNull()
    if (eventType == null) {
        return ParsedEvent.Violation(
            SyncProtocolViolation(
                serverLsn = server_lsn,
                entityTypeKey = entity_type,
                entityId = entity_id,
                reason =
                    "The server sent an event of unknown type '${event_type.name}' " +
                        "for entity $entity_id.",
                code = "sync.unknown_event_type",
            ),
        )
    }
    return ParsedEvent.Known(
        SyncEvent(
            serverLsn = server_lsn,
            entityId = entity_id,
            entityType = docType,
            eventType = eventType,
            data = document.toJsonOrNull(),
            createdAt = created_at,
            hlc = hlc?.toHlc(),
            protocolVersion = protocol_version ?: SyncContract.CURRENT_PROTOCOL_VERSION,
            profileId = profile_id,
        ),
    )
}

/**
 * The contract's form of a violation.
 */
fun SyncProtocolViolation.toProto(): ProtoViolation =
    ProtoViolation(
        server_lsn = serverLsn,
        entity_type_key = entityTypeKey,
        entity_id = entityId,
        reason = reason,
        code = code,
    )

/**
 * The protocol's form of a violation.
 */
fun ProtoViolation.toSyncProtocolViolation(): SyncProtocolViolation =
    SyncProtocolViolation(
        serverLsn = server_lsn,
        entityTypeKey = entity_type_key,
        entityId = entity_id,
        reason = reason,
        code = code,
    )

// ── Snapshot ─────────────────────────────────────────────────────────────────

/**
 * The contract's form of a snapshot of the account's documents.
 */
fun ProfileSnapshot.toProtoSnapshot(): ProtoSnapshotResponse =
    ProtoSnapshotResponse(
        profiles =
            documents.map { document ->
                ProtoValueObject(
                    fields =
                        document.mapValues { (_, value) ->
                            value.toValueOrNull()
                                ?: ProtoValue(null_value = ProtoNullValue())
                        },
                )
            },
        boundary_lsn = boundaryLsn,
    )

/**
 * The protocol's form of a snapshot of the account's documents.
 */
fun ProtoSnapshotResponse.toProfileSnapshot(): ProfileSnapshot =
    ProfileSnapshot(
        documents = profiles.mapNotNull { it.toJsonOrNull() },
        boundaryLsn = boundary_lsn,
    )

// ── The vocabulary ───────────────────────────────────────────────────────────

/**
 * The contract's form of what happened to a document.
 */
private fun SyncEventType.toProto(): ProtoEventType =
    when (this) {
        SyncEventType.CREATED -> ProtoEventType.EVENT_TYPE_CREATED
        SyncEventType.UPDATED -> ProtoEventType.EVENT_TYPE_UPDATED
        SyncEventType.DELETED -> ProtoEventType.EVENT_TYPE_DELETED
        SyncEventType.RESTORED -> ProtoEventType.EVENT_TYPE_RESTORED
    }

/**
 * The protocol's form of what happened to a document, or `null` when the
 * contract says nothing about it.
 */
private fun ProtoEventType.toSyncEventTypeOrNull(): SyncEventType? =
    when (this) {
        ProtoEventType.EVENT_TYPE_CREATED -> SyncEventType.CREATED
        ProtoEventType.EVENT_TYPE_UPDATED -> SyncEventType.UPDATED
        ProtoEventType.EVENT_TYPE_DELETED -> SyncEventType.DELETED
        ProtoEventType.EVENT_TYPE_RESTORED -> SyncEventType.RESTORED
        ProtoEventType.EVENT_TYPE_UNSPECIFIED -> null
    }

/**
 * The document type a key names.
 *
 * @throws SyncProtocolException when the key names a type this build does not
 *   know.
 */
private fun String.toDocTypeOrThrow(): DocType =
    docTypeOrNull(this)
        ?: throw AppError.Validation(
            "The patch names the document type '$this', which this build does not know; " +
                "it understands ${DocType.entries.joinToString { it.key }}.",
            code = "sync.unknown_document_type",
        )
