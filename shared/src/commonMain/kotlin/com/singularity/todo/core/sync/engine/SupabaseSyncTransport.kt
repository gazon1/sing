package com.singularity.todo.core.sync.engine

import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.sync.BatchPushOutcome
import com.singularity.todo.core.sync.BatchPushRequest
import com.singularity.todo.core.sync.DeviceIdProvider
import com.singularity.todo.core.sync.DocType
import com.singularity.todo.core.sync.SyncContract
import com.singularity.todo.core.sync.SyncEventsPage
import com.singularity.todo.core.sync.SyncProtocolViolation
import com.singularity.todo.core.sync.eventsSincePayload
import com.singularity.todo.core.sync.malformed
import com.singularity.todo.core.sync.readBatchPushOutcome
import com.singularity.todo.core.sync.readEventsPage
import com.singularity.todo.core.sync.readObject
import com.singularity.todo.core.sync.toAppError
import com.singularity.todo.core.sync.toRpcPayload
import io.github.gazon1.syncengine.contract.PullPage
import io.github.gazon1.syncengine.contract.PushBatchResult
import io.github.gazon1.syncengine.contract.SyncCursor
import io.github.gazon1.syncengine.contract.SyncEvent
import io.github.gazon1.syncengine.contract.SyncEventKind
import io.github.gazon1.syncengine.contract.SyncScope
import io.github.gazon1.syncengine.contract.SyncScopeLease
import io.github.gazon1.syncengine.contract.SyncScopedPatch
import io.github.gazon1.syncengine.contract.SyncTransport

/**
 * The application's transport for the published Sync Engine.
 *
 * ## What this adapter is, and what it is not
 *
 * The published engine owns the cycles, the retries, the coalescing and the
 * settlement; the application owns the storage and the server. This class is the
 * application's half of that division: it turns the engine's push and pull into the
 * RPCs the server already answers, and the server's answers into the outcomes the
 * engine already understands.
 *
 * The server is not touched. The RPC names, the payload keys and the shape of every
 * answer are the ones the application's own sync path has always spoken - the request
 * builders and the readers are the same functions, so the two paths cannot drift into
 * two dialects of the same protocol.
 *
 * ## The identity is the session, and the session is captured
 *
 * A request carries no owner id. The server derives the account from the session the
 * request is authenticated with, and the only thing this adapter may say about the
 * identity is that the session it captured belongs to the account the lease was
 * minted for - and it says it by refusing the request when it does not.
 *
 * ## Every patch settles on its own outcome
 *
 * A batch may be applied in part. The answer is read patch by patch, and each patch
 * gets the outcome that answers for it: accepted, a lost race, a rejection no retry
 * can fix, a failure worth retrying, or a delivery nobody can vouch for. A batch is
 * never collapsed into one verdict, because one verdict for a partly applied batch
 * reports a delivery that did not happen and hides one that did.
 */
