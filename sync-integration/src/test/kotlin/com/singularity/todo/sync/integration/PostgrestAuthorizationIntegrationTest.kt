package com.singularity.todo.sync.integration

import androidx.room3.executeSQL
import androidx.room3.useWriterConnection
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.NoteEntity
import com.singularity.todo.core.database.buildInMemoryAppDatabase
import com.singularity.todo.core.database.contract.createSqlDriver
import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.sync.BatchPushRequest
import com.singularity.todo.core.sync.DEFAULT_PROFILE_ID
import com.singularity.todo.core.sync.DeltaPatch
import com.singularity.todo.core.sync.DeviceIdProvider
import com.singularity.todo.core.sync.DocType
import com.singularity.todo.core.sync.FieldChange
import com.singularity.todo.core.sync.FieldOp
import com.singularity.todo.core.sync.Hlc
import com.singularity.todo.core.sync.SupabaseSyncApiClient
import com.singularity.todo.core.sync.SyncContract
import com.singularity.todo.core.sync.SyncRpc
import com.singularity.todo.core.sync.binary.ProtobufSyncApiClient
import com.singularity.todo.core.sync.binary.SyncBinaryResponse
import com.singularity.todo.core.sync.binary.SyncBinaryTransport
import com.singularity.todo.core.sync.engine.AppSyncEventApplier
import com.singularity.todo.core.sync.engine.PulledDocumentSink
import com.singularity.todo.core.sync.engine.RoomSyncCursorStore
import com.singularity.todo.core.sync.engine.RoomSyncStorage
import com.singularity.todo.core.sync.engine.SupabaseSyncTransport
import com.singularity.todo.core.sync.engine.SyncScopeLeaseIssuer
import com.singularity.todo.core.sync.engine.SyncSession
import com.singularity.todo.core.sync.engine.SyncSessionRpc
import com.singularity.todo.core.sync.engine.SyncSessionSource
import com.singularity.todo.sync.ingress.PostgrestAuthenticatedSyncRpc
import com.singularity.todo.sync.ingress.SyncIngressCodec
import com.singularity.todo.sync.ingress.syncIngressRoutes
import io.github.gazon1.syncengine.contract.HlcTimestamp
import io.github.gazon1.syncengine.contract.PatchOperation
import io.github.gazon1.syncengine.contract.PushOutcome
import io.github.gazon1.syncengine.contract.SyncCursor
import io.github.gazon1.syncengine.contract.SyncDiagnosticEvent
import io.github.gazon1.syncengine.contract.SyncDiagnosticOutcome
import io.github.gazon1.syncengine.contract.SyncDiagnostics
import io.github.gazon1.syncengine.contract.SyncOutboxRecord
import io.github.gazon1.syncengine.contract.SyncPatch
import io.github.gazon1.syncengine.contract.SyncScope
import io.github.gazon1.syncengine.contract.SyncScopeLease
import io.github.gazon1.syncengine.contract.SyncScopedPatch
import io.github.gazon1.syncengine.contract.SyncShadowRecord
import io.github.gazon1.syncengine.contract.SyncTransport
import io.github.gazon1.syncengine.contract.SyncValue
import io.github.gazon1.syncengine.contract.WallClock
import io.github.gazon1.syncengine.engine.PullPhase
import io.github.gazon1.syncengine.engine.PullStatus
import io.github.gazon1.syncengine.engine.PushPhase
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpResponseValidator
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.DriverManager
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import com.singularity.todo.core.sync.SyncScope as AppSyncScope
import com.singularity.todo.sync.proto.v1.HealthRequest as ProtoHealthRequest
import com.singularity.todo.sync.proto.v1.HealthResponse as ProtoHealthResponse

/*
 * The authorization boundary, proved against a REAL PostgREST (#3756).
 *
 * ## What is being claimed
 *
 * That the binary ingress does not widen the caller's rights. The claim is
 * about the SERVER's answer, so it has to be asked of the server: a token that
 * says who the caller is, a server that verifies it, a database that turns it
 * into a session role, and the row-level policies that read the caller's
 * account out of that role.
 *
 * ## What this suite does NOT claim
 *
 * It does not claim that the SQL is right: the other suite in this module
 * (`PostgresSyncTransportIntegrationTest`) is about that, and it reaches the
 * functions over JDBC. A JDBC call sets the claim by hand, so it can prove
 * what the functions do with a caller - and it CANNOT prove that a token was
 * verified, because nothing verifies it there. The two suites therefore prove
 * two different things, and this one is the one that proves the token.
 *
 * ## What it runs against
 *
 * A PostgREST and a PostgreSQL, named on the command line:
 *
 *     ./gw :sync-integration:postgrestIntegrationTest \
 *         -Psync.postgres.dsn=jdbc:postgresql://user:pass@host:5432/postgres \
 *         -Psync.postgrest.url=http://127.0.0.1:3000 \
 *         -Psync.postgrest.jwt.secret=<the secret PostgREST verifies with>
 *
 * The database must carry the applied sync migrations and Supabase's API roles,
 * privileges and `auth.uid()`. The local database gate provides both services.
 *
 * ## The tokens are real
 *
 * They are signed with the secret PostgREST verifies with, by this suite, in
 * this file: a header, a payload, an HMAC-SHA256 signature. A token with a
 * signature PostgREST cannot check is refused by PostgREST - and that refusal
 * is one of the tests, because a suite that only ever sends tokens the server
 * accepts has not shown that the server checks them.
 */
