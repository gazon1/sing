package com.singularity.todo.core.sync.engine

import androidx.room3.withWriteTransaction
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.sync.DocType
import com.singularity.todo.core.sync.InadmissibleTaskDocumentException
import com.singularity.todo.core.sync.SyncContract
import com.singularity.todo.core.sync.SyncDocumentWriter
import com.singularity.todo.core.sync.docTypeOrNull
import io.github.gazon1.syncengine.contract.ApplyOutcome
import io.github.gazon1.syncengine.contract.SyncEvent
import io.github.gazon1.syncengine.contract.SyncEventApplier
import io.github.gazon1.syncengine.contract.SyncEventKind
import io.github.gazon1.syncengine.contract.SyncScope
import io.github.gazon1.syncengine.contract.SyncScopeLease
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import com.singularity.todo.core.sync.SyncScope as AppSyncScope

/**
 * The application's applier of the published engine's pull events.
 *
 * ## What belongs to the app and what belongs to the engine
 *
 * The engine owns the pipeline: it fetches a page, hands each event to this applier
 * and decides what the outcome means for the cursor. This class owns the *meaning* of
 * one event for this application: which document type it names, whether this build can
 * read it, what the write is, and what the write's failure says.
 *
 * The document types, the fields and the write path are the application's own — they
 * are the app's registry and the app's tables — and none of them is the engine's to
 * know. Adding a document type to the app therefore means registering it here and in
 * the writer, and it means nothing at all to the published library.
 *
 * ## The lease and the write are one transaction
 *
 * The contract asks for the lease to be verified in the same atomic boundary as the
 * mutation it guards, and that is what happens here: the liveness check and the write
 * share one Room write transaction. A check outside the transaction would leave a
 * window in which the profile is deleted and the write lands anyway — which is exactly
 * the case the lease exists for.
 *
 * The write itself goes through the app's own unit of work, and a nested unit of work
 * joins the transaction that is already open rather than opening its own.
 *
 * ## A failed write rolls the whole event back
 *
 * The write path answers with a `Result`, and a `Result` that carries a failure is not
 * an exception: it is a value, and a value that leaves the transaction block commits
 * whatever the write had already done. A write that stores a document and then fails
 * would therefore leave half of the event in the database — a document the user can see
 * and the server never learns about, while the cursor holds and the same event is
 * offered again. So the failure leaves the transaction as an exception, Room rolls the
 * transaction back, and only then does the applier say what the failure means.
 *
 * The outcome of an applied event is therefore decided *after* the transaction: an
 * `Applied` event is one that is committed, and a `RetryableFailure` is one that is not
 * committed at all and can be offered again safely.
 *
 * ## The write belongs to the scope of the event
 *
 * Both halves of the write carry the scope of the event: the upsert writes the
 * document under the owner the scope names, and the delete removes the row of that
 * scope. The delete is the half that needs saying out loud, because a delete without
 * a scope lands in the namespace the device writes into *now* — the profile the user
 * works in at this moment — and the profile may have changed under the cycle that
 * delivered the event.
 *
 * The lease does not answer this. The lease says that the incarnation of the scope is
 * still the live one; which namespace a delete lands in is a different fact about a
 * different thing, and only the write path knows it. So the delete is refused when it
 * would land in another namespace: nothing is deleted, the outcome is a
 * `RetryableFailure`, and the event is offered again in the cycle of the scope it
 * belongs to.
 */
