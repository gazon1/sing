package com.singularity.todo.core.sync.engine

import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.sync.DeviceIdProvider
import io.github.gazon1.syncengine.contract.HlcTimestamp
import io.github.gazon1.syncengine.contract.PatchOperation
import io.github.gazon1.syncengine.contract.PushOutcome
import io.github.gazon1.syncengine.contract.SyncCursor
import io.github.gazon1.syncengine.contract.SyncEventKind
import io.github.gazon1.syncengine.contract.SyncPatch
import io.github.gazon1.syncengine.contract.SyncScope
import io.github.gazon1.syncengine.contract.SyncScopeLease
import io.github.gazon1.syncengine.contract.SyncScopedPatch
import io.github.gazon1.syncengine.contract.SyncValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The transport that speaks to the server for the published engine.
 *
 * ## What is at stake
 *
 * The engine is the published library: it owns the cycles, the retries and the
 * settlement, and it knows nothing about RPC names, payload keys or the shape of the
 * server's answers. This adapter is the only place where those two worlds meet, so
 * the tests below pin the meeting and not the adapter's internals.
 *
 * Three rules are the whole of it:
 *
 * - the wire stays the application's wire. The RPC names, the payload keys and the
 *   answers are the ones the application's own sync path has always spoken, so the
 *   two paths cannot drift into two dialects of the same protocol;
 * - every patch settles on its own outcome. A partly applied batch is not one
 *   verdict, because one verdict for a partly applied batch reports a delivery
 *   that did not happen and hides one that did;
 * - the request is bound to the session the lease speaks for. A stale lease, and a
 *   session of another account, are both refusals - and a refusal is a request
 *   that never went out.
 */
@Tag("fast")
class SupabaseSyncTransportTest {
    private val scope = SyncScope(ownerId = OWNER, profileId = PROFILE)
    private val lease = FakeLease("lease-1")

    @Test
    fun `a push carries the session's token and the application's own payload`() =
        runTest {
            val rpc =
                FakeRpc(
                    mapOf(
                        "sync_batch_apply" to
                            """{"results":[{"patchId":"patch-1","ok":true,"newVersion":4}]}""",
                    ),
                )
            val transport = transport(rpc, sessionFor(SyncSession(OWNER, TOKEN)))

            val result = transport.push(scope, listOf(titlePatch()), lease)

            val outcome = result.outcomes.single()
            assertEquals(PushOutcome.Accepted("patch-1", 4L), outcome)

            val call = rpc.calls.single()
            assertEquals("sync_batch_apply", call.function)
            assertEquals(TOKEN, call.accessToken)

            val patch =
                call.params["p_patches"]!!
                    .jsonArray
                    .single()
                    .jsonObject
            assertEquals("patch-1", patch["patchId"]!!.jsonPrimitive.content)
            assertEquals("task", patch["entityType"]!!.jsonPrimitive.content)
            assertEquals("task-1", patch["entityId"]!!.jsonPrimitive.content)
            assertEquals(PROFILE, patch["profileId"]!!.jsonPrimitive.content)
            val clock = patch["hlc"]!!.jsonObject
            assertEquals("1000", clock["p"]!!.jsonPrimitive.content)
            assertEquals("1", clock["c"]!!.jsonPrimitive.content)
            assertEquals("node-1", clock["n"]!!.jsonPrimitive.content)
            val op = patch["ops"]!!.jsonArray.single().jsonObject
            assertEquals("title", op["field"]!!.jsonPrimitive.content)
            assertEquals("set", op["op"]!!.jsonPrimitive.content)
            assertEquals("buy milk", op["value"]!!.jsonPrimitive.content)
        }

    @Test
    fun `a lost race is a conflict and not an acceptance`() =
        runTest {
            val rpc =
                FakeRpc(
                    mapOf(
                        "sync_batch_apply" to
                            """{"results":[{"patchId":"patch-1","ok":true,"lost":true,"newVersion":9}]}""",
                    ),
                )
            val transport = transport(rpc, sessionFor(SyncSession(OWNER, TOKEN)))

            val result = transport.push(scope, listOf(titlePatch()), lease)

            assertEquals(PushOutcome.Conflict("patch-1", 9L), result.outcomes.single())
        }