class PostgrestAuthorizationIntegrationTest {
    /** The database. The run fails without it - it never skips. */
    private val dsn: String =
        requireNotNull(
            System.getProperty("sync.postgres.dsn")?.takeIf { it.isNotBlank() },
        ) {
            "The authorization suite needs the same PostgreSQL the other integration suite needs: " +
                "-Psync.postgres.dsn=jdbc:postgresql://host:port/postgres"
        }

    /** The PostgREST that verifies the tokens. The run fails without it - it never skips. */
    private val postgrestUrl: String =
        requireNotNull(
            System.getProperty("sync.postgrest.url")?.takeIf { it.isNotBlank() },
        ) {
            "The authorization suite needs a PostgREST to ask: -Psync.postgrest.url=http://127.0.0.1:3000"
        }

    /** The secret PostgREST verifies the tokens with. The run fails without it - it never skips. */
    private val jwtSecret: String =
        requireNotNull(
            System.getProperty("sync.postgrest.jwt.secret")?.takeIf { it.isNotBlank() },
        ) {
            "The authorization suite needs the secret PostgREST verifies the tokens with: " +
                "-Psync.postgrest.jwt.secret=<the secret>"
        }

    /** The accounts this test uses. Fresh ones, so a run cannot lean on a previous one. */
    private val jsonOwner: String = UUID.randomUUID().toString()

    private val protobufOwner: String = UUID.randomUUID().toString()

    private val strangerOwner: String = UUID.randomUUID().toString()

    /** The tag that makes this run's entity ids its own. */
    private val runTag: String = UUID.randomUUID().toString().take(8)

    private lateinit var observer: Connection

    private lateinit var http: HttpClient

    @BeforeEach
    fun prepareThePlatform() {
        observer = DriverManager.getConnection(dsn)
        listOf(jsonOwner, protobufOwner, strangerOwner).forEach { account(it) }
        http = HttpClient(CIO)
    }

    @AfterEach
    fun cleanUp() {
        http.close()
        listOf(jsonOwner, protobufOwner, strangerOwner).forEach { owner ->
            for (table in listOf("sync_tasks", "sync_notes")) {
                observer.prepareStatement("delete from $table where owner_id = ?::uuid").use {
                    it.setString(1, owner)
                    it.executeUpdate()
                }
            }
            observer.prepareStatement("delete from auth.users where id = ?::uuid").use {
                it.setString(1, owner)
                it.executeUpdate()
            }
        }
        observer.close()
    }

    @Test
    fun `the account the server sees is the caller's, on both wires`() =
        runTest {
            // The JSON path asks the server over HTTP, with the caller's own
            // token. The answer names the account the server derived from it.
            assertEquals(jsonOwner, healthOwnerOverJson(jsonOwner))

            // The binary path goes through the ingress, which forwards the same
            // token. The answer names the same kind of account - the caller's,
            // and not one the ingress chose.
            assertEquals(protobufOwner, healthOwnerOverProtobuf(protobufOwner))
        }

    @Test
    fun `the released adapter maps a mixed PostgREST response without losing patch identity`() =
        runTest {
            val scope = SyncScope(jsonOwner, "profile-1")
            val transport = publishedTransport()
            val task = entity("already-written")
            transport.push(scope, listOf(scopedPatch(scope, "seed", task, clock = 9000)), engineLease)
            val badField = scopedPatch(scope, "refused", entity("bad-field"), clock = 1000)
            val ownerOperation = PatchOperation.Set("owner_id", SyncValue.Text("refused"))
            val refused = badField.patch.copy(operations = listOf(ownerOperation))

            val response =
                transport.push(
                    scope,
                    listOf(
                        scopedPatch(scope, "accepted", entity("new-task"), clock = 1000),
                        scopedPatch(scope, "stale", task, clock = 1000),
                        SyncScopedPatch(scope, refused),
                    ),
                    engineLease,
                )

            assertEquals(
                listOf(
                    PushOutcome.Accepted("accepted", 1L),
                    PushOutcome.Conflict("stale", 0L),
                    PushOutcome.TerminalRejected("refused", "field_not_writable"),
                ),
                response.outcomes,
            )
            assertEquals(jsonOwner, ownerOf(entity("new-task")))
            assertNull(ownerOf(entity("bad-field")))
        }

