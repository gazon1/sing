package com.singularity.todo.core.sync.engine

import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.sync.DeltaPatch
import com.singularity.todo.core.sync.FieldChange
import com.singularity.todo.core.sync.FieldOp
import com.singularity.todo.core.sync.Hlc
import com.singularity.todo.core.sync.PatchResult
import com.singularity.todo.core.sync.SyncContract
import com.singularity.todo.core.sync.SyncEventType
import com.singularity.todo.core.sync.SyncProtocol
import com.singularity.todo.core.sync.docTypeOrNull
import com.singularity.todo.core.sync.malformed
import io.github.gazon1.syncengine.contract.HlcTimestamp
import io.github.gazon1.syncengine.contract.PatchOperation
import io.github.gazon1.syncengine.contract.PushOutcome
import io.github.gazon1.syncengine.contract.SyncScopedPatch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import com.singularity.todo.core.sync.SyncEvent as AppSyncEvent
import io.github.gazon1.syncengine.contract.SyncEvent as EngineSyncEvent
import io.github.gazon1.syncengine.contract.SyncEventKind as EngineEventKind

/**
 * The contract's types on the application's wire.
 *
 * ## One direction, one file
 *
 * Everything the published engine speaks is translated here, and everything the
 * application's server already speaks stays exactly as it was: the RPC names, the
 * payload keys and the answer's shape are the application's, and this file is the
 * only place where they meet the contract's vocabulary.
 *
 * The translation is not a renaming. Two of the shapes carry information the other
 * does not, and the translation says which way the difference is resolved:
 *
 * - a patch's **base version** does not travel: the server merges per field, ordered
 *   by the hybrid clock, and it has never been told a base version. A patch the
 *   contract says has no base version is therefore sent as a patch the wire has no
 *   answer for, and the server decides by the clock alone;
 * - a patch's **protocol version** is the application's, because the server reads it
 *   from the patch and the contract has no field for it.
 */
internal object SyncEngineWireMapper {
    /**
     * The application's patch, built from the contract's one.
     *
     * The scope the patch was recorded in travels with it: the server reads the scope
     * from the **patch**, not from the request, because one request may carry the
     * rows of the active profile and of the account beside it.
     */
    fun toDeltaPatch(scoped: SyncScopedPatch): DeltaPatch {
        val patch = scoped.patch
        return DeltaPatch(
            patchId = patch.patchId,
            entityId = patch.documentId,
            entityType = docTypeOf(patch.documentType),
            baseVersion = patch.baseVersion ?: 0L,
            protocolVersion = SyncContract.CURRENT_PROTOCOL_VERSION,
            isDelete = false,
            ops = patch.operations.toFieldChanges(),
            hlc = patch.timestamp.toHlc(),
            timestampMs = patch.timestamp.physicalTimeMillis,
            profileId = scoped.scope.profileId,
        )
    }

    /**
     * The document type a patch names.
     *
     * The document types are the application's own registry, and the contract carries
     * them as opaque strings. A type this build does not know is refused rather than
     * guessed: a patch for a type the server does not know is refused by the server
     * anyway, and guessing would send the row somewhere the contract does not define.
     */
    private fun docTypeOf(documentType: String) =
        docTypeOrNull(documentType)
            ?: throw AppError.Validation(
                "The document type '$documentType' is not one this build synchronises.",
                code = "sync.unknown_document_type",
            )

    /**
     * The contract's operations as the application's ones.
     *
     * The application's wire knows four operations, and they mean what the contract's
     * four mean — with one difference the wire decides: a value that travels is
     * written, and an operation that carries no value clears the field.
     *
     * A list edit is a whole-value edit on this wire: the server merges per field,
     * so a field that holds a list is replaced by the list the patch carries. The
     * application's own patch builder therefore sends a changed list as one value,
     * and the contract's `Append` and `Remove` travel as the operations the wire
     * names.
     */
    private fun List<PatchOperation>.toFieldChanges(): List<FieldChange> =
        flatMap { operation ->
            when (operation) {
                is PatchOperation.Set -> {
                    listOf(FieldChange(operation.field, FieldOp.SET, SyncEngineValues.toJson(operation.value)))
                }

                is PatchOperation.Unset -> {
                    listOf(FieldChange(operation.field, FieldOp.UNSET, null))
                }

                is PatchOperation.Append -> {
                    operation.values.map { value ->
                        FieldChange(operation.field, FieldOp.APPEND, SyncEngineValues.toJson(value))
                    }
                }

                is PatchOperation.Remove -> {
                    operation.values.map { value ->
                        FieldChange(operation.field, FieldOp.REMOVE, SyncEngineValues.toJson(value))
                    }
                }
            }
        }

