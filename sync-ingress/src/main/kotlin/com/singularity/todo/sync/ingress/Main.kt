package com.singularity.todo.sync.ingress

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.cio.CIO as ServerCIO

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

    val client = HttpClient(CIO)
    embeddedServer(ServerCIO, port = port) {
        syncIngressRoutes(SyncIngressCodec(PostgrestAuthenticatedSyncRpc(restUrl, anonKey, client)))
    }.start(wait = true)
}

