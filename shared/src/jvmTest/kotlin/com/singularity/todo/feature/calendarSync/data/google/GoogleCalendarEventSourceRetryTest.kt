package com.singularity.todo.feature.calendarSync.data.google

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.network.installSafeReadRetry
import com.singularity.todo.feature.calendarSync.auth.GoogleAccessTokenProvider
import com.singularity.todo.feature.calendarSync.domain.model.GoogleEvent
import com.singularity.todo.feature.calendarSync.domain.model.GoogleEventId
import com.singularity.todo.feature.calendarSync.domain.model.ImportWindow
import com.singularity.todo.feature.calendarSync.error.CalendarSyncException
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Clock

/**
 * The retry, seen from the calendar.
 *
 * ## What is at stake
 *
 * The retry may only ever ask a question twice. A read that failed may be
 * asked again; an answer the domain acts on may not; and a write may not be
 * asked again at all, because a replayed insert is a second event in the
 * user's calendar.
 *
 * The client here carries the production retry policy, so the counts below
 * are the counts the calendar really gets.
 */
@Tag("fast")
class GoogleCalendarEventSourceRetryTest {
    /** A credential that is always there, so the tests are about the transport. */
    private val tokens =
        object : GoogleAccessTokenProvider {
            override suspend fun accessToken(userId: UserId): String = "token"
        }

    /** A source over a client with the production retry policy. */
    private fun source(engine: MockEngine): GoogleCalendarEventSource =
        GoogleCalendarEventSource(
            httpClient =
                HttpClient(engine) {
                    expectSuccess = false
                    installSafeReadRetry(backoff = { })
                },
            accessTokens = tokens,
            userId = "user-1",
            importWindow = ImportWindow.DEFAULT,
            clock = Clock.System,
        )

    @Test
    fun `a read that fails once is asked again`() =
        runTest {
            var calls = 0
            val engine =
                MockEngine {
                    calls++
                    if (calls == 1) {
                        respond("{}", HttpStatusCode.ServiceUnavailable)
                    } else {
                        respond(
                            """[{"id":"cal-1","summary":"Main","primary":true,"accessRole":"owner"}]""",
                            HttpStatusCode.OK,
                        )
                    }
                }

            val calendars = source(engine).listCalendars()

            assertEquals(1, calendars.size)
            assertEquals(2, engine.requestHistory.size, "a transient read is asked again")
        }

    @Test
    fun `a read that keeps failing is asked three times and then stops`() =
        runTest {
            val engine =
                MockEngine {
                    respond(
                        """{"error":{"message":"Backend Error"}}""",
                        HttpStatusCode.InternalServerError,
                    )
                }

            val failure =
                assertFailsWith<CalendarSyncException.TransientSyncException> {
                    source(engine).get("cal-1", GoogleEventId("event-1"))
                }

            assertTrue(failure.message!!.contains("Backend Error"), "the last answer is the answer")
            assertEquals(3, engine.requestHistory.size, "the envelope is finite")
        }

    @Test
    fun `a dead sync token is asked once`() =
        runTest {
            val engine = MockEngine { respond("{}", HttpStatusCode.Gone) }

            source(engine).fetchChanges("cal-1", "token-1")

            assertEquals(1, engine.requestHistory.size, "410 is a branch of the domain, not noise")
        }

    @Test
    fun `a stale etag is asked once`() =
        runTest {
            val engine = MockEngine { respond("{}", HttpStatusCode.PreconditionFailed) }

            assertFailsWith<CalendarSyncException.TransientSyncException> {
                source(engine).get("cal-1", GoogleEventId("event-1"))
            }
            assertEquals(1, engine.requestHistory.size, "412 is a branch of the domain, not noise")
        }

    @Test
    fun `a rate limit is asked once`() =
        runTest {
            val engine =
                MockEngine {
                    respond(
                        """{"error":{"message":"Rate Limit Exceeded","errors":[{"reason":"rateLimitExceeded"}]}}""",
                        HttpStatusCode.Forbidden,
                    )
                }

            assertFailsWith<CalendarSyncException.TransientSyncException> {
                source(engine).listCalendars()
            }
            assertEquals(1, engine.requestHistory.size, "a rate limit is the worker's business")
        }

    @Test
    fun `an insert is asked once`() =
        runTest {
            val engine = MockEngine { respond("{}", HttpStatusCode.InternalServerError) }

            assertFailsWith<CalendarSyncException.TransientSyncException> {
                source(engine).insert("cal-1", GoogleEvent(id = GoogleEventId("event-1"), calendarId = "cal-1"))
            }
            assertEquals(1, engine.requestHistory.size, "a replayed insert is a duplicated event")
        }

    @Test
    fun `an update is asked once`() =
        runTest {
            val engine = MockEngine { respond("{}", HttpStatusCode.InternalServerError) }

            assertFailsWith<CalendarSyncException.TransientSyncException> {
                source(engine).patch(
                    "cal-1",
                    GoogleEventId("event-1"),
                    "etag-1",
                    GoogleEvent(id = GoogleEventId("event-1"), calendarId = "cal-1"),
                )
            }
            assertEquals(1, engine.requestHistory.size, "a replayed update is a second write")
        }

    @Test
    fun `a cancellation is asked once`() =
        runTest {
            val engine = MockEngine { respond("{}", HttpStatusCode.InternalServerError) }

            assertFailsWith<CalendarSyncException.TransientSyncException> {
                source(engine).cancel("cal-1", GoogleEventId("event-1"), "etag-1")
            }
            assertEquals(1, engine.requestHistory.size, "a replayed cancellation is a second write")
        }
}