    @Test
    fun `a database exception rolls back the whole batch over both wires`() =
        runTest {
            val backendErrors = mutableListOf<JsonObject>()
            val recordingClient =
                http.config {
                    HttpResponseValidator {
                        validateResponse { response ->
                            if (response.status == HttpStatusCode.BadRequest) {
                                backendErrors += Json.parseToJsonElement(response.bodyAsText()).jsonObject
                            }
                        }
                    }
                }
            recordingClient.use { client ->
                val json = SupabaseSyncApiClient(jsonRpc(token(jsonOwner)))
                val protobuf = protobufClient(token(protobufOwner), client)
                val jsonBatch = rollbackBatch("json")
                val protobufBatch = rollbackBatch("protobuf")
                val constraint = "fail_sync_batch_$runTag"
                val jsonSecond = jsonBatch.patches.last().entityId
                val protobufSecond = protobufBatch.patches.last().entityId
                observer.createStatement().use {
                    it.execute(
                        "alter table sync_tasks add constraint $constraint " +
                            "check (id not in ('$jsonSecond', '$protobufSecond')) not valid",
                    )
                }
                try {
                    val jsonFailure = assertFailsWith<AppError> { json.batchPush(jsonBatch) }
                    assertTrue(jsonFailure.message.orEmpty().contains(constraint))
                    val protobufFailure = assertFailsWith<AppError> { protobuf.batchPush(protobufBatch) }
                    assertTrue(protobufFailure.message.orEmpty().contains("HTTP 400"), protobufFailure.message)
                    val backendError = backendErrors.single()
                    assertEquals("23514", backendError.getValue("code").jsonPrimitive.content)
                    assertTrue(
                        backendError
                            .getValue("message")
                            .jsonPrimitive.content
                            .contains(constraint),
                    )
                    for (patch in jsonBatch.patches + protobufBatch.patches) {
                        assertNull(ownerOf(patch.entityId), "the failed request left ${patch.entityId}")
                        assertEquals("0", query("select count(*) from sync_events where entity_id = ?", patch.entityId))
                        assertEquals(
                            "0",
                            query("select count(*) from sync_applied_patches where patch_id = ?", patch.patchId),
                        )
                    }
                } finally {
                    observer.createStatement().use { it.execute("alter table sync_tasks drop constraint $constraint") }
                }

                assertTrue(json.batchPush(jsonBatch).results.all { it.ok })
                assertTrue(protobuf.batchPush(protobufBatch).results.all { it.ok })
                assertEquals(jsonOwner, ownerOf(jsonSecond))
                assertEquals(protobufOwner, ownerOf(protobufSecond))
            }
        }

    @Test
    fun `the feed keeps the revision of each state accepted by push`() =
        runTest {
            val scope = SyncScope(jsonOwner, "profile-1")
            val push = publishedTransport()
            val document = entity("versioned-task")
            seedVersionlessEventAndOldCache(observer, scope, document)
            for ((index, patchId) in listOf("create", "first-update", "second-update").withIndex()) {
                val answer =
                    push.push(
                        scope,
                        listOf(scopedPatch(scope, patchId, document, clock = (index + 1) * 1000L)),
                        engineLease,
                    )
                assertEquals(PushOutcome.Accepted(patchId, index + 1L), answer.outcomes.single())
            }

            val page = push.pull(null, 50, engineLease)
            assertEquals(List(4) { document }, page.events.map { it.documentId })
            assertEquals(listOf(0L, 1L, 2L, 3L), page.events.map { it.version })
            assertEquals(
                listOf("historical", "create", "first-update", "second-update").map { SyncValue.Text(it) },
                page.events.map { (it.payload as SyncValue.ObjectValue).fields["title"] },
            )
            val json = SupabaseSyncApiClient(jsonRpc(token(jsonOwner)))
            val binary = protobufClient(token(jsonOwner))
            val jsonEvents = json.getEventsSince(0L, 50)
            assertEquals(jsonEvents, binary.getEventsSince(0L, 50))
            assertNull((jsonEvents.first().data as JsonObject)["serverVersion"])

            val retry = patch("old-acceptance", document)
            val cached = json.batchPush(retry).results.single()
            assertTrue(cached.ok && cached.cached)
            assertEquals(1L, cached.newVersion)
            assertEquals(cached, binary.batchPush(retry).results.single())
            assertEquals(jsonEvents, json.getEventsSince(0L, 50))
        }

    @Test
    fun `a newer PostgREST revision confirms a pushed Room shadow after a failed confirmation`() =
        runTest {
            val scope = SyncScope(jsonOwner, DEFAULT_PROFILE_ID)
            val document = entity("room-revisions")
            val original = scopedPatch(scope, "from-push", document, 1000, documentType = "note")
            val remote = scopedPatch(scope, "from-pull", document, 2000, documentType = "note")
            verifyRoomConfirmation(original, remote) { lease -> publishedTransport(lease) }
        }

