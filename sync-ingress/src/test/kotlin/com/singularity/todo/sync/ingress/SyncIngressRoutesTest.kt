package com.singularity.todo.sync.ingress

import com.singularity.todo.core.sync.binary.SyncBinaryPaths
import com.singularity.todo.sync.proto.v1.FieldOperation
import com.singularity.todo.sync.proto.v1.HealthResponse
import com.singularity.todo.sync.proto.v1.Hlc
import com.singularity.todo.sync.proto.v1.Patch
import com.singularity.todo.sync.proto.v1.PushRequest
import com.singularity.todo.sync.proto.v1.PushResponse
import com.singularity.todo.sync.proto.v1.SetOperation
import com.singularity.todo.sync.proto.v1.Value
import com.singularity.todo.sync.proto.v1.ValueList
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The routes, over HTTP.
 *
 * ## What is being checked
 *
 * That the door behaves: a request without credentials is refused before the
 * body is read, a request with credentials reaches the codec, and the answer
 * comes back as the contract's bytes.
 *
 * The codec's own behaviour is checked by the contract test; what is checked
 * here is the part that only exists at this layer - the status codes and the
 * content type.
 */
@Tag("fast")
class SyncIngressRoutesTest {
    @Test
    fun `a request without credentials is refused`() =
        testApplication {
            val backend = RecordingBackend()
            application { syncIngressRoutes(SyncIngressCodec(backend)) }

            val response = client.post(SyncBinaryPaths.PUSH) { setBody(ByteArray(0)) }

            assertEquals(HttpStatusCode.Unauthorized, response.status)
            assertEquals(0, backend.calls.size)
        }

    @Test
    fun `a push answers with the contract's bytes`() =
        testApplication {
            val backend = RecordingBackend()
            application { syncIngressRoutes(SyncIngressCodec(backend)) }

            val response =
                client.post(SyncBinaryPaths.PUSH) {
                    header(HttpHeaders.Authorization, AUTHORIZATION)
                    setBody(ByteArray(0))
                }

            assertEquals(HttpStatusCode.OK, response.status)
            val answer = PushResponse.ADAPTER.decode(response.bodyAsBytes())
            assertEquals(1, answer.results.size)
            assertEquals("patch-1", answer.results.single().patch_id)
        }

    @Test
    fun `the health answer names the account the server sees`() =
        testApplication {
            application { syncIngressRoutes(SyncIngressCodec(RecordingBackend())) }

            val response =
                client.post(SyncBinaryPaths.HEALTH) {
                    header(HttpHeaders.Authorization, AUTHORIZATION)
                    setBody(ByteArray(0))
                }

            assertEquals(HttpStatusCode.OK, response.status)
            val answer = HealthResponse.ADAPTER.decode(response.bodyAsBytes())
            assertTrue(answer.ok)
            assertEquals(OWNER, answer.owner_id)
        }

    @Test
    fun `the caller's own credentials reach the backend unchanged`() =
        testApplication {
            val backend = RecordingBackend()
            application { syncIngressRoutes(SyncIngressCodec(backend)) }

            client.post(SyncBinaryPaths.PUSH) {
                header(HttpHeaders.Authorization, AUTHORIZATION)
                setBody(ByteArray(0))
            }

            // The header goes to the database VERBATIM: the same string, byte
            // for byte. An ingress that read the token and re-issued one would
            // be deciding who the caller is - and it cannot.
            assertEquals(AUTHORIZATION, backend.authorizations.single())
        }

    @Test
    fun `a backend that refuses answers with the status it named`() =
        testApplication {
            application {
                syncIngressRoutes(
                    SyncIngressCodec(
                        FailingBackend(
                            SyncIngressFailure.of(status = 503, code = SyncIngressCode.BACKEND_REFUSED),
                        ),
                    ),
                )
            }

            val response =
                client.post(SyncBinaryPaths.PUSH) {
                    header(HttpHeaders.Authorization, AUTHORIZATION)
                    setBody(ByteArray(0))
                }

            assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
        }

    @Test
    fun `a backend that fails in an unnamed way answers 502`() =
        testApplication {
            application {
                syncIngressRoutes(
                    SyncIngressCodec(FailingBackend(RuntimeException("the database is gone"))),
                )
            }

            val response =
                client.post(SyncBinaryPaths.PUSH) {
                    header(HttpHeaders.Authorization, AUTHORIZATION)
                    setBody(ByteArray(0))
                }

            assertEquals(HttpStatusCode.BadGateway, response.status)
        }

