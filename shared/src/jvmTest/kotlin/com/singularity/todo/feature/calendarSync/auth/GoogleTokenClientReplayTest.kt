package com.singularity.todo.feature.calendarSync.auth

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

/**
 * The OAuth endpoint, exercised against a client whose answers the test chooses.
 *
 * ## What is at stake
 *
 * The three calls here are the ones that must never be replayed: the exchange
 * redeems a code, the refresh mints a credential, the revoke cancels a grant.
 * A replayed exchange is a second grant, and a replayed revoke is a second
 * cancellation of a token that is already dead.
 *
 * The client in these tests is a plain one - the OAuth client carries no retry
 * policy at all - and the count is the point: one request, whatever the
 * endpoint answers.
 */
@Tag("fast")
class GoogleTokenClientReplayTest {
    /** A client that answers what the test says and retries nothing. */
    private fun client(engine: MockEngine): HttpClient =
        HttpClient(engine) {
            expectSuccess = false
        }

    private fun tokenClient(engine: MockEngine) = GoogleTokenClient(client(engine), clientId = "client-1")

    @Test
    fun `an exchange is sent once`() =
        runTest {
            val engine =
                MockEngine {
                    respond(
                        """{"access_token":"at","refresh_token":"rt","expires_in":3599}""",
                        HttpStatusCode.OK,
                    )
                }

            val credentials = tokenClient(engine).exchangeCode("code", "http://localhost")

            assertEquals("at", credentials.accessToken)
            assertEquals(1, engine.requestHistory.size, "a replayed exchange is a second grant")
        }

    @Test
    fun `an exchange that fails is not sent again`() =
        runTest {
            val engine = MockEngine { respond("{}", HttpStatusCode.InternalServerError) }

            assertFailsWith<CalendarSyncException.TransientSyncException> {
                tokenClient(engine).exchangeCode("code", "http://localhost")
            }
            assertEquals(1, engine.requestHistory.size, "a failed exchange is not replayed")
        }

    @Test
    fun `a refresh is sent once`() =
        runTest {
            val engine =
                MockEngine {
                    respond(
                        """{"access_token":"at2","expires_in":3599}""",
                        HttpStatusCode.OK,
                    )
                }

            val credentials = tokenClient(engine).refresh("rt")

            assertEquals("at2", credentials.accessToken)
            assertEquals("rt", credentials.refreshToken, "the refresh token is carried over")
            assertEquals(1, engine.requestHistory.size, "a replayed refresh is a second credential")
        }

    @Test
    fun `a refresh that fails is not sent again`() =
        runTest {
            val engine = MockEngine { respond("{}", HttpStatusCode.InternalServerError) }

            assertFailsWith<CalendarSyncException.TransientSyncException> {
                tokenClient(engine).refresh("rt")
            }
            assertEquals(1, engine.requestHistory.size, "a failed refresh is not replayed")
        }

    @Test
    fun `a revocation is sent once`() =
        runTest {
            val engine = MockEngine { respond("", HttpStatusCode.OK) }

            tokenClient(engine).revoke("rt")

            assertEquals(1, engine.requestHistory.size, "a replayed revocation is a second cancellation")
        }

    @Test
    fun `a revocation that fails is not sent again`() =
        runTest {
            val engine = MockEngine { respond("{}", HttpStatusCode.InternalServerError) }

            assertFailsWith<GoogleAuthorizationException> {
                tokenClient(engine).revoke("rt")
            }
            assertEquals(1, engine.requestHistory.size, "a failed revocation is not replayed")
        }

    @Test
    fun `a revoked grant is a revoked permission and is not sent again`() =
        runTest {
            val engine =
                MockEngine {
                    respond(
                        """{"error":"invalid_grant","error_description":"Bad"}""",
                        HttpStatusCode.BadRequest,
                    )
                }

            assertFailsWith<CalendarSyncException.PermissionRevokedException> {
                tokenClient(engine).exchangeCode("code", "http://localhost")
            }
            assertEquals(1, engine.requestHistory.size, "a dead grant is not worth a second try")
        }
}