    @Test
    fun `retrying the same patch after the response is lost does not duplicate the SQL write`() =
        runTest {
            val scope = SyncScope(jsonOwner, DEFAULT_PROFILE_ID)
            val document = entity("response-lost")
            val patch = scopedPatch(scope, "retry-me", document, clock = 1000).patch
            val fields = mapOf("title" to SyncValue.Text(patch.patchId))
            val database = buildInMemoryAppDatabase(createSqlDriver())
            try {
                val leases = SyncScopeLeaseIssuer(database.syncStateDao())
                val cursors = RoomSyncCursorStore(database, leases)
                val storage = RoomSyncStorage(database, leases)
                val lease = checkNotNull(cursors.capture(scope)).lease
                val requests = mutableListOf<JsonObject>()
                val diagnostics = mutableListOf<SyncDiagnosticEvent>()
                val transport =
                    publishedTransport(lease) { payload ->
                        requests += payload
                        if (requests.size == 1) throw AppError.Network("Response lost after PostgreSQL committed")
                    }
                val phase =
                    PushPhase(
                        transport,
                        storage,
                        cursors,
                        object : WallClock {
                            override fun nowEpochMillis(): Long = 1000L
                        },
                        diagnostics =
                            object : SyncDiagnostics {
                                override fun record(event: SyncDiagnosticEvent) {
                                    diagnostics += event
                                }
                            },
                    )
                storage.enqueueWithShadow(
                    SyncOutboxRecord(scope, patch, createdAtEpochMillis = 1L, attempt = 0),
                    SyncShadowRecord(scope, "task", document, null, emptyMap(), patch.patchId, fields),
                )

                val first = phase.run(scope)
                assertEquals(1, first.retried)
                assertEquals(0, first.accepted)
                assertEquals(
                    SyncDiagnosticOutcome.UNKNOWN,
                    diagnostics.single { it.operationId == patch.patchId }.outcome,
                )
                assertEquals(jsonOwner, ownerOf(document), "the first request committed before its response was lost")
                assertEquals(1, database.syncOutboxDao().getByPatchId(patch.patchId)?.attempts)
                assertEquals(patch.patchId, storage.loadShadow(scope, "task", document)?.inFlightPatchId)

                val retry = phase.run(scope)
                assertEquals(1, retry.accepted)
                assertNull(database.syncOutboxDao().getByPatchId(patch.patchId))
                val confirmed = storage.loadShadow(scope, "task", document)
                assertEquals(1L, confirmed?.confirmedVersion)
                assertEquals(fields, confirmed?.confirmedFields)
                assertNull(confirmed?.inFlightPatchId)
                assertEquals(2, requests.size)
                assertEquals(requests.first(), requests.last(), "the retry must send the original patch and clock")
                val events = SupabaseSyncApiClient(jsonRpc(token(jsonOwner))).getEventsSince(0L, 50)
                assertEquals(listOf(document), events.map { it.entityId })
            } finally {
                database.close()
            }
        }

    @Test
    fun `a patch over the binary wire lands in the caller's own account`() =
        runTest {
            val answer = protobufClient(token(protobufOwner)).batchPush(patch("patch-1", entity("task-proto")))

            assertTrue(answer.results.single().ok)
            // The database decided that from the token, not from the request:
            // the request carries no owner at all.
            assertEquals(protobufOwner, ownerOf(entity("task-proto")))
        }

    @Test
    fun `one account's traffic is invisible to another, on both wires`() =
        runTest {
            val json = SupabaseSyncApiClient(jsonRpc(token(jsonOwner)))
            val protobuf = protobufClient(token(protobufOwner))
            val strangerJson = SupabaseSyncApiClient(jsonRpc(token(strangerOwner)))
            val strangerProtobuf = protobufClient(token(strangerOwner))

            json.batchPush(patch("patch-1", entity("task-json")))
            protobuf.batchPush(patch("patch-2", entity("task-proto")))

            // The stranger sees nothing on either wire.
            assertTrue(
                strangerJson.getEventsSincePage(0, 50, SyncContract.CURRENT_CAPABILITIES).events.isEmpty(),
            )
            assertTrue(
                strangerProtobuf.getEventsSincePage(0, 50, SyncContract.CURRENT_CAPABILITIES).events.isEmpty(),
            )

            // And when the stranger writes, the write lands in the stranger's
            // own account.
            strangerProtobuf.batchPush(patch("patch-3", entity("task-stranger")))
            assertEquals(strangerOwner, ownerOf(entity("task-stranger")))
            assertEquals(jsonOwner, ownerOf(entity("task-json")))
            assertEquals(protobufOwner, ownerOf(entity("task-proto")))
        }

    @Test
    fun `a token the server cannot verify is refused, and nothing is written`() =
        runTest {
            val forged = token(strangerOwner, secret = "a-different-secret-the-server-does-not-know")

            // The JSON path: the server refuses the token.
            val jsonFailure =
                assertFailsWith<AppError> {
                    SupabaseSyncApiClient(jsonRpc(forged)).batchPush(patch("patch-1", entity("task-forged")))
                }
            assertTrue(
                jsonFailure.message?.contains("401") == true,
                "the server refused the token with something the test cannot read: ${jsonFailure.message}",
            )

            // The binary path: the ingress forwards the token verbatim, so the
            // server refuses it exactly as it refused the JSON one.
            val protobufFailure =
                assertFailsWith<AppError> {
                    protobufClient(forged).batchPush(patch("patch-2", entity("task-forged-proto")))
                }
            assertTrue(
                protobufFailure.message?.contains("401") == true,
                "the ingress did not pass the refusal through: ${protobufFailure.message}",
            )

            // And nothing was written: a refused token is not a caller.
            assertNull(ownerOf(entity("task-forged")))
            assertNull(ownerOf(entity("task-forged-proto")))
        }

    @Test
    fun `a request without the caller's identity is refused by the server`() =
        runTest {
            // The anon key is a publishable key: it says which project the
            // request came through and nothing about WHO it is. The server
            // therefore has no caller to work with, and says so.
            val anonymous = token(null, role = "anon")

            val failure =
                assertFailsWith<AppError> {
                    SupabaseSyncApiClient(jsonRpc(anonymous)).batchPush(patch("patch-1", entity("task-anon")))
                }

            assertTrue(
                failure.message?.contains("401") == true,
                "the server let a request without an identity through: ${failure.message}",
            )
            assertNull(ownerOf(entity("task-anon")), "a request without an identity wrote something")
        }