    @Test
    fun `a cancelled request is not answered with a success`() =
        testApplication {
            application {
                syncIngressRoutes(
                    SyncIngressCodec(FailingBackend(CancellationException("the caller left"))),
                )
            }

            val response =
                client.post(SyncBinaryPaths.PUSH) {
                    header(HttpHeaders.Authorization, AUTHORIZATION)
                    setBody(ByteArray(0))
                }

            // A cancelled request is not a bad request and not an answer: the
            // coroutine must end the way it was told to end, and the caller must
            // not be told that the patch was applied. The route rethrows the
            // cancellation instead of naming a status of its own, so what the
            // caller sees is the server's default failure - never a success.
            assertTrue(
                response.status.value !in 200..299,
                "a cancelled request must not look like an applied one",
            )
        }

    @Test
    fun `a request with a value the contract cannot carry is refused, and nothing is applied`() =
        testApplication {
            val backend = RecordingBackend()
            application { syncIngressRoutes(SyncIngressCodec(backend)) }

            // An array with an element that is not there at all. The
            // contract cannot turn that into JSON without inventing a null,
            // and a null would be a different document - so the request is
            // refused, and the database is not asked anything about it.
            val body =
                PushRequest.ADAPTER.encode(
                    PushRequest(
                        device_id = "device-1",
                        profile_id = "profile-1",
                        patches =
                            listOf(
                                Patch(
                                    patch_id = "patch-1",
                                    entity_id = "task-1",
                                    entity_type = "task",
                                    ops =
                                        listOf(
                                            FieldOperation(
                                                field_name = "title",
                                                set_operation =
                                                    SetOperation(
                                                        field_value =
                                                            Value(
                                                                list_value =
                                                                    ValueList(
                                                                        values = listOf(Value()),
                                                                    ),
                                                            ),
                                                    ),
                                            ),
                                        ),
                                ),
                            ),
                    ),
                )

            val response =
                client.post(SyncBinaryPaths.PUSH) {
                    header(HttpHeaders.Authorization, AUTHORIZATION)
                    setBody(body)
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals(
                0,
                backend.calls.size,
                "the request reached the database before it was refused",
            )
            // The answer is a code and nothing else. The text of the
            // exception that refused the value is the server's own business:
            // it says what the value looked like, and the caller is not the
            // one who needs to read it back.
            val answer = response.bodyAsBytes()
            assertRefusalCarriesOnlyACode(answer.decodeToString(), SyncIngressCode.MALFORMED_VALUE)
        }

    @Test
    fun `a body within the limit is read and applied`() =
        testApplication {
            val backend = RecordingBackend()
            application { syncIngressRoutes(SyncIngressCodec(backend)) }

            val response =
                client.post(SyncBinaryPaths.PUSH) {
                    header(HttpHeaders.Authorization, AUTHORIZATION)
                    setBody(pushRequestWithADocumentOf(WITHIN_LIMIT_BYTES))
                }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(1, backend.calls.size)
        }

    @Test
    fun `the door's own refusals are answered with a code and nothing else`() =
        testApplication {
            val backend = RecordingBackend()
            application { syncIngressRoutes(SyncIngressCodec(backend)) }

            // Everything the ingress says to a caller goes over the wire, so
            // what it says is a code from its own list - never a sentence it
            // wrote by hand, and never the text of an exception.
            val unauthorized =
                client.post(SyncBinaryPaths.PUSH) {
                    setBody(ByteArray(0))
                }

            assertEquals(HttpStatusCode.Unauthorized, unauthorized.status)
            assertRefusalCarriesOnlyACode(
                unauthorized.bodyAsBytes().decodeToString(),
                SyncIngressCode.UNAUTHORIZED,
            )

            val tooLarge =
                client.post(SyncBinaryPaths.PUSH) {
                    header(HttpHeaders.Authorization, AUTHORIZATION)
                    setBody(ByteArray(MAX_REQUEST_BODY_BYTES + 1) { 7 })
                }

            assertEquals(HttpStatusCode.PayloadTooLarge, tooLarge.status)
            assertRefusalCarriesOnlyACode(
                tooLarge.bodyAsBytes().decodeToString(),
                SyncIngressCode.BODY_TOO_LARGE,
            )
        }

    @Test
    fun `the backend's failures are answered with a code and nothing else`() =
        testApplication {
            application {
                syncIngressRoutes(
                    SyncIngressCodec(
                        FailingBackend(
                            SyncIngressFailure.of(status = 503, code = SyncIngressCode.BACKEND_REFUSED),
                        ),
                    ),
                )
            }

            // The status says what the backend refused; the body says only
            // that it refused. Nothing about the inside of the database goes
            // out with the answer.
            val refused =
                client.post(SyncBinaryPaths.PUSH) {
                    header(HttpHeaders.Authorization, AUTHORIZATION)
                    setBody(ByteArray(0))
                }

            assertEquals(HttpStatusCode.ServiceUnavailable, refused.status)
            assertRefusalCarriesOnlyACode(
                refused.bodyAsBytes().decodeToString(),
                SyncIngressCode.BACKEND_REFUSED,
            )
        }

    @Test
    fun `the answer never carries the text of the failure that caused it`() =
        testApplication {
            application {
                syncIngressRoutes(
                    SyncIngressCodec(
                        // The message of a failure says whatever the failure
                        // happened to say: a connection string, a host name, a
                        // password. It is the server's own business, and the
                        // caller is not the one who needs to read it back.
                        FailingBackend(
                            RuntimeException(
                                "postgres://sync:hunter2@db.internal:5432/sing is unreachable",
                            ),
                        ),
                    ),
                )
            }

            val response =
                client.post(SyncBinaryPaths.PUSH) {
                    header(HttpHeaders.Authorization, AUTHORIZATION)
                    setBody(ByteArray(0))
                }

            assertEquals(HttpStatusCode.BadGateway, response.status)
            val body = response.bodyAsBytes().decodeToString()
            assertRefusalCarriesOnlyACode(body, SyncIngressCode.BACKEND_FAILED)
            assertFalse(
                body.contains("hunter2") || body.contains("db.internal"),
                "the answer must not carry the backend's own words",
            )
        }

    @Test
    fun `a backend answer that is not an answer this endpoint gives is refused with a code`() =
        testApplication {
            application { syncIngressRoutes(SyncIngressCodec(GarbageBackend())) }

            val response =
                client.post(SyncBinaryPaths.PUSH) {
                    header(HttpHeaders.Authorization, AUTHORIZATION)
                    setBody(ByteArray(0))
                }

            // The answer arrived and is not an answer this endpoint gives: the
            // ingress did its job and the thing behind it did not, so the
            // status is 502 - and the body is a code, not the answer itself.
            assertEquals(HttpStatusCode.BadGateway, response.status)
            val body = response.bodyAsBytes().decodeToString()
            assertRefusalCarriesOnlyACode(body, SyncIngressCode.MALFORMED_ANSWER)
            assertFalse(
                body.contains("not json"),
                "the answer must not carry the backend's own words",
            )
        }

    @Test
    fun `every refusal of every endpoint is a code from the ingress's own list`() =
        testApplication {
            application {
                syncIngressRoutes(
                    SyncIngressCodec(FailingBackend(RuntimeException("the database is gone"))),
                )
            }

            // Every answer the ingress gives goes over the wire, so every one
            // of them is inside the vocabulary - whatever raised it, and
            // whichever endpoint asked. A refusal that carried a sentence, or
            // a code the ingress does not speak, would end the guarantee for
            // all of them at once.
            listOf(
                SyncBinaryPaths.PUSH,
                SyncBinaryPaths.PULL,
                SyncBinaryPaths.SNAPSHOT,
                SyncBinaryPaths.HEALTH,
            ).forEach { path ->
                val response =
                    client.post(path) {
                        header(HttpHeaders.Authorization, AUTHORIZATION)
                        setBody(ByteArray(0))
                    }

                val body = response.bodyAsBytes().decodeToString().trim()
                assertTrue(
                    body in SyncIngressCode.ALL,
                    "the answer of $path must carry a code the ingress may speak, but was: $body",
                )
            }
        }

    @Test
    fun `a patch that names a document type this build does not know is refused, and the database is not asked`() =
        testApplication {
            val backend = RecordingBackend()
            application { syncIngressRoutes(SyncIngressCodec(backend)) }

            // The type names a table on the server. A type this build does
            // not know is the CALLER's mistake - the request is refused
            // before anything is asked about it, and the refusal is 400, not
            // the 502 that would say "the backend failed".
            val response =
                client.post(SyncBinaryPaths.PUSH) {
                    header(HttpHeaders.Authorization, AUTHORIZATION)
                    setBody(pushRequest(patch(entityType = "a-type-this-build-does-not-know")))
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals(0, backend.calls.size, "the request reached the database before it was refused")
            val answer = response.bodyAsBytes()
            assertNotAnAppliedAnswer(answer)
            assertRefusalCarriesOnlyACode(answer.decodeToString(), SyncIngressCode.UNKNOWN_DOCUMENT_TYPE)
            assertFalse(
                answer.decodeToString().contains("a-type-this-build-does-not-know"),
                "the answer must not carry the caller's own value back",
            )
        }

    @Test
    fun `a patch that names a field but no operation is refused, and the database is not asked`() =
        testApplication {
            val backend = RecordingBackend()
            application { syncIngressRoutes(SyncIngressCodec(backend)) }

            // The contract's oneof says which kind of operation this is, and
            // an operation that says none of them is not an operation: the
            // request is the caller's mistake, and it is refused as one.
            val response =
                client.post(SyncBinaryPaths.PUSH) {
                    header(HttpHeaders.Authorization, AUTHORIZATION)
                    setBody(pushRequest(patch(ops = listOf(FieldOperation(field_name = "title")))))
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals(0, backend.calls.size, "the request reached the database before it was refused")
            val answer = response.bodyAsBytes()
            assertNotAnAppliedAnswer(answer)
            assertRefusalCarriesOnlyACode(answer.decodeToString(), SyncIngressCode.MALFORMED_OPERATION)
            assertFalse(
                answer.decodeToString().contains("title"),
                "the answer must not carry the field the caller named",
            )
        }

    @Test
    fun `a patch without a logical clock is refused, and the database is not asked`() =
        testApplication {
            val backend = RecordingBackend()
            application { syncIngressRoutes(SyncIngressCodec(backend)) }

            // A patch without a clock cannot be merged, and the builder says
            // so - the caller is told, and the database is not asked to apply
            // a patch that was never going to be applied.
            val response =
                client.post(SyncBinaryPaths.PUSH) {
                    header(HttpHeaders.Authorization, AUTHORIZATION)
                    setBody(pushRequest(patch(hlc = null)))
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals(0, backend.calls.size, "the request reached the database before it was refused")
            val answer = response.bodyAsBytes()
            assertNotAnAppliedAnswer(answer)
            assertRefusalCarriesOnlyACode(answer.decodeToString(), SyncIngressCode.PATCH_WITHOUT_CLOCK)
            assertFalse(
                answer.decodeToString().contains("patch-1"),
                "the answer must not carry the patch id the caller sent",
            )
        }

    @Test
    fun `a body over the limit is refused with 413, and the database is not asked`() =
        testApplication {
            val backend = RecordingBackend()
            application { syncIngressRoutes(SyncIngressCodec(backend)) }

            val response =
                client.post(SyncBinaryPaths.PUSH) {
                    header(HttpHeaders.Authorization, AUTHORIZATION)
                    setBody(ByteArray(MAX_REQUEST_BODY_BYTES + 1) { 7 })
                }

            assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
            assertEquals(
                0,
                backend.calls.size,
                "the body was refused, and the database was still asked to apply it",
            )
        }

    @Test
    fun `a body over the limit is refused even when it declares no length`() =
        testApplication {
            val backend = RecordingBackend()
            application { syncIngressRoutes(SyncIngressCodec(backend)) }

            // A body sent as a stream has no Content-Length: the server learns
            // its size only by reading it. A limit that trusted the header
            // would let this one through, so the bytes that were really read
            // are counted as well.
            val response =
                client.post(SyncBinaryPaths.PUSH) {
                    header(HttpHeaders.Authorization, AUTHORIZATION)
                    setBody(ByteReadChannel(ByteArray(MAX_REQUEST_BODY_BYTES + 1) { 7 }))
                }

            assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
            assertEquals(
                0,
                backend.calls.size,
                "the body was refused, and the database was still asked to apply it",
            )
        }

    @Test
    fun `a body over the limit is refused before the credentials are used`() =
        testApplication {
            val backend = RecordingBackend()
            application { syncIngressRoutes(SyncIngressCodec(backend)) }

            // A request with no credentials is refused before the body is read
            // at all - and that stays true when the body is too large: the
            // refusal is 401, because the caller never got as far as the size.
            val response =
                client.post(SyncBinaryPaths.PUSH) {
                    setBody(ByteArray(MAX_REQUEST_BODY_BYTES + 1) { 7 })
                }

            assertEquals(HttpStatusCode.Unauthorized, response.status)
            assertEquals(0, backend.calls.size)
        }

    /**
     * The backend, and the record of what it was asked.
     */
    private class RecordingBackend : AuthenticatedSyncRpc {
        val calls = mutableListOf<String>()

        /** The credentials the backend was given, one per call. */
        val authorizations = mutableListOf<String>()

        override suspend fun call(
            function: String,
            params: JsonObject,
            authorization: String,
        ): String {
            calls += function
            authorizations += authorization
            return when (function) {
                "sync_batch_apply" -> {
                    """
                    {"results":[{"patchId":"patch-1","ok":true,"newVersion":7}]}
                    """.trimIndent()
                }

                "sync_health" -> {
                    """
                    {"ok":true,"ownerId":"$OWNER","serverTs":1700000000000}
                    """.trimIndent()
                }

                else -> {
                    error("The backend has no answer for " + function)
                }
            }
        }
    }

    private companion object {
        const val AUTHORIZATION = "Bearer the-callers-own-token"
        const val OWNER = "11111111-1111-1111-1111-111111111111"

        /** A body that is inside the limit, and big enough to be a real one. */
        const val WITHIN_LIMIT_BYTES = 64 * 1024
    }

    /**
     * A push request whose one document is [size] bytes long.
     *
     * A real message, not a bag of bytes: the size limit is about how much the
     * ingress is willing to read, and a body that cannot be decoded would be
     * refused for a different reason and would prove nothing.
     */
    private fun pushRequestWithADocumentOf(size: Int): ByteArray =
        PushRequest.ADAPTER.encode(
            PushRequest(
                device_id = "device-1",
                profile_id = "profile-1",
                patches =
                    listOf(
                        Patch(
                            patch_id = "patch-1",
                            entity_id = "task-1",
                            entity_type = "task",
                            hlc = Hlc(physical = 1_700_000_000_000L, counter = 0, node = "device-1"),
                            ops =
                                listOf(
                                    FieldOperation(
                                        field_name = "title",
                                        set_operation =
                                            SetOperation(
                                                field_value =
                                                    Value(
                                                        string_value = "x".repeat(size),
                                                    ),
                                            ),
                                    ),
                                ),
                        ),
                    ),
            ),
        )

    /**
     * A push request of one patch, as the contract's bytes.
     *
     * A real message, so that what is refused is the request and not the
     * body: a body that could not be decoded would be refused for a
     * different reason and would prove nothing.
     */
    private fun pushRequest(patch: Patch): ByteArray =
        PushRequest.ADAPTER.encode(
            PushRequest(
                device_id = "device-1",
                profile_id = "profile-1",
                patches = listOf(patch),
            ),
        )

    /** A patch with a clock and one operation, and whatever else the case needs. */
    private fun patch(
        entityType: String = "task",
        hlc: Hlc? = Hlc(physical = 1_700_000_000_000L, counter = 0, node = "device-1"),
        ops: List<FieldOperation> =
            listOf(
                FieldOperation(
                    field_name = "title",
                    set_operation = SetOperation(field_value = Value(string_value = "a title")),
                ),
            ),
    ): Patch =
        Patch(
            patch_id = "patch-1",
            entity_id = "task-1",
            entity_type = entityType,
            hlc = hlc,
            ops = ops,
        )

    /**
     * That the answer is not a push that was applied.
     *
     * A refusal is a plain-text answer, not a Protobuf one: the caller must
     * not be able to read the refusal as a successful push.
     */
    private fun assertNotAnAppliedAnswer(bytes: ByteArray) {
        val answer = runCatching { PushResponse.ADAPTER.decode(bytes) }.getOrNull()
        assertTrue(
            answer == null || answer.results.isEmpty(),
            "the answer must not read as an applied patch",
        )
    }

    /**
     * That the refusal says a code and nothing else.
     *
     * The answer to a refused request is a CODE from the ingress's own
     * vocabulary - never the text of an exception, which says whatever the
     * failure happened to say: a document type, a field name, a patch id, a
     * number the caller sent. The code is what the caller may act on, and
     * the reason behind it stays in the ingress.
     */
    private fun assertRefusalCarriesOnlyACode(
        body: String,
        code: String,
    ) {
        assertEquals(code, body.trim(), "the refusal must say exactly one code")
        assertTrue(
            body.trim() in SyncIngressCode.ALL,
            "the refusal must carry a code the ingress may speak, but was: $body",
        )
    }

    /**
     * A backend that fails the way the thing behind it fails.
     *
     * The failure it raises is the one the production backend raises: a named
     * status when it knows one, and an unnamed failure when it does not.
     */
    private class FailingBackend(private val failure: Throwable) : AuthenticatedSyncRpc {
        override suspend fun call(
            function: String,
            params: JsonObject,
            authorization: String,
        ): String = throw failure
    }

    /**
     * A backend whose answer is not an answer this endpoint gives.
     */
    private class GarbageBackend : AuthenticatedSyncRpc {
        override suspend fun call(
            function: String,
            params: JsonObject,
            authorization: String,
        ): String = "not json at all"
    }
}
