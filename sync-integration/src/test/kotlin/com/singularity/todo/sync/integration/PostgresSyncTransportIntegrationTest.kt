package com.singularity.todo.sync.integration

import com.singularity.todo.core.sync.BatchPushRequest
import com.singularity.todo.core.sync.DeltaPatch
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
import com.singularity.todo.sync.ingress.AuthenticatedSyncRpc
import com.singularity.todo.sync.ingress.SyncIngressCodec
import com.singularity.todo.sync.ingress.syncIngressRoutes
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.Types
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import com.singularity.todo.sync.proto.v1.HealthRequest as ProtoHealthRequest
import com.singularity.todo.sync.proto.v1.HealthResponse as ProtoHealthResponse

/**
 * The Protobuf transport against a real PostgreSQL (#3757).
 *
 * ## What is being claimed
 *
 * That the second wire is a second WIRE and not a second implementation. The
 * contract test in `:sync-ingress` proves the two transports ask the database
 * the same question; this proves the database gives the same answer to both,
 * and that the answer is the one the JSON transport has always given: the same
 * document, the same event, the same cursor, the same idempotency cache and
 * the same owner isolation.
 *
 * The claim has four halves, and each of them is a test:
 *
 *   1. the same patch produces the same persisted document and the same event
 *      on both wires;
 *   2. the idempotency cache is ONE cache: a patch pushed over JSON and then
 *      over Protobuf is applied once, not twice;
 *   3. the caller's identity reaches the database on both wires, so
 *      `auth.uid()` is the caller and nobody else;
 *   4. one account's traffic is invisible to another, on both wires.
 *
 * ## How the Protobuf side is driven
 *
 * Through the ingress's real routes, over HTTP, with the caller's own
 * `Authorization` header - which is what the deployed service does. The
 * backend behind the routes is a JDBC one that calls the same SQL functions
 * PostgREST calls, so the database under test is the database with this
 * repository's sync schema applied, and the merge is the merge that ships.
 *
 * ## The credentials, and what stands in for them
 *
 * The header carries the caller's UUID as a bearer token. It stands in for the
 * JWT: what matters for this suite is that the ingress forwards the header
 * VERBATIM and that the database derives the account from the claim - and the
 * claim here is set exactly the way PostgREST sets it, with
 * `set_config('request.jwt.claim.sub', ...)`, which is what `auth.uid()` reads.
 * A stand-in for the token is deliberate: a real JWT would make this suite
 * depend on the auth server's signing keys, which are not what is under test.
 *
 * ## What this suite does NOT claim
 *
 * That a token was verified. Nothing here verifies one: the claim is set by
 * hand, so this suite proves what the SQL does with a caller, and it cannot
 * prove that a server would have accepted the caller's token in the first
 * place. That is the other suite's job -
 * `PostgrestAuthorizationIntegrationTest` asks a REAL PostgREST, with REAL
 * signed tokens, and this suite's stand-in is not evidence for it.
 *
 * ## Why this class carries no CI tag
 *
 * The tag vocabulary of this repository is `fast` and `slow`, and both of them
 * name a CI POPULATION: `fast` is what the default run executes, `slow` is what
 * the full population executes. This suite is in neither one: the module's
 * `test` task is switched off and the suite is run by name, with a database
 * (see `sync-integration/build.gradle.kts`). A tag here would claim a run that
 * does not happen - `slow` would promise the full population a report that
 * nobody produces, and the gate that holds every slow class to its report
 * (`scripts/check-slow-tests-ran.py`) would then hold this one to a report
 * that cannot exist.
 *
 * So the class states the truth instead: no tag, no population, no CI run.
 * The gap that leaves - a suite that proves the Protobuf wire against a real
 * PostgreSQL and is run by hand - is declared, not hidden: it is written down
 * in `specs/018-protobuf-sync-transport/spec.md` (the row about the opt-in
 * suite) and in the module's build file, and it is closed when the CI job
 * grows a database to run it against.
 */
class PostgresSyncTransportIntegrationTest {
    /** The database. The run fails without it - it never skips. */
    private val dsn: String =
        requireNotNull(
            System.getProperty("sync.postgres.dsn")?.takeIf { it.isNotBlank() },
        ) {
            "The integration suite needs a PostgreSQL with this repository's sync schema " +
                "applied. Pass it explicitly: -Psync.postgres.dsn=jdbc:postgresql://host:port/postgres"
        }

    /** The accounts this test uses. Fresh ones, so a run cannot lean on a previous one. */
    private val jsonOwner: String = UUID.randomUUID().toString()

    private val protobufOwner: String = UUID.randomUUID().toString()

    private val otherOwner: String = UUID.randomUUID().toString()

    /** The tag that makes this run's entity ids its own. */
    private val runTag: String = UUID.randomUUID().toString().take(8)