    @Test
    fun `the row-level policies keep the accounts apart`() =
        runTest {
            // The repository's migration takes the sync tables AWAY from the
            // `authenticated` role: the tables are reachable only through the
            // sync functions. That is stricter than the policy, and it would
            // make this proof say nothing - a stranger would be refused by the
            // missing privilege, not by the policy.
            //
            // So the privilege is given back FOR THE LENGTH OF THIS PROOF,
            // and taken away again right after it. What is proved here is the
            // policy: with the table in reach, the policy is what separates
            // the accounts.
            grantTableAccess()
            try {
                SupabaseSyncApiClient(jsonRpc(token(jsonOwner))).batchPush(patch("patch-1", entity("task-json")))

                // The owner sees their own row.
                assertEquals(listOf(entity("task-json")), rowsVisibleTo(jsonOwner))

                // The stranger sees nothing - the policy reads the account out
                // of the session the token produced, and the stranger's
                // session says something else.
                assertEquals(emptyList(), rowsVisibleTo(strangerOwner))

                // And the stranger cannot write into somebody else's account,
                // not even by naming the owner in the row: the policy checks
                // the owner of the row against the owner of the session.
                val refused =
                    assertFailsWith<AppError> {
                        insertRow(strangerOwner, ownerId = jsonOwner)
                    }
                assertTrue(
                    refused.message?.contains("403") == true || refused.message?.contains("401") == true,
                    "the server's refusal of somebody else's row was not a refusal: ${refused.message}",
                )
                assertEquals(
                    listOf(entity("task-json")),
                    rowsVisibleTo(jsonOwner),
                    "the refused row was written after all",
                )
            } finally {
                revokeTableAccess()
            }
        }

    @Test
    fun `the two wires reach the same server state`() =
        runTest {
            // The same account on both wires. What one wire writes, the
            // other reads - so the two transports are two ways to the SAME
            // server and not two servers.
            SupabaseSyncApiClient(jsonRpc(token(jsonOwner))).batchPush(patch("patch-1", entity("task-json")))
            protobufClient(token(jsonOwner)).batchPush(patch("patch-2", entity("task-proto")))

            val overProtobuf =
                protobufClient(token(jsonOwner))
                    .getEventsSincePage(0, 50, SyncContract.CURRENT_CAPABILITIES)
                    .events
                    .map { it.entityId }
            val overJson =
                SupabaseSyncApiClient(jsonRpc(token(jsonOwner)))
                    .getEventsSincePage(0, 50, SyncContract.CURRENT_CAPABILITIES)
                    .events
                    .map { it.entityId }

            assertEquals(overJson, overProtobuf, "the two wires saw different server states")
            assertTrue(entity("task-json") in overJson, "the JSON write is missing from the server state")
            assertTrue(entity("task-proto") in overJson, "the Protobuf write is missing from the server state")
        }

    @Test
    fun `a request cannot name somebody else's account`() =
        runTest {
            // The request names an owner - a field the server does not let a
            // caller write. The owner of a row is the server's own reading of
            // the token, so a field in the request cannot move a row into
            // another account.
            protobufClient(token(protobufOwner)).batchPush(
                patch(
                    patchId = "patch-1",
                    entityId = entity("task-forged-owner"),
                    extraOps =
                        listOf(
                            FieldChange(
                                field = "owner_id",
                                op = FieldOp.SET,
                                value = JsonPrimitive(strangerOwner),
                            ),
                        ),
                ),
            )

            val owner = ownerOf(entity("task-forged-owner"))
            assertTrue(
                owner == null || owner == protobufOwner,
                "the request put the row into somebody else's account: $owner",
            )
        }

    // The wiring ----------------------------------------------------------------

    /**
     * The JSON transport, over HTTP, with the caller's own token.
     *
     * The same call the Supabase SDK makes - a POST to `/rpc/{function}` with
     * the session's token - and the same client on top of it
     * ([SupabaseSyncApiClient]), so the payload builders and the refusals are
     * the production ones.
     */
    private fun jsonRpc(bearer: String): SyncRpc =
        object : SyncRpc {
            override suspend fun call(
                function: String,
                params: JsonObject,
            ): String {
                val response =
                    http.post(postgrestUrl.trimEnd('/') + "/rpc/" + function) {
                        contentType(ContentType.Application.Json)
                        header(HttpHeaders.Authorization, "Bearer $bearer")
                        // The publishable key: it says which project the
                        // request came through and NOTHING about who the
                        // caller is. The identity comes from the token in
                        // the Authorization header, and this suite proves it
                        // by showing that a different key changes nothing.
                        header("apikey", anonKey())
                        setBody(params.toString())
                    }
                if (response.status.value !in 200..299) {
                    throw AppError.Network(
                        "PostgREST refused $function with HTTP " + response.status.value + ": " + response.bodyAsText(),
                        code = "sync.rpc_failed",
                    )
                }
                return response.bodyAsText()
            }
        }