    @Test
    fun `a batch settles patch by patch`() =
        runTest {
            val rpc =
                FakeRpc(
                    mapOf(
                        "sync_batch_apply" to
                            """{"results":[
                                {"patchId":"patch-1","ok":true,"newVersion":2},
                                {"patchId":"patch-2","ok":false,"error":"shadow_mismatch"},
                                {"patchId":"patch-3","ok":false,"error":"something_unheard_of"}
                            ]}""",
                    ),
                )
            val transport = transport(rpc, sessionFor(SyncSession(OWNER, TOKEN)))

            val result =
                transport.push(
                    scope,
                    listOf(titlePatch("patch-1"), titlePatch("patch-2"), titlePatch("patch-3")),
                    lease,
                )

            assertEquals(
                listOf(
                    PushOutcome.Accepted("patch-1", 2L),
                    PushOutcome.TerminalRejected("patch-2", "shadow_mismatch"),
                    PushOutcome.RetryableFailure("patch-3", "something_unheard_of"),
                ),
                result.outcomes,
            )
        }

    @Test
    fun `patch requests and results must match one to one`() =
        runTest {
            val requested = listOf("patch-1", "patch-2")
            val invalidBatches =
                listOf(
                    requested to listOf("patch-1"),
                    requested to listOf("patch-1", "patch-2", "patch-2"),
                    requested to listOf("patch-1", "patch-unrequested"),
                    listOf("patch-1", "patch-1") to listOf("patch-1"),
                )
            for ((requestIds, ids) in invalidBatches) {
                val patches = requestIds.map { titlePatch(it) }
                val results = ids.joinToString(",") { id -> """{"patchId":"$id","ok":true,"newVersion":2}""" }
                val rpc = FakeRpc(mapOf("sync_batch_apply" to """{"results":[$results]}"""))
                val transport = transport(rpc, sessionFor(SyncSession(OWNER, TOKEN)))

                val failure =
                    assertFailsWith<AppError.Network>("request IDs $requestIds, response IDs $ids") {
                        transport.push(scope, patches, lease)
                    }
                assertEquals("sync.malformed_response", failure.code)
                assertEquals(1, rpc.calls.size)
            }
        }

    @Test
    fun `a refused batch is a failure and not a batch of zero results`() =
        runTest {
            val rpc =
                FakeRpc(
                    mapOf(
                        "sync_batch_apply" to
                            """{"rejected":true,"error":"update_required","updateRequired":true}""",
                    ),
                )
            val transport = transport(rpc, sessionFor(SyncSession(OWNER, TOKEN)))

            assertFailsWith<AppError> {
                transport.push(scope, listOf(titlePatch()), lease)
            }
        }

    @Test
    fun `a stale lease sends nothing`() =
        runTest {
            val rpc = FakeRpc(emptyMap())
            val transport = transport(rpc, sessionFor(null))

            assertFailsWith<StaleScopeLeaseException> {
                transport.push(scope, listOf(titlePatch()), lease)
            }
            assertTrue(rpc.calls.isEmpty())
        }

    @Test
    fun `a session of another account is refused and nothing is sent`() =
        runTest {
            val rpc = FakeRpc(emptyMap())
            val transport = transport(rpc, sessionFor(SyncSession("another-owner", TOKEN)))

            assertFailsWith<StaleScopeLeaseException> {
                transport.push(scope, listOf(titlePatch()), lease)
            }
            assertTrue(rpc.calls.isEmpty())
        }

    @Test
    fun `a request that failed is a failure and not a delivery`() =
        runTest {
            val rpc = FailingRpc()
            val transport = transport(rpc, sessionFor(SyncSession(OWNER, TOKEN)))

            // The transport does not invent an outcome for a request that may or
            // may not have arrived. It throws, and the engine turns the failure
            // into a delivery-unknown outcome per patch - which is the truth
            // about a request whose answer never came.
            assertFailsWith<AppError> {
                transport.push(scope, listOf(titlePatch()), lease)
            }
        }

