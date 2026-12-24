package com.singularity.todo.core.sync

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The fetch, validate and pagination stages of the pull, on their own.
 *
 * ## Why these are tested apart from the pull
 *
 * The pull used to ask the transport for a page, read the page's position, decide
 * whether to ask again and apply what came back — all inside one loop. A rule about
 * pagination could then only be tested by running a whole pull and reading the
 * cursor afterwards, which says nothing about *which* rule was broken: a wrong
 * position arithmetic and a wrong stopping rule produce the same cursor.
 *
 * So the fetch, the validation and the pagination arithmetic are named, and each is
 * tested here on its own terms: what was asked for, what may be applied, and where
 * the next request goes.
 */
@Tag("fast")
class PullPaginationTest {
    /** A transport that records what it was asked for and answers with a fixed page. */
    private class RecordingApi(private val page: SyncEventsPage) : SyncApiClient {
        val asked = mutableListOf<Triple<Long, Int, Set<DocType>>>()

        override var onBeforeResponseLoop: (
            MutableList<SyncOutboxEntity>,
            BatchPushResponse,
        ) -> Unit = { _, _ -> }

        override suspend fun batchPush(request: BatchPushRequest): BatchPushResponse = BatchPushResponse(emptyList())

        override suspend fun getEventsSince(
            sinceLsn: Long,
            limit: Int,
        ): List<SyncEvent> = page.events

        override suspend fun getEventsSincePage(
            sinceLsn: Long,
            limit: Int,
            capabilities: Set<DocType>,
        ): SyncEventsPage {
            asked.add(Triple(sinceLsn, limit, capabilities))
            return page
        }

        override suspend fun testConnection(): Result<Unit> = Result.success(Unit)

        override suspend fun getRemoteConfig(): kotlinx.serialization.json.JsonObject? = null
    }

    private fun event(lsn: Long) =
        syncEvent {
            serverLsn = lsn
            entityType = DocType.Task
            entityId = "task-$lsn"
        }

    // ─── The fetch stage ────────────────────────────────────────────────────

    @Test
    fun `the fetch asks for the events after the position it was given`() =
        kotlinx.coroutines.test.runTest {
            val api = RecordingApi(SyncEventsPage(events = emptyList(), nextLsn = 0, hasMore = false))
            val fetcher = PullPageFetcher(api)

            fetcher.fetch(readFrom = 42)

            assertEquals(1, api.asked.size)
            assertEquals(42L, api.asked.single().first)
        }

    @Test
    fun `the fetch asks for a full page and declares what this build can read`() =
        kotlinx.coroutines.test.runTest {
            val api = RecordingApi(SyncEventsPage(events = emptyList(), nextLsn = 0, hasMore = false))
            val fetcher = PullPageFetcher(api)

            fetcher.fetch(readFrom = 0)

            val asked = api.asked.single()
            assertEquals(
                PULL_PAGE_SIZE,
                asked.second,
                "a page smaller than the feed asks for is a page that ends the pull",
            )
            assertEquals(
                SyncContract.CURRENT_CAPABILITIES,
                asked.third,
                "the server filters the feed by what this build can read",
            )
        }

    // ─── The validate stage ─────────────────────────────────────────────────

    @Test
    fun `a page without violations is readable in full`() {
        val validation =
            PullPageValidator.validate(
                SyncEventsPage(events = listOf(event(1), event(2)), nextLsn = 2, hasMore = false),
            )

        assertEquals(listOf(1L, 2L), validation.readable.map { it.serverLsn })
        assertNull(validation.violation)
        assertFalse(validation.exhausted)
    }

    @Test
    fun `a violation bounds the readable prefix at the earliest violation`() {
        val validation =
            PullPageValidator.validate(
                SyncEventsPage(
                    events = listOf(event(1), event(2), event(3)),
                    nextLsn = 3,
                    hasMore = false,
                    protocolViolations =
                        listOf(
                            SyncProtocolViolation(
                                serverLsn = 3,
                                entityTypeKey = "task",
                                entityId = "task-3",
                                reason = "unknown type",
                            ),
                            SyncProtocolViolation(
                                serverLsn = 2,
                                entityTypeKey = "task",
                                entityId = "task-2",
                                reason = "unknown type",
                            ),
                        ),
                ),
            )

        assertEquals(
            listOf(1L),
            validation.readable.map { it.serverLsn },
            "the earliest violation bounds what may be applied",
        )
        assertEquals(2L, validation.violation?.serverLsn)
    }

    @Test
    fun `a page that carries nothing is exhausted`() {
        val validation = PullPageValidator.validate(SyncEventsPage(events = emptyList(), nextLsn = 7, hasMore = false))

        assertTrue(validation.exhausted, "no events, no more pages and no violations: the feed is done")
    }

    @Test
    fun `a page that says there is more is not exhausted`() {
        val validation = PullPageValidator.validate(SyncEventsPage(events = emptyList(), nextLsn = 7, hasMore = true))

        assertFalse(validation.exhausted)
    }

    @Test
    fun `a page that carries a violation is not exhausted`() {
        val validation =
            PullPageValidator.validate(
                SyncEventsPage(
                    events = emptyList(),
                    nextLsn = 7,
                    hasMore = false,
                    protocolViolations =
                        listOf(
                            SyncProtocolViolation(
                                serverLsn = 7,
                                entityTypeKey = "task",
                                entityId = "task-7",
                                reason = "unknown type",
                            ),
                        ),
                ),
            )

        assertFalse(validation.exhausted, "the feed holds an event this build cannot read; it is not done")
    }

    // ─── The pagination policy ───────────────────────────────────────────────

    @Test
    fun `the next position never goes backwards`() {
        val next = PullPagination.nextPosition(readFrom = 10, appliedMaxLsn = 4, pageMaxEventLsn = 2, pageNextLsn = 1)

        assertEquals(10L, next, "the position the pull asked for is the floor")
    }

    @Test
    fun `the next position is the highest of what the page carried and what the server said`() {
        assertEquals(
            12L,
            PullPagination.nextPosition(readFrom = 10, appliedMaxLsn = 11, pageMaxEventLsn = 12, pageNextLsn = 9),
            "the highest event the page carried wins over the position the server stated",
        )
        assertEquals(
            13L,
            PullPagination.nextPosition(readFrom = 10, appliedMaxLsn = 11, pageMaxEventLsn = 12, pageNextLsn = 13),
            "and the position the server stated wins over both when it is higher",
        )
    }

    @Test
    fun `a page without events takes the position the server stated`() {
        assertEquals(
            7L,
            PullPagination.nextPosition(readFrom = 0, appliedMaxLsn = 0, pageMaxEventLsn = null, pageNextLsn = 7),
        )
    }

    @Test
    fun `the feed has moved forward only when the position grew`() {
        assertTrue(PullPagination.hasProgress(next = 11, readFrom = 10))
        assertFalse(PullPagination.hasProgress(next = 10, readFrom = 10), "the same page again is not progress")
        assertFalse(PullPagination.hasProgress(next = 9, readFrom = 10))
    }
}