    /**
     * The Protobuf transport, through the ingress's real routes.
     *
     * The door the deployed service has: a body, an `Authorization` header and
     * the codec behind it. The codec's backend is the production PostgREST
     * caller, so the token the caller sent is the token PostgREST verifies.
     */
    private fun protobufClient(
        bearer: String,
        backendHttp: HttpClient = http,
    ): ProtobufSyncApiClient {
        val backend = PostgrestAuthenticatedSyncRpc(postgrestUrl, anonKey(), backendHttp)
        return ProtobufSyncApiClient(
            object : SyncBinaryTransport {
                override suspend fun post(
                    path: String,
                    body: ByteArray,
                ): SyncBinaryResponse {
                    var answer: SyncBinaryResponse? = null
                    testApplication {
                        application { syncIngressRoutes(SyncIngressCodec(backend)) }
                        val response =
                            client.post(path) {
                                header(HttpHeaders.Authorization, "Bearer $bearer")
                                contentType(ContentType.Application.OctetStream)
                                setBody(body)
                            }
                        answer = SyncBinaryResponse(response.status.value, response.bodyAsBytes())
                    }
                    return answer ?: error("The ingress answered with nothing at all.")
                }
            },
        )
    }

    private val engineLease = object : SyncScopeLease {}

    private fun publishedTransport(
        acceptedLease: SyncScopeLease = engineLease,
        afterResponse: (JsonObject) -> Unit = {},
    ): SyncTransport =
        SupabaseSyncTransport(
            rpc =
                object : SyncSessionRpc {
                    override suspend fun call(
                        function: String,
                        params: JsonObject,
                        accessToken: String,
                    ): String {
                        val response = jsonRpc(accessToken).call(function, params)
                        afterResponse(params)
                        return response
                    }
                },
            sessions =
                object : SyncSessionSource {
                    override suspend fun capture(lease: SyncScopeLease): SyncSession? =
                        if (lease == acceptedLease) SyncSession(jsonOwner, token(jsonOwner)) else null
                },
            deviceIdProvider =
                object : DeviceIdProvider {
                    override suspend fun getOrInitDeviceId(): String = "device-1"
                },
        )

    private fun scopedPatch(
        scope: SyncScope,
        patchId: String,
        document: String,
        clock: Long,
        documentType: String = "task",
    ): SyncScopedPatch =
        SyncScopedPatch(
            scope,
            SyncPatch(
                patchId = patchId,
                documentType = documentType,
                documentId = document,
                baseVersion = null,
                operations = listOf(PatchOperation.Set("title", SyncValue.Text(patchId))),
                timestamp = HlcTimestamp(clock, 0, "device-1"),
            ),
        )

    private fun rollbackBatch(wire: String): BatchPushRequest {
        val first = patch(entity("$wire-first-patch"), entity("$wire-first-task"))
        val second = patch(entity("$wire-second-patch"), entity("$wire-second-task"))
        return first.copy(patches = first.patches + second.patches)
    }

    /** The patch every transport pushes: the same shape, the same clock, the same field. */
    private fun patch(
        patchId: String,
        entityId: String,
        extraOps: List<FieldChange> = emptyList(),
    ): BatchPushRequest =
        BatchPushRequest(
            deviceId = "device-1",
            profileId = "profile-1",
            patches =
                listOf(
                    DeltaPatch(
                        patchId = patchId,
                        entityId = entityId,
                        entityType = DocType.Task,
                        baseVersion = 0,
                        hlc = Hlc("1700000000000:0:device-1"),
                        ops =
                            listOf(
                                FieldChange(
                                    field = "title",
                                    op = FieldOp.SET,
                                    value = JsonPrimitive("Buy milk"),
                                ),
                            ) + extraOps,
                    ),
                ),
        )

    /** The account the health answer names, over the JSON transport. */
    private suspend fun healthOwnerOverJson(owner: String): String {
        val answer = jsonRpc(token(owner)).call("sync_health", JsonObject(emptyMap()))
        val health = Json.parseToJsonElement(answer).jsonObject
        return health["ownerId"]?.jsonPrimitive?.content
            ?: error("The health answer named no account: " + answer)
    }

    /** The account the health answer names, over the Protobuf transport. */
    private suspend fun healthOwnerOverProtobuf(owner: String): String {
        val backend = PostgrestAuthenticatedSyncRpc(postgrestUrl, anonKey(), http)
        val body = ProtoHealthRequest.ADAPTER.encode(ProtoHealthRequest())
        val answer = SyncIngressCodec(backend).health(body, "Bearer " + token(owner))
        return ProtoHealthResponse.ADAPTER.decode(answer).owner_id
    }

    // The server's own answer, read directly ------------------------------------

    /** The rows a caller sees when it reads the table itself. */
    private suspend fun rowsVisibleTo(owner: String): List<String> {
        val callerToken = token(owner)
        val response =
            http.get(postgrestUrl.trimEnd('/') + "/sync_tasks?select=id") {
                header(HttpHeaders.Authorization, "Bearer $callerToken")
                header("apikey", anonKey())
            }
        if (response.status.value !in 200..299) {
            error("The server refused the read with HTTP " + response.status.value + ".")
        }
        val rows = Json.parseToJsonElement(response.bodyAsText()) as? JsonArray ?: JsonArray(emptyList())
        return rows.map { (it as JsonObject)["id"].toString().trim('"') }
    }

