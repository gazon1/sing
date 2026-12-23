package com.singularity.todo.feature.calendarSync.data.google

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.calendarSync.auth.GoogleAccessTokenProvider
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
 * The answers Google gives, and what the calendar makes of them.
 *
 * ## What is at stake
 *
 * Several Google answers are *branches* rather than failures: a dead sync token
 * means "list everything again", a stale etag means "read it again", a rate
 * limit means "wait". They are the answers the domain acts on, and a change to
 * the transport must not turn them into something else - so each one is pinned
 * here, with the body it came with.
 *
 * The client is a plain one: no retry, no policy, just the answer the test
 * chooses. These are the mappings, not the retry.
 */
@Tag("fast")
class GoogleCalendarEventSourceStatusTest {
    /** A credential that is always there, so the tests are about the transport. */
    private val tokens =
        object : GoogleAccessTokenProvider {
            override suspend fun accessToken(userId: UserId): String = "token"
        }

    /** A source over a client that answers what the test says. */
    private fun source(engine: MockEngine): GoogleCalendarEventSource =
        GoogleCalendarEventSource(
            httpClient =
                HttpClient(engine) {
                    expectSuccess = false
                },
            accessTokens = tokens,
            userId = "user-1",
            importWindow = ImportWindow.DEFAULT,
            clock = Clock.System,
        )

    @Test
    fun `a dead sync token asks for a full resync`() =
        runTest {
            val engine = MockEngine { respond("{}", HttpStatusCode.Gone) }

            val page = source(engine).fetchChanges("cal-1", "token-1")

            assertTrue(page.requiresFullResync, "410 means the stored token is dead")
            assertEquals(emptyList(), page.events)
        }

    @Test
    fun `a stale etag is a transient failure`() =
        runTest {
            val engine = MockEngine { respond("{}", HttpStatusCode.PreconditionFailed) }

            val failure =
                assertFailsWith<CalendarSyncException.TransientSyncException> {
                    source(engine).get("cal-1", GoogleEventId("event-1"))
                }

            assertTrue(failure.message!!.contains("another device"))
        }

    @Test
    fun `a rate limit is a transient failure`() =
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
        }

    @Test
    fun `a refusal is a revoked permission`() =
        runTest {
            val engine =
                MockEngine {
                    respond(
                        """{"error":{"message":"Access forbidden"}}""",
                        HttpStatusCode.Forbidden,
                    )
                }

            assertFailsWith<CalendarSyncException.PermissionRevokedException> {
                source(engine).listCalendars()
            }
        }

    @Test
    fun `a rejected token is a revoked permission`() =
        runTest {
            val engine = MockEngine { respond("{}", HttpStatusCode.Unauthorized) }

            assertFailsWith<CalendarSyncException.PermissionRevokedException> {
                source(engine).listCalendars()
            }
        }

    @Test
    fun `a missing calendar is reported as missing`() =
        runTest {
            val engine = MockEngine { respond("{}", HttpStatusCode.NotFound) }

            assertFailsWith<CalendarSyncException.CalendarNotFoundException> {
                source(engine).get("cal-1", GoogleEventId("event-1"))
            }
        }

    @Test
    fun `a server failure is a transient failure and the answer is kept`() =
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

            assertTrue(
                failure.message!!.contains("Backend Error"),
                "the body of the failure carries the reason and must survive",
            )
        }

    @Test
    fun `an answer the domain has no branch for is a network failure`() =
        runTest {
            val engine = MockEngine { respond("{}", HttpStatusCode.BadRequest) }

            assertFailsWith<CalendarSyncException.NetworkSyncException> {
                source(engine).get("cal-1", GoogleEventId("event-1"))
            }
        }

    @Test
    fun `a listing is read into the calendars of the account`() =
        runTest {
            val engine =
                MockEngine {
                    respond(
                        """[{"id":"cal-1","summary":"Main","primary":true,"accessRole":"owner"}]""",
                        HttpStatusCode.OK,
                    )
                }

            val calendars = source(engine).listCalendars()

            assertEquals(1, calendars.size)
            assertEquals("cal-1", calendars.first().id)
            assertTrue(calendars.first().isPrimary)
        }
}