    private lateinit var observer: Connection

    @BeforeEach
    fun createAccounts() {
        observer = DriverManager.getConnection(dsn)
        listOf(jsonOwner, protobufOwner, otherOwner).forEach { account(it) }
    }

    @AfterEach
    fun dropAccounts() {
        listOf(jsonOwner, protobufOwner, otherOwner).forEach { owner ->
            observer.prepareStatement("delete from sync_tasks where owner_id = ?::uuid").use {
                it.setString(1, owner)
                it.executeUpdate()
            }
            // The events, the applied patches and the profiles all hang off
            // the account, and the foreign keys cascade.
            observer.prepareStatement("delete from auth.users where id = ?::uuid").use {
                it.setString(1, owner)
                it.executeUpdate()
            }
        }
        observer.close()
    }

    @Test
    fun `the same patch lands the same document and the same event on both wires`() =
        runTest {
            val json = SupabaseSyncApiClient(JdbcSyncBackend(dsn, jsonOwner))
            val protobuf = protobufClient(JdbcSyncBackend(dsn, null), protobufOwner)

            val jsonAnswer = json.batchPush(patch("patch-1", entity("task-json")))
            val protobufAnswer = protobuf.batchPush(patch("patch-1", entity("task-proto")))

            // The answers are the same: the same patch applied by the same
            // server function, told about in the same words.
            assertEquals(jsonAnswer, protobufAnswer)
            assertTrue(jsonAnswer.results.single().ok)

            // And the database agrees: the same document, the same event.
            assertEquals(document(entity("task-json")), document(entity("task-proto")))
            assertEquals(event(entity("task-json")), event(entity("task-proto")))
        }

    @Test
    fun `accepted conflicts and refusals agree across the JSON and Protobuf wires`() =
        runTest {
            val json = SupabaseSyncApiClient(JdbcSyncBackend(dsn, jsonOwner))
            val protobuf = protobufClient(JdbcSyncBackend(dsn, null), protobufOwner)

            fun mixed(suffix: String): BatchPushRequest {
                val accepted = patch("accepted", entity("accepted-$suffix"))
                val stale = patch("stale", entity("seed-$suffix")).patches.single().copy(hlc = Hlc("1:0:before-seed"))
                val refused =
                    patch("refused", entity("refused-$suffix")).patches.single().copy(
                        ops = listOf(FieldChange("owner_id", FieldOp.SET, JsonPrimitive("unwritable"))),
                    )
                return accepted.copy(patches = accepted.patches + listOf(stale, refused))
            }

            json.batchPush(patch("seed", entity("seed-json")))
            protobuf.batchPush(patch("seed", entity("seed-proto")))

            val jsonResult = json.batchPush(mixed("json"))
            val protobufResult = protobuf.batchPush(mixed("proto"))

            assertEquals(jsonResult, protobufResult)
            val (accepted, conflict, refused) = jsonResult.results
            assertTrue(accepted.ok)
            assertTrue(conflict.ok && conflict.lost)
            assertEquals("field_not_writable", refused.error)
            assertEquals(1L, eventCount(entity("accepted-json")))
            assertEquals(1L, eventCount(entity("accepted-proto")))
            assertEquals(1L, eventCount(entity("seed-json")))
            assertEquals(1L, eventCount(entity("seed-proto")))
            assertEquals(0L, eventCount(entity("refused-json")))
            assertEquals(0L, eventCount(entity("refused-proto")))
        }

    @Test
    fun `the idempotency cache is one cache on both wires`() =
        runTest {
            val json = SupabaseSyncApiClient(JdbcSyncBackend(dsn, jsonOwner))
            val protobuf = protobufClient(JdbcSyncBackend(dsn, null), jsonOwner)

            val first = json.batchPush(patch("patch-1", entity("task-json")))
            val versionAfterFirst = version(entity("task-json"))
            val second = protobuf.batchPush(patch("patch-1", entity("task-json")))

            assertTrue(first.results.single().ok)
            assertFalse(first.results.single().cached)
            // The second push is the SAME patch over the other wire, and the
            // server's cache knows it: applied once, not twice.
            assertTrue(second.results.single().ok)
            assertTrue(second.results.single().cached)

            // One row, one version, one event: the patch landed once, and the
            // second push did not touch the row again.
            assertEquals(versionAfterFirst, version(entity("task-json")))
            assertEquals(1L, eventCount(entity("task-json")))
        }