class AppSyncEventApplier(
    private val database: AppDatabase,
    private val leases: SyncScopeLeaseIssuer,
    private val documents: PulledDocumentSink,
) : SyncEventApplier {
    override suspend fun apply(
        scope: SyncScope,
        lease: SyncScopeLease,
        event: SyncEvent,
    ): ApplyOutcome {
        val refusal = refuse(event)
        if (refusal != null) return refusal

        val type = docTypeOrNull(event.documentType) ?: return ApplyOutcome.Unsupported(REASON_DOCUMENT_TYPE)

        return try {
            database.withWriteTransaction {
                // The lease is checked inside the transaction that carries the write, and
                // a lease that no longer holds leaves the state exactly as it was.
                if (leases.requireLive(scope, lease) == null) {
                    ApplyOutcome.ScopeGone
                } else {
                    write(scope, type, event)
                }
            }
        } catch (cancellation: CancellationException) {
            // A cancellation is not a failed write: it is the caller going away, and
            // it leaves the applier as the cancellation it is.
            throw cancellation
        } catch (failure: WriteFailed) {
            // The transaction has been rolled back by now: whatever the write had
            // already changed is gone, and the outcome may be decided outside of it.
            classify(failure.failure)
        }
    }

    /**
     * The reasons this build refuses an event before it looks at the scope.
     *
     * All of them hold the cursor where it is. The engine's rule is that only an
     * applied, skipped or superseded event lets the cursor advance — and each of these
     * is an event this build cannot read, so consuming it would lose a change that the
     * server still holds and that no later delivery will repeat.
     */
    private fun refuse(event: SyncEvent): ApplyOutcome? =
        when {
            // A newer client wrote the event. The same bytes arrive on every delivery,
            // so waiting cannot make this build read them; but the client that wrote
            // them believes it succeeded and will not send them again, so advancing
            // would consume the only copy of a change this device never saw.
            event.protocolVersion > SyncContract.CURRENT_PROTOCOL_VERSION -> {
                ApplyOutcome.Unsupported(REASON_PROTOCOL_VERSION)
            }

            // The server sent something this build has no name for. The event is
            // carried as an unknown kind rather than dropped, so the cursor can hold
            // where it is instead of stepping over a change nobody read.
            event.kind == SyncEventKind.UNKNOWN -> {
                ApplyOutcome.Unsupported(REASON_EVENT_KIND)
            }

            else -> {
                null
            }
        }

    /**
     * The write of one event, and what its failure says.
     *
     * The three failures are three different facts, and the cursor treats them
     * differently: a document that does not decode is corrupt and is shelved, a
     * document this build must not store is skipped and the cursor moves on, and a
     * write that did not happen is transient and the cursor holds so the event is
     * offered again.
     *
     * A failed write does not become an outcome here: it leaves the transaction as a
     * [WriteFailed], so that the transaction is rolled back before the outcome is
     * decided. A cancellation is not a failed write at all — it leaves as itself and
     * stays a cancellation.
     */
    private suspend fun write(
        scope: SyncScope,
        type: DocType,
        event: SyncEvent,
    ): ApplyOutcome =
        when (event.kind) {
            SyncEventKind.DELETED -> {
                documents
                    .delete(type, event.documentId, scope.toAppScope())
                    .getOrElse { it.asWriteFailure() }
                ApplyOutcome.Applied
            }

            SyncEventKind.CREATED,
            SyncEventKind.UPDATED,
            SyncEventKind.RESTORED,
            -> {
                val row = rowOf(event) ?: return ApplyOutcome.Corrupt(REASON_CORRUPT_EVENT)
                documents
                    .upsert(type, event.documentId, row, scope.toAppScope())
                    .getOrElse { it.asWriteFailure() }
                ApplyOutcome.Applied
            }

            SyncEventKind.UNKNOWN -> {
                ApplyOutcome.Unsupported(REASON_EVENT_KIND)
            }
        }

    /**
     * The failure of a write, as it leaves the transaction that carries it.
     *
     * A cancellation is rethrown as itself: it is the caller going away, not a write
     * that failed, and it must not be reported to the engine as a transient failure
     * the cursor would act on.
     */
    private fun Throwable.asWriteFailure(): Nothing =
        if (this is CancellationException) {
            throw this
        } else {
            throw WriteFailed(this)
        }

    /**
     * The server's row, or null when the event carries none.
     *
     * The server writes the whole row into every event it stores, so an event without
     * a document is a malformed one. Nobody will send it again and this build cannot
     * read it, so the cursor holds rather than consuming a change that is still only
     * here.
     */
    private fun rowOf(event: SyncEvent): JsonObject? {
        val payload = event.payload ?: return null
        return SyncEngineValues.toJson(payload) as? JsonObject
    }

    /** What a failed write says. */
    private fun classify(failure: Throwable): ApplyOutcome =
        when (failure) {
            // The bytes on the wire will be identical on every later delivery, so
            // waiting cannot make this decode. It is the same class as a payload that
            // is not a document at all — one layer deeper — and it gets the same
            // outcome: the cursor holds.
            is SerializationException -> ApplyOutcome.Corrupt(REASON_CORRUPT_EVENT)

            // A document from a device that predates the series model. The same bytes
            // arrive on every delivery, so holding the cursor would wedge the account
            // forever; the sender repairs and pushes it again, so the change is not
            // lost by moving on.
            is InadmissibleTaskDocumentException -> ApplyOutcome.Skipped

            // Anything else that escapes the write is a write that did not happen: a
            // full disk, a broken constraint, a corrupt store. The cursor stays where
            // it is, so the event is delivered again next cycle.
            else -> ApplyOutcome.RetryableFailure(REASON_APPLY_FAILED)
        }

    private companion object {
        /** The event was written by a client that speaks a newer protocol. */
        const val REASON_PROTOCOL_VERSION: String = "sync.unsupported_protocol_version"

        /** The event is of a kind this build does not read. */
        const val REASON_EVENT_KIND: String = "sync.unsupported_event_kind"

        /** The event names a document type this build does not synchronise. */
        const val REASON_DOCUMENT_TYPE: String = "sync.unsupported_document_type"

        /** The event carries no document this build can read. */
        const val REASON_CORRUPT_EVENT: String = "sync.corrupt_event"

        /** The write did not happen. */
        const val REASON_APPLY_FAILED: String = "sync.apply_failed"
    }

    /**
     * A write that failed inside the transaction that carries it.
     *
     * The class exists for one reason: to leave the transaction as an exception. A
     * `Result` that carries a failure is a value, and a value that leaves the block of
     * a transaction commits what the block had already written. The exception makes
     * Room roll the transaction back, and the applier turns it into an outcome only
     * after the rollback has happened.
     */
    private class WriteFailed(val failure: Throwable) : RuntimeException(failure)
}

