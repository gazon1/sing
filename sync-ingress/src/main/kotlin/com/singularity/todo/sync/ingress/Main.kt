package com.singularity.todo.sync.ingress

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.engine.embeddedServer
import io.ktor.server.cio.CIO as ServerCIO

/**
 * How long the ingress waits for the connection to the database.
 *
 * A database that is not answering is not a reason to hold the caller's
 * request open for ever: the call fails, the caller retries, and the service
 * keeps its threads.
 */
internal const val CONNECT_TIMEOUT_MS: Long = 10_000

/**
 * How long one call to the database may take, answer and all.
 *
 * This is the ceiling for the whole upstream exchange, not for a single read:
 * a request that never finishes cannot hold the ingress's resources for ever.
 */
internal const val REQUEST_TIMEOUT_MS: Long = 30_000

/**
 * How long the ingress waits for the next piece of the answer.
 *
 * The database that accepts a connection and then goes quiet is the case the
 * request timeout alone does not catch quickly enough.
 */
internal const val SOCKET_TIMEOUT_MS: Long = 30_000

/**
 * The HTTP client the ingress reaches the database through.
 *
 * ## Why the timeouts are set here and not left to the engine
 *
 * A client without a timeout policy waits for as long as the other end lets
 * it. A database that stops answering - a dropped connection, a query that
 * never returns, a proxy that holds the socket open - would then keep the
 * ingress's requests and their resources alive indefinitely, and the service
 * would run out of them long before the caller gave up.
 *
 * ## Why there is no retry
 *
 * A push may already have been applied on the server when the answer is lost,
 * and only the server can tell whether it was. The retry belongs to the sync
 * engine and to the idempotency the database keeps, not to the transport: a
 * transport that retries on its own can apply one patch twice.
 *
 * The timeouts are parameters so that a test can ask for a short one; the
 * production values are the defaults.
 */
internal fun ingressHttpClient(
    connectTimeout: Long = CONNECT_TIMEOUT_MS,
    requestTimeout: Long = REQUEST_TIMEOUT_MS,
    socketTimeout: Long = SOCKET_TIMEOUT_MS,
): HttpClient =
    HttpClient(CIO) {
        install(HttpTimeout) {
            connectTimeoutMillis = connectTimeout
            requestTimeoutMillis = requestTimeout
            socketTimeoutMillis = socketTimeout
        }
    }

/**
 * The service: the routes, and the client they reach the database through.
 *
 * The client is closed when the service stops. A client that outlives the
 * server keeps its connection pool and its threads alive, and a service that
 * is being replaced should not leave them behind.
 */
internal fun Application.syncIngressService(
    rpc: AuthenticatedSyncRpc,
    client: HttpClient,
) {
    monitor.subscribe(ApplicationStopped) {
        client.close()
    }
    syncIngressRoutes(SyncIngressCodec(rpc))
}

/**
 * The ingress's entry point.
 *
 * ## What it is configured with
 *
 * Two things: where the Supabase project is, and the project's anon key. The
 * anon key says "this request came through the project's gateway"; it does
 * not say who the caller is, and the caller's own `Authorization` header
 * says that. There is no service-role key here, and no configuration that
 * could add one.
 *
 * ## What it is NOT
 *
 * A production deployment. This issue is a spike: the transport exists, the
 * contract exists, and the JSON transport is still the one the app uses. The
 * ADR records how the service is deployed, developed against and run in CI.
 */
fun main() {
    val port = (System.getenv("SYNC_INGRESS_PORT") ?: "8080").toInt()
    val supabaseUrl =
        System.getenv("SUPABASE_URL")
            ?: error("SUPABASE_URL is not set: the ingress has to know where the project is.")
    val anonKey =
        System.getenv("SUPABASE_ANON_KEY")
            ?: error("SUPABASE_ANON_KEY is not set: the ingress has to pass the project's key to PostgREST.")
    val restUrl = supabaseUrl.trimEnd('/') + "/rest/v1"

    val client = ingressHttpClient()
    embeddedServer(ServerCIO, port = port) {
        syncIngressService(PostgrestAuthenticatedSyncRpc(restUrl, anonKey, client), client)
    }.start(wait = true)
}