    @Test
    fun `an answer that cannot be read is a failure and not a delivery`() =
        runTest {
            val rpc = FakeRpc(mapOf("sync_batch_apply" to "not json at all"))
            val transport = transport(rpc, sessionFor(SyncSession(OWNER, TOKEN)))

            assertFailsWith<AppError> {
                transport.push(scope, listOf(titlePatch()), lease)
            }
        }

    @Test
    fun `both request paths propagate cancellation and fatal errors`() =
        runTest {
            val cancelled = CancellationException("cancelled while awaiting the response")
            val fatal = AssertionError("fatal request failure")
            for (failure in listOf(cancelled, fatal)) {
                val transport = transport(FailingRpc(failure), sessionFor(SyncSession(OWNER, TOKEN)))

                assertSame(failure, assertFailsWith<Throwable> { transport.push(scope, listOf(titlePatch()), lease) })
                assertSame(failure, assertFailsWith<Throwable> { transport.pull(null, 50, lease) })
            }
        }

    @Test
    fun `a pull reads the page and the cursor it may advance to`() =
        runTest {
            val rpc =
                FakeRpc(
                    mapOf(
                        "sync_events_since" to
                            """{"events":[{
                                "serverLsn":41,"entityId":"task-1","entityType":"task",
                                "eventType":"updated","createdAt":1000,
                                "data":{"title":"buy milk","serverVersion":7}
                            }],"nextLsn":42,"hasMore":false}""",
                    ),
                )
            val transport = transport(rpc, sessionFor(SyncSession(OWNER, TOKEN)))

            val page = transport.pull(null, 50, lease)

            val event = page.events.single()
            assertEquals("41", event.eventId)
            assertEquals("task", event.documentType)
            assertEquals("task-1", event.documentId)
            assertEquals(7L, event.version)
            assertEquals(SyncValue.ObjectValue(mapOf("title" to SyncValue.Text("buy milk"))), event.payload)
            assertEquals(SyncEventKind.UPDATED, event.kind)
            assertEquals("42", page.nextCursor?.value)
            assertTrue(!page.hasMore)

            val call = rpc.calls.single()
            assertEquals("sync_events_since", call.function)
            assertEquals("0", call.params["p_since_lsn"]!!.jsonPrimitive.content)
            assertEquals("50", call.params["p_limit"]!!.jsonPrimitive.content)
        }

    @Test
    fun `a stated but invalid revision fails the page`() =
        runTest {
            val rpc =
                FakeRpc(
                    mapOf(
                        "sync_events_since" to
                            """{"events":[{"serverLsn":41,"entityId":"task-1","entityType":"task",
                            "eventType":"updated","createdAt":1000,
                            "data":{"title":"buy milk","serverVersion":"unreadable"}}],"nextLsn":41,"hasMore":false}""",
                    ),
                )
            val transport = transport(rpc, sessionFor(SyncSession(OWNER, TOKEN)))

            val failure = assertFailsWith<AppError.Network> { transport.pull(null, 50, lease) }
            assertEquals("sync.malformed_response", failure.code)
            assertTrue(failure.message.orEmpty().contains("invalid document revision"))
        }

    @Test
    fun `a page that advances nothing carries no cursor`() =
        runTest {
            val rpc =
                FakeRpc(
                    mapOf(
                        "sync_events_since" to
                            """{"events":[{
                                "serverLsn":41,"entityId":"task-1","entityType":"task",
                                "eventType":"updated","createdAt":1000,"data":{}
                            }],"nextLsn":41,"hasMore":false}""",
                    ),
                )
            val transport = transport(rpc, sessionFor(SyncSession(OWNER, TOKEN)))

            // The pull asks from the position the event carries, so the page does
            // not advance it. The engine validates that page and holds the cursor;
            // the transport reports it as what it is - a page that advanced nothing.
            val page = transport.pull(SyncCursor("41"), 50, lease)

            assertNull(page.nextCursor)
            assertEquals(
                "41",
                rpc.calls
                    .single()
                    .params["p_since_lsn"]!!
                    .jsonPrimitive.content,
            )
        }