class SupabaseSyncTransport(
    private val rpc: SyncSessionRpc,
    private val sessions: SyncSessionSource,
    private val deviceIdProvider: DeviceIdProvider,
    /** The document types this build understands; the server filters the feed by them. */
    private val capabilities: Set<DocType> = SyncContract.CURRENT_CAPABILITIES,
) : SyncTransport {
    override suspend fun push(
        scope: SyncScope,
        patches: List<SyncScopedPatch>,
        lease: SyncScopeLease,
    ): PushBatchResult {
        val session = sessionFor(scope, lease)
        val request =
            BatchPushRequest(
                deviceId = deviceIdProvider.getOrInitDeviceId(),
                profileId = scope.profileId,
                patches = patches.map { SyncEngineWireMapper.toDeltaPatch(it) },
            )
        val body = rpc.call(PUSH_FUNCTION, request.toRpcPayload(), session.accessToken)
        val outcome = readBatchPushOutcome(body.readObject("the batch push response"))
        return when (outcome) {
            is BatchPushOutcome.Applied -> {
                val requestedIds = request.patches.map { it.patchId }.toSet()
                val returnedIds = outcome.results.map { it.patchId }.toSet()
                val patchCount = request.patches.size
                if (requestedIds.size != patchCount || outcome.results.size != patchCount ||
                    returnedIds != requestedIds
                ) {
                    throw malformed("The push response must contain exactly one result for each requested patch.")
                }
                PushBatchResult(outcome.results.map { SyncEngineWireMapper.toPushOutcome(it) })
            }

            // A refused batch is not an empty answer: nothing in it was applied, and
            // the engine has to hear about it as a failure rather than as a batch of
            // zero results. The engine turns the failure into a delivery-unknown
            // outcome per patch, which is the truth about a request that failed.
            is BatchPushOutcome.Rejected -> {
                throw outcome.rejection.toAppError()
            }
        }
    }

    override suspend fun pull(
        cursor: SyncCursor?,
        limit: Int,
        lease: SyncScopeLease,
    ): PullPage {
        val session =
            sessions.capture(lease)
                ?: throw StaleScopeLeaseException("The lease of the pull is stale; the pull was not sent.")
        val since =
            cursor?.let { stored ->
                stored.value.toLongOrNull()
                    ?: throw AppError.Network(
                        "The cursor '${stored.value}' is not a log position this build reads.",
                        code = "sync.malformed_cursor",
                    )
            } ?: INITIAL_POSITION
        val body = rpc.call(PULL_FUNCTION, eventsSincePayload(since, limit, capabilities), session.accessToken)
        val page = readEventsPage(body, since, limit)
        return page.toPullPage(since)
    }

    /**
     * The session of this lease, when it speaks for this scope.
     *
     * The two refusals are the same refusal seen from two sides: a lease that is no
     * longer live, and a session that belongs to another account. Neither is a
     * request that may go out - the second one especially: it would carry this
     * scope's work under another account's credentials.
     */
    private suspend fun sessionFor(
        scope: SyncScope,
        lease: SyncScopeLease,
    ): SyncSession {
        val session =
            sessions.capture(lease)
                ?: throw StaleScopeLeaseException(
                    "The lease of the scope ${scope.ownerId}/${scope.profileId} is stale; the push was not sent.",
                )
        if (session.ownerId != scope.ownerId) {
            throw StaleScopeLeaseException(
                "The session of the lease belongs to another account; the push was not sent.",
            )
        }
        return session
    }

    /**
     * The server's page as the engine's page.
     *
     * The cursor is the log position, and it is the application's own text: the
     * engine carries it unchanged and never reads it.
     *
     * ## Where the cursor may advance to
     *
     * The position of the page is the largest of three: the position the page was
     * asked for, the highest position the page carried, and the position the server
     * said comes next. Each of the three guards against a different way of going
     * backwards - the server not knowing the cursor, the page carrying an event
     * the server did not count, and a server that reports a position behind the one
     * it was asked for - and the application's own pull has always taken the largest
     * of them for the same reasons.
     *
     * A page that advances nothing carries no cursor. It is not refused here: the
     * engine validates the page and holds the cursor at the last safe checkpoint,
     * which is a better answer than a failed fetch - the position is kept, and the
     * events are offered again.
     */
    private fun SyncEventsPage.toPullPage(since: Long): PullPage {
        val carried = events.map { SyncEngineWireMapper.toEngineEvent(it) }
        val carriedViolations = protocolViolations.map { it.toEngineEvent() }
        val highestCarried =
            maxOf(
                events.maxOfOrNull { it.serverLsn } ?: since,
                protocolViolations.maxOfOrNull { it.serverLsn } ?: since,
            )
        val position = maxOf(since, highestCarried, nextLsn)
        val next = if (position > since) SyncCursor(position.toString()) else null
        return PullPage(events = carried + carriedViolations, nextCursor = next, hasMore = hasMore)
    }

    /**
     * A violation as an event of a kind this build does not know.
     *
     * The server sent something this build cannot read. Dropping it would move the
     * cursor past it and lose it; carrying it as an event of an unknown kind lets the
     * applier hold the cursor where it is, which is what an unreadable event
     * deserves.
     */
    private fun SyncProtocolViolation.toEngineEvent() =
        SyncEvent(
            eventId = serverLsn.toString(),
            documentType = entityTypeKey,
            documentId = entityId,
            version = 0L,
            kind = SyncEventKind.UNKNOWN,
            payload = null,
            profileId = "",
        )

    private companion object {
        /** The RPC that applies a batch of patches. */
        const val PUSH_FUNCTION: String = "sync_batch_apply"

        /** The RPC that serves a page of the event feed. */
        const val PULL_FUNCTION: String = "sync_events_since"

        /** The position a scope with no cursor starts at. */
        const val INITIAL_POSITION: Long = 0L
    }
}