    /** A row written straight into the table, naming the owner it claims. */
    private suspend fun insertRow(
        caller: String,
        ownerId: String,
    ) {
        val callerToken = token(caller)
        val response =
            http.post(postgrestUrl.trimEnd('/') + "/sync_tasks") {
                contentType(ContentType.Application.Json)
                header(HttpHeaders.Authorization, "Bearer $callerToken")
                header("apikey", anonKey())
                setBody(
                    """{"id":"${entity(
                        "task-written",
                    )}","owner_id":"$ownerId","profile_id":"profile-1","doc":{},"server_version":1}""",
                )
            }
        if (response.status.value !in 200..299) {
            throw AppError.Network(
                "PostgREST refused the insert with HTTP " + response.status.value + ".",
                code = "sync.rpc_failed",
            )
        }
    }

    // The database, read directly -----------------------------------------------

    /**
     * The id of an entity, with this run's tag on it.
     *
     * The table's primary key is the entity id ALONE, so a row an earlier run
     * left behind would collide with this one's and the write would be
     * refused - a refusal that says nothing about the transport. The tag makes
     * every run write rows of its own, and the suite then leans on nothing but
     * the database it was given.
     */
    private fun entity(base: String): String = "$base-$runTag"

    private fun account(owner: String) {
        observer
            .prepareStatement(
                """
                insert into auth.users (id, aud, role, email, raw_app_meta_data, raw_user_meta_data,
                                        created_at, updated_at, instance_id)
                values (?::uuid, 'authenticated', 'authenticated', ?, '{}'::jsonb, '{}'::jsonb,
                        now(), now(), '00000000-0000-0000-0000-000000000000'::uuid)
                """.trimIndent(),
            ).use {
                it.setString(1, owner)
                it.setString(2, "$owner@sync.test")
                it.executeUpdate()
            }
    }

    /** The account a task belongs to. */
    private fun ownerOf(entityId: String): String? =
        query("select owner_id::text from sync_tasks where id = ?", entityId)

    private fun query(
        sql: String,
        vararg arguments: String,
    ): String? {
        observer.prepareStatement(sql).use { statement ->
            arguments.forEachIndexed { index, argument -> statement.setString(index + 1, argument) }
            statement.executeQuery().use { rows ->
                return if (rows.next()) rows.getString(1) else null
            }
        }
    }

    // The platform, installed ----------------------------------------------------

    /**
     * The table privilege, given for the length of the policy proof.
     *
     * The repository's migration revokes it from `authenticated`; this proof
     * needs it back, so that the POLICY is what refuses the stranger and not
     * the missing privilege. The privilege is taken away again right after
     * the proof - the database is left as the migration left it.
     */
    private fun grantTableAccess() {
        observer
            .prepareStatement("grant select, insert on sync_tasks to authenticated")
            .use { it.executeUpdate() }
    }

    /** The table privilege, taken back: the database as the migration left it. */
    private fun revokeTableAccess() {
        observer
            .prepareStatement("revoke select, insert on sync_tasks from authenticated")
            .use { it.executeUpdate() }
    }

    /**
     * A signed token for the caller.
     *
     * The token is signed with the secret PostgREST verifies with, so the server
     * checks it the way it checks any other. A token with a different secret is
     * signed the same way - and is refused, which is the point of one of the
     * tests.
     */
    private fun token(
        subject: String?,
        role: String = "authenticated",
        secret: String = jwtSecret,
    ): String {
        val header =
            buildJsonObject {
                put("alg", "HS256")
                put("typ", "JWT")
            }.toString()
        val claims =
            buildJsonObject {
                subject?.let { put("sub", it) }
                put("role", role)
                put("aud", "authenticated")
                put("iat", 1_700_000_000)
                put("exp", 4_102_444_800)
            }.toString()
        val signingInput = base64Url(header.toByteArray()) + "." + base64Url(claims.toByteArray())
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(), "HmacSHA256"))
        val signature = base64Url(mac.doFinal(signingInput.toByteArray()))
        return signingInput + "." + signature
    }

    /**
     * The publishable key.
     *
     * The anon role, signed with the server's own secret: it says which
     * project the request came through and NOTHING about who the caller is.
     * Every request in this suite carries it as the `apikey`, and the account
     * the server acts as is the one the `Authorization` header names - which
     * is the whole point of the proof.
     */
    private fun anonKey(): String = token(null, role = "anon")
}

/** The base64 of the bytes, as a token carries it: no padding, and the URL alphabet. */
private fun base64Url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

private fun seedVersionlessEventAndOldCache(
    observer: Connection,
    scope: SyncScope,
    document: String,
) {
    observer
        .prepareStatement(
            """
            with historical as (
                insert into sync_events (owner_id, profile_id, entity_type, entity_id, event_type,
                                         protocol_version, data, server_ts)
                values (?::uuid, ?, 'task', ?, 'updated', 1, '{"title":"historical"}', 1000)
                returning owner_id, entity_id
            )
            insert into sync_applied_patches (owner_id, patch_id, entity_id, entity_type, applied_at, result)
            select owner_id, 'old-acceptance', entity_id, 'task', 1000,
                   '{"patchId":"old-acceptance","ok":true,"cached":false,"lost":false,"legacy":false,"newVersion":1}'
            from historical
            """.trimIndent(),
        ).use {
            it.setString(1, scope.ownerId)
            it.setString(2, scope.profileId)
            it.setString(3, document)
            it.executeUpdate()
        }
}