    @Test
    fun `the caller's identity reaches the database on both wires`() =
        runTest {
            val json = SupabaseSyncApiClient(JdbcSyncBackend(dsn, jsonOwner))
            val protobuf = protobufClient(JdbcSyncBackend(dsn, null), jsonOwner)

            json.batchPush(patch("patch-1", entity("task-json")))
            protobuf.batchPush(patch("patch-2", entity("task-proto")))

            // The row belongs to the caller, on both wires - the database
            // decided that from `auth.uid()`, not from anything the wire said.
            assertEquals(jsonOwner, ownerOf(entity("task-json")))
            assertEquals(jsonOwner, ownerOf(entity("task-proto")))

            // And the health answer names the same account on both wires.
            assertEquals(jsonOwner, healthOwnerOverJson(JdbcSyncBackend(dsn, jsonOwner)))
            assertEquals(jsonOwner, healthOwnerOverProtobuf(JdbcSyncBackend(dsn, null), jsonOwner))
        }

    @Test
    fun `one account's traffic is invisible to another on both wires`() =
        runTest {
            val json = SupabaseSyncApiClient(JdbcSyncBackend(dsn, jsonOwner))
            val protobuf = protobufClient(JdbcSyncBackend(dsn, null), jsonOwner)
            val strangerJson = SupabaseSyncApiClient(JdbcSyncBackend(dsn, otherOwner))
            val strangerProtobuf = protobufClient(JdbcSyncBackend(dsn, null), otherOwner)

            json.batchPush(patch("patch-1", entity("task-json")))
            // The first account writes on the binary wire too, so "both
            // wires" means both wires and not "the JSON one and the JSON
            // one again".
            protobuf.batchPush(patch("patch-1b", entity("task-protobuf")))

            // The stranger sees nothing on either wire.
            assertTrue(
                strangerJson.getEventsSincePage(0, 50, SyncContract.CURRENT_CAPABILITIES).events.isEmpty(),
            )
            assertTrue(
                strangerProtobuf.getEventsSincePage(0, 50, SyncContract.CURRENT_CAPABILITIES).events.isEmpty(),
            )

            // And when the stranger writes, the write lands in the stranger's
            // own account, not in the first one's.
            strangerProtobuf.batchPush(patch("patch-2", entity("task-stranger")))
            assertEquals(otherOwner, ownerOf(entity("task-stranger")))
            assertEquals(1L, eventCount(entity("task-json"), jsonOwner))
            assertEquals(1L, eventCount(entity("task-protobuf"), jsonOwner))
            assertEquals(1L, eventCount(entity("task-stranger"), otherOwner))
        }

    @Test
    fun `the cursor moves the same way on both wires`() =
        runTest {
            val json = SupabaseSyncApiClient(JdbcSyncBackend(dsn, jsonOwner))
            val protobuf = protobufClient(JdbcSyncBackend(dsn, null), jsonOwner)

            json.batchPush(patch("patch-1", entity("task-json")))
            protobuf.batchPush(patch("patch-2", entity("task-proto")))

            val jsonPage = json.getEventsSincePage(0, 50, SyncContract.CURRENT_CAPABILITIES)
            val protobufPage = protobuf.getEventsSincePage(0, 50, SyncContract.CURRENT_CAPABILITIES)

            assertEquals(jsonPage, protobufPage)
            assertEquals(2, jsonPage.events.size)

            // The page that follows the cursor is empty on both wires: the
            // cursor is where both transports say it is.
            assertTrue(
                json.getEventsSincePage(jsonPage.nextLsn, 50, SyncContract.CURRENT_CAPABILITIES).events.isEmpty(),
            )
            assertTrue(
                protobuf.getEventsSincePage(jsonPage.nextLsn, 50, SyncContract.CURRENT_CAPABILITIES).events.isEmpty(),
            )
        }

    // The wiring ----------------------------------------------------------------