/**
 * The application's write path for a pulled document, narrowed to what an applier
 * needs.
 *
 * The narrowing is what makes the applier testable: the writer knows about seven
 * repositories, and a test of the applier should not have to build seven of them to
 * find out what the applier decided.
 */
interface PulledDocumentSink {
    /**
     * Stores the server's [row] as a document of [type].
     *
     * The row is the server's, not the app's: the id and the owner are added by the
     * sink, because they are the two fields the server does not store and every model
     * cannot do without.
     */
    suspend fun upsert(
        type: DocType,
        documentId: String,
        row: JsonObject,
        scope: AppSyncScope,
    ): Result<Unit>

    /**
     * Removes the document of [type] with [documentId], in the [scope] of the event.
     *
     * The scope is named here for the same reason the upsert names it: the document
     * belongs to the scope it was accepted for, and a delete that does not say which
     * scope it belongs to removes the row of the profile this device works in *now* -
     * which is another namespace when the profile changed under the cycle. For a
     * profile document that is the profile of this account, and a profile takes its
     * content with it.
     */
    suspend fun delete(
        type: DocType,
        documentId: String,
        scope: AppSyncScope,
    ): Result<Unit>
}

/**
 * The app's own document writer, seen as a [PulledDocumentSink].
 *
 * The writer is the app's registry of documents and their fields: it knows which
 * types exist, how the server's row becomes the app's document, and how each of them
 * is stored. This class only says which of the two the applier needs.
 */
internal class SyncDocumentWriterSink(private val writer: SyncDocumentWriter) : PulledDocumentSink {
    override suspend fun upsert(
        type: DocType,
        documentId: String,
        row: JsonObject,
        scope: AppSyncScope,
    ): Result<Unit> =
        runCatchingCancellable {
            writer.upsert(type, writer.documentFromRow(type, documentId, row, scope))
        }

    override suspend fun delete(
        type: DocType,
        documentId: String,
        scope: AppSyncScope,
    ): Result<Unit> = writer.deleteInScope(type, documentId, scope)
}

/**
 * The engine's scope as the app's scope.
 *
 * The two say the same thing — the account and the profile — and the app's repositories
 * ask for the app's one. The conversion is one line and it is here, so that no other
 * file has to know that there are two scopes.
 */
private fun SyncScope.toAppScope(): AppSyncScope = AppSyncScope(ownerId = ownerId, profileId = profileId)
