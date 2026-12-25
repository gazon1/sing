package com.singularity.todo.core.sync

/**
 * The fetch stage of the pull: one page of the feed, asked for by position.
 *
 * ## Why the fetch has its own name
 *
 * The pull used to ask the transport for a page inside the pagination loop, so the
 * loop and the transport call were one piece of code. The rules that govern *where
 * to ask next* — the position arithmetic, the decision to stop, the decision that a
 * page carries nothing — were then inseparable from the rules that govern *what to
 * do with what came back*, and neither could be tested on its own.
 *
 * This class is the fetch stage, and [PullPagination] is the pagination policy it
 * feeds. Both are plain and separately testable: a test can hand the fetcher a
 * transport that answers with pages and ask it what it asked for, without running
 * a pull.
 */
internal class PullPageFetcher(private val api: SyncApiClient, private val pageSize: Int = PULL_PAGE_SIZE) {
    /**
     * Asks the server for the events after [readFrom].
     */
    suspend fun fetch(readFrom: Long): SyncEventsPage =
        api.getEventsSincePage(
            sinceLsn = readFrom,
            limit = pageSize,
            capabilities = SyncContract.CURRENT_CAPABILITIES,
        )
}

/**
 * What the validate stage made of a page.
 *
 * @property readable the events that may be applied, in the order the server sent them.
 * @property violation the protocol violation that blocks the rest of the page, if any.
 * @property exhausted whether the page carries nothing at all — no events, no more
 *   pages, no violations — and the feed is therefore done.
 */
internal data class PullPageValidation(
    val readable: List<SyncEvent>,
    val violation: SyncProtocolViolation?,
    val exhausted: Boolean,
)

/**
 * The validate stage: reads a page and says what may be applied.
 *
 * A page may carry a violation — an event the server holds that this build cannot
 * read. The violation is the *earliest* one on the page, and it bounds what may be
 * applied: everything before it may be applied, everything from it on may not.
 * Applying an event from behind a hole would leave a state that no ordering of the
 * feed could explain.
 */
internal object PullPageValidator {
    fun validate(page: SyncEventsPage): PullPageValidation {
        val violation = page.protocolViolations.minByOrNull { it.serverLsn }
        val readable =
            if (violation == null) {
                page.events
            } else {
                page.events.filter { it.serverLsn < violation.serverLsn }
            }
        return PullPageValidation(
            readable = readable,
            violation = violation,
            exhausted = page.events.isEmpty() && !page.hasMore && page.protocolViolations.isEmpty(),
        )
    }
}

/**
 * The pagination policy: where to ask next, and when to stop asking.
 *
 * ## Why the arithmetic is a policy and not arithmetic inside the loop
 *
 * The position the pull asks for next is the largest of four things: the position
 * it asked for, the highest LSN it actually applied, the highest LSN the page
 * carried, and the position the server said comes next. Each of the four is a
 * guard against a different way of going backwards — the server not knowing the
 * cursor, the page carrying an event the pull did not apply, and so on — and the
 * pull used to compute the maximum of the four inline, in a loop that was already
 * doing three other things.
 *
 * As a policy it can be stated once, checked once, and tested on its own: a page
 * that carries nothing but a next position must not be asked for again, and a page
 * whose position does not move must end the pull rather than loop.
 */
internal object PullPagination {
    /**
     * The position to ask the server for next.
     *
     * @param readFrom the position the last page was asked for.
     * @param appliedMaxLsn the highest LSN the pull actually applied.
     * @param pageMaxEventLsn the highest LSN the page carried, applied or not.
     * @param pageNextLsn the position the server said comes next.
     */
    fun nextPosition(
        readFrom: Long,
        appliedMaxLsn: Long,
        pageMaxEventLsn: Long?,
        pageNextLsn: Long,
    ): Long = maxOf(readFrom, appliedMaxLsn, pageMaxEventLsn ?: readFrom, pageNextLsn)

    /**
     * Whether the feed moved forward.
     *
     * A position at or before the one just read would ask the server for the same
     * page again, so the pull stops rather than asks.
     */
    fun hasProgress(
        next: Long,
        readFrom: Long,
    ): Boolean = next > readFrom
}