    @Test
    fun `a violation travels as an event this build cannot read`() =
        runTest {
            val rpc =
                FakeRpc(
                    mapOf(
                        "sync_events_since" to
                            """{"events":[{
                                "serverLsn":41,"entityId":"entry-1","entityType":"calendar_entry",
                                "eventType":"updated","serverTs":1000,"data":{}
                            }],"nextLsn":42,"hasMore":false}""",
                    ),
                )
            val transport = transport(rpc, sessionFor(SyncSession(OWNER, TOKEN)))

            val page = transport.pull(null, 50, lease)

            val event = page.events.single()
            assertEquals(SyncEventKind.UNKNOWN, event.kind)
            assertEquals("41", event.eventId)
        }

    @Test
    fun `an empty page advances nothing`() =
        runTest {
            val rpc =
                FakeRpc(
                    mapOf(
                        "sync_events_since" to
                            """{"events":[],"nextLsn":0,"hasMore":false}""",
                    ),
                )
            val transport = transport(rpc, sessionFor(SyncSession(OWNER, TOKEN)))

            val page = transport.pull(null, 50, lease)

            assertTrue(page.events.isEmpty())
            assertNull(page.nextCursor)
        }

    // ── the fakes ──────────────────────────────────────────────────────────

    private fun transport(
        rpc: SyncSessionRpc,
        sessions: SyncSessionSource,
    ) = SupabaseSyncTransport(
        rpc = rpc,
        sessions = sessions,
        deviceIdProvider = FakeDeviceId("device-1"),
    )

    private fun sessionFor(session: SyncSession?): SyncSessionSource =
        object : SyncSessionSource {
            override suspend fun capture(lease: SyncScopeLease): SyncSession? = session
        }

    private fun titlePatch(patchId: String = "patch-1"): SyncScopedPatch =
        SyncScopedPatch(
            scope = scope,
            patch =
                SyncPatch(
                    patchId = patchId,
                    documentType = "task",
                    documentId = "task-1",
                    baseVersion = 3L,
                    operations = listOf(PatchOperation.Set("title", SyncValue.Text("buy milk"))),
                    timestamp =
                        HlcTimestamp(
                            physicalTimeMillis = 1000L,
                            logicalCounter = 1,
                            nodeId = "node-1",
                        ),
                ),
        )

    private class FakeLease(private val token: String) : SyncScopeLease {
        override fun equals(other: Any?): Boolean = other is FakeLease && other.token == token

        override fun hashCode(): Int = token.hashCode()
    }

    private class FakeRpc(private val answers: Map<String, String>) : SyncSessionRpc {
        data class Call(val function: String, val params: JsonObject, val accessToken: String)

        val calls = mutableListOf<Call>()

        override suspend fun call(
            function: String,
            params: JsonObject,
            accessToken: String,
        ): String {
            calls += Call(function, params, accessToken)
            return answers[function] ?: error("the fake has no answer for $function")
        }
    }

    /** The RPC that never answers: the request may or may not have arrived. */
    private class FailingRpc(
        private val failure: Throwable =
            AppError.Network(
                "The request did not arrive.",
                code = "sync.transport_failed",
            ),
    ) : SyncSessionRpc {
        override suspend fun call(
            function: String,
            params: JsonObject,
            accessToken: String,
        ): String = throw failure
    }

    private class FakeDeviceId(private val id: String) : DeviceIdProvider {
        override suspend fun getOrInitDeviceId(): String = id
    }

    private companion object {
        const val OWNER: String = "owner-1"
        const val PROFILE: String = "profile-1"
        const val TOKEN: String = "access-token-1"
    }
}