    /**
     * The Protobuf client, driven through the ingress's real routes.
     *
     * The same door the deployed service has: HTTP, a body, an
     * `Authorization` header, and the codec behind it. The backend behind the
     * door is the JDBC one, so the database under the door is the database
     * with this repository's sync schema.
     */
    private fun protobufClient(
        backend: AuthenticatedSyncRpc,
        owner: String,
    ): ProtobufSyncApiClient =
        ProtobufSyncApiClient(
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
                                header(HttpHeaders.Authorization, bearer(owner))
                                contentType(ContentType.Application.OctetStream)
                                setBody(body)
                            }
                        answer = SyncBinaryResponse(response.status.value, response.bodyAsBytes())
                    }
                    return answer
                        ?: error("The ingress answered with nothing at all.")
                }
            },
        )

    /** The patch both transports push: the same shape, the same clock, the same field. */
    private fun patch(
        patchId: String,
        entityId: String,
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
                            ),
                    ),
                ),
        )

    /** The account the credentials name. */
    private fun bearer(owner: String): String = "Bearer $owner"

    /** The account the health answer names, over the JSON transport. */
    private suspend fun healthOwnerOverJson(backend: SyncRpc): String {
        val answer = backend.call("sync_health", JsonObject(emptyMap()))
        val health = Json.parseToJsonElement(answer).jsonObject
        return health["ownerId"]?.jsonPrimitive?.content
            ?: error("The health answer named no account: " + answer)
    }

    /** The account the health answer names, over the Protobuf transport. */
    private suspend fun healthOwnerOverProtobuf(
        backend: AuthenticatedSyncRpc,
        owner: String,
    ): String {
        val body = ProtoHealthRequest.ADAPTER.encode(ProtoHealthRequest())
        val answer = SyncIngressCodec(backend).health(body, bearer(owner))
        return ProtoHealthResponse.ADAPTER.decode(answer).owner_id
    }

    // The database, read directly -----------------------------------------------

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

    /** The stored document of a task. */
    private fun document(entityId: String): String? = query("select doc::text from sync_tasks where id = ?", entityId)

    /** The account a task belongs to. */
    private fun ownerOf(entityId: String): String? =
        query("select owner_id::text from sync_tasks where id = ?", entityId)

    /** The version of a task. */
    private fun version(entityId: String): Long? =
        query("select server_version from sync_tasks where id = ?", entityId)?.toLong()

    /** The event a task produced: what the feed carries, without the account. */
    private fun event(entityId: String): String? =
        query(
            """
            select entity_type || '|' || event_type || '|' || protocol_version || '|' || data::text
            from sync_events where entity_id = ? order by lsn limit 1
            """.trimIndent(),
            entityId,
        )

    /** How many events a task produced. */
    private fun eventCount(
        entityId: String,
        owner: String? = null,
    ): Long =
        if (owner == null) {
            query("select count(*) from sync_events where entity_id = ?", entityId)?.toLong() ?: 0L
        } else {
            query(
                "select count(*) from sync_events where entity_id = ? and owner_id = ?::uuid",
                entityId,
                owner,
            )?.toLong() ?: 0L
        }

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
}

/**
 * The database, reached the way PostgREST reaches it.
 *
 * The caller's account becomes `auth.uid()` through the claim PostgREST sets,
 * and the functions are called with the arguments the transports built - the
 * same functions, the same arguments, the same merge.
 *
 * The [sessionOwner] is the account of a JSON session: the JSON transport
 * authenticates with the session it already holds, so its account is fixed
 * for the connection. The Protobuf transport carries the account in the
 * `Authorization` header, and the header is what this backend reads - which is
 * the point: the header is the ONLY thing that says who the caller is.
 */
private class JdbcSyncBackend(dsn: String, private val sessionOwner: String?) :
    SyncRpc,
    AuthenticatedSyncRpc {
    private val connection: Connection = DriverManager.getConnection(dsn)

    override suspend fun call(
        function: String,
        params: JsonObject,
    ): String = execute(function, params, sessionOwner)

    override suspend fun call(
        function: String,
        params: JsonObject,
        authorization: String,
    ): String = execute(function, params, authorization.substringAfterLast(' '))

    private fun execute(
        function: String,
        params: JsonObject,
        owner: String?,
    ): String {
        connection.autoCommit = true
        owner?.let {
            connection.prepareStatement("select set_config('request.jwt.claim.sub', ?, false)").use { statement ->
                statement.setString(1, it)
                statement.execute()
            }
        }
        connection.prepareStatement(sqlFor(function)).use { statement ->
            bind(statement, function, params)
            statement.executeQuery().use { rows ->
                check(rows.next()) { "The function $function answered with no row." }
                return rows.getString(1)
            }
        }
    }

    private fun sqlFor(function: String): String =
        when (function) {
            "sync_batch_apply" -> {
                "select public.sync_batch_apply(?::jsonb)"
            }

            "sync_events_since" -> {
                "select public.sync_events_since(?::bigint, ?::integer, ?::text, ?::jsonb)"
            }

            "sync_profile_snapshot" -> {
                "select public.sync_profile_snapshot()"
            }

            "sync_health" -> {
                "select public.sync_health()"
            }

            else -> {
                error("The integration suite does not know the function $function.")
            }
        }

    private fun bind(
        statement: PreparedStatement,
        function: String,
        params: JsonObject,
    ) {
        when (function) {
            "sync_batch_apply" -> {
                statement.setString(1, params["p_patches"].toString())
            }

            "sync_events_since" -> {
                statement.setString(1, params["p_since_lsn"].toString().trim('"'))
                statement.setString(2, params["p_limit"].toString().trim('"'))
                statement.setString(3, params["p_profile"]?.toString()?.trim('"').orEmpty())
                val capabilities = params["p_capabilities"]
                if (capabilities == null) {
                    statement.setNull(4, Types.OTHER)
                } else {
                    statement.setString(4, capabilities.toString())
                }
            }

            else -> {
                Unit
            }
        }
    }
}