    /**
     * The contract's clock as the application's one.
     *
     * The application's clock is the text `physical:counter:node`, and the contract's
     * is the same clock in three fields. The counter is written as it stands: the
     * text is the clock's identity, and a counter that does not fit the text's
     * narrower reading is still the counter the producer minted.
     */
    fun HlcTimestamp.toHlc(): Hlc = Hlc("$physicalTimeMillis:$logicalCounter:$nodeId")

    /**
     * The answer about one patch, as the contract's outcome.
     *
     * The five outcomes are five different facts, and the answer the server gives is
     * read as the fact it states:
     *
     * - **accepted**: the server took the patch and reports the version it gave it;
     * - **conflict**: the server kept a newer value for every field the patch carried
     *   — it answers `ok` and `lost` together, and that is a lost race, not an
     *   acceptance. The operation keeps its identity and its retry budget;
     * - **terminal rejection**: the server named a code that no retry can fix;
     * - **retryable failure**: the server named any other code. An unknown code is
     *   treated as transient on purpose: retrying a permanent error costs a retry
     *   budget and ends in the dead letter store, while dropping a transient one
     *   loses the user's edit with no trace.
     */
    fun toPushOutcome(result: PatchResult): PushOutcome =
        when {
            result.ok && result.lost -> {
                PushOutcome.Conflict(result.patchId, result.newVersion)
            }

            result.ok -> {
                PushOutcome.Accepted(result.patchId, result.newVersion)
            }

            result.error in SyncProtocol.TERMINAL_ERRORS -> {
                PushOutcome.TerminalRejected(result.patchId, result.error ?: UNKNOWN_ERROR)
            }

            else -> {
                PushOutcome.RetryableFailure(result.patchId, result.error ?: UNKNOWN_ERROR)
            }
        }

    /** The reason a failure with no code of its own is reported under. */
    const val UNKNOWN_ERROR: String = "sync.push_failed"

    /**
     * The application's event as the contract's event.
     *
     * The event's identity is the log position it was delivered at: the position is
     * what the contract's cursor is made of, and the two have to agree.
     *
     * A historical snapshot without a revision stays at zero. A revision present on
     * the wire must be usable before the engine can apply the page and move its cursor.
     * Keep the revision on the event, outside the fields the engine confirms.
     */
    fun toEngineEvent(event: AppSyncEvent): EngineSyncEvent {
        val row = event.data as? JsonObject
        val revision = row?.get(SERVER_VERSION_FIELD)
        val version =
            revision?.let {
                val number = (it as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.longOrNull
                number?.takeIf { value -> value > 0L }
                    ?: throw malformed("The pull event at ${event.serverLsn} has an invalid document revision.")
            } ?: 0L
        val document = if (row != null && revision != null) JsonObject(row - SERVER_VERSION_FIELD) else event.data
        return EngineSyncEvent(
            eventId = event.serverLsn.toString(),
            documentType = event.entityType.key,
            documentId = event.entityId,
            version = version,
            kind = event.eventType.toEngineKind(),
            timestamp = event.hlc?.let { HlcTimestamp(it.physical, it.counter.toLong(), it.node) },
            payload = document?.let { SyncEngineValues.fromJson(it) },
            protocolVersion = event.protocolVersion,
            profileId = event.profileId,
        )
    }

    /** The field the server's documents carry their version in. */
    private const val SERVER_VERSION_FIELD: String = "serverVersion"

    /** The application's event kinds as the contract's kinds. */
    private fun SyncEventType.toEngineKind() =
        when (this) {
            SyncEventType.CREATED -> EngineEventKind.CREATED
            SyncEventType.UPDATED -> EngineEventKind.UPDATED
            SyncEventType.DELETED -> EngineEventKind.DELETED
            SyncEventType.RESTORED -> EngineEventKind.RESTORED
        }
}