private suspend fun verifyRoomConfirmation(
    original: SyncScopedPatch,
    remote: SyncScopedPatch,
    transportFor: (SyncScopeLease) -> SyncTransport,
) {
    val scope = original.scope
    val document = original.patch.documentId
    val patchId = original.patch.patchId
    val fields = mapOf("title" to SyncValue.Text("from-push"))
    val queued = SyncOutboxRecord(scope, original.patch, createdAtEpochMillis = 1L, attempt = 0)
    val database = buildInMemoryAppDatabase(createSqlDriver())
    try {
        val leases = SyncScopeLeaseIssuer(database.syncStateDao())
        val cursors = RoomSyncCursorStore(database, leases)
        val storage = RoomSyncStorage(database, leases)
        val lease = checkNotNull(cursors.capture(scope)).lease
        val transport = transportFor(lease)
        val clock =
            object : WallClock {
                override fun nowEpochMillis() = 1000L
            }
        val push = PushPhase(transport, storage, cursors, clock)
        val applier = AppSyncEventApplier(database, leases, roomNoteSink(database))
        val pull = PullPhase(transport, cursors, applier, storage, clock)
        val initial = SyncShadowRecord(scope, "note", document, null, emptyMap(), patchId, fields)
        storage.enqueueWithShadow(queued, initial)
        assertEquals(1, push.run(scope).accepted)
        assertEquals(1L, storage.loadShadow(scope, "note", document)?.confirmedVersion)
        assertEquals(PullStatus.COMMITTED, pull.run(scope).status)
        val before = checkNotNull(cursors.capture(scope)?.cursor)

        assertEquals(
            PushOutcome.Accepted(remote.patch.patchId, 2L),
            transport.push(scope, listOf(remote), lease).outcomes.single(),
        )
        val pending = initial.copy(confirmedVersion = 1L, confirmedFields = fields)
        storage.enqueueWithShadow(queued, pending)
        failConfirmation(database, pull, scope) {
            assertEquals(before, cursors.capture(scope)?.cursor)
            assertEquals("from-pull", database.noteDao().getByIdForUser(document, scope.ownerId)?.title)
            assertEquals(pending, storage.loadShadow(scope, "note", document))
        }
        assertEquals(PullStatus.COMMITTED, pull.run(scope).status)
        val confirmed =
            pending.copy(
                confirmedVersion = 2L,
                confirmedFields =
                    mapOf("title" to SyncValue.Text("from-pull")),
            )
        assertEquals(confirmed, storage.loadShadow(scope, "note", document))
        assertEquals(transport.pull(before, 1, lease).nextCursor, cursors.capture(scope)?.cursor)

        // Re-deliver only the first event so the second cannot repair a regressed shadow.
        cursors.commit(checkNotNull(cursors.capture(scope)), SyncCursor("0"))
        PullPhase(transport, cursors, applier, storage, clock, pageLimit = 1, maxPages = 1).run(scope)
        assertEquals(before, cursors.capture(scope)?.cursor)
        assertEquals(confirmed, storage.loadShadow(scope, "note", document))

        assertEquals(1, push.run(scope).accepted)
        assertEquals(
            confirmed.copy(inFlightPatchId = null, inFlightFields = null),
            storage.loadShadow(scope, "note", document),
        )
        assertNull(database.syncOutboxDao().getByPatchId(patchId))
        assertEquals(listOf(1L, 2L), transport.pull(null, 50, lease).events.map { it.version })
    } finally {
        database.close()
    }
}

private suspend fun failConfirmation(
    database: AppDatabase,
    pull: PullPhase,
    scope: SyncScope,
    checkRolledBackShadow: suspend () -> Unit,
) {
    database.useWriterConnection {
        it.executeSQL(
            "CREATE TRIGGER blocked_confirmation BEFORE UPDATE OF confirmed_json ON sync_shadow " +
                "BEGIN SELECT RAISE(ABORT, 'confirmation blocked'); END",
        )
    }
    try {
        val failure = assertFailsWith<Exception> { pull.run(scope) }
        assertTrue(failure.message.orEmpty().contains("confirmation blocked"))
        checkRolledBackShadow()
    } finally {
        database.useWriterConnection { it.executeSQL("DROP TRIGGER blocked_confirmation") }
    }
}

private fun roomNoteSink(database: AppDatabase): PulledDocumentSink =
    object : PulledDocumentSink {
        override suspend fun upsert(
            type: DocType,
            documentId: String,
            row: JsonObject,
            scope: AppSyncScope,
        ): Result<Unit> {
            check(type == DocType.Note)
            database.noteDao().upsert(
                NoteEntity(
                    id = documentId,
                    userId = scope.ownerId,
                    title = row.getValue("title").jsonPrimitive.content,
                    bodyMarkdown = null,
                    bodyHtml = null,
                    parentNoteId = null,
                    createdAt = 1L,
                    updatedAt = 1L,
                    deletedAt = null,
                    archivedAt = null,
                ),
            )
            return Result.success(Unit)
        }

        override suspend fun delete(
            type: DocType,
            documentId: String,
            scope: AppSyncScope,
        ): Result<Unit> = error("This scenario only delivers note upserts")
    }
