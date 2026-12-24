package com.singularity.todo.core.sync.binary

import com.singularity.todo.core.auth.SupabaseClientProvider

/**
 * The address of the binary ingress of the project the app is pointed at.
 *
 * ## Why the address is asked for and not remembered
 *
 * The ingress is a separate deployment: the app talks to it in Protobuf, and
 * it talks to PostgREST in JSON. A project that has no ingress has no binary
 * wire, and the app has to be able to say so at the moment of the request -
 * not at the moment the process started, because the address is configured
 * together with the project and can change under a running app.
 *
 * So the address is read when it is needed. The read is cheap (the project's
 * configuration is already in the secure store the provider reads), and it
 * happens a handful of times per sync cycle.
 */
class SyncIngressProvider(private val clients: SupabaseClientProvider) {
    /**
     * The base URL of the ingress, or null when the project has none.
     *
     * Null is an answer, not a failure: a project without an ingress is served
     * over the JSON wire, and the app must not treat that as an error.
     */
    suspend fun baseUrl(): String? =
        clients
            .config()
            ?.ingressUrl
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    /** Whether this project has an ingress the binary wire can be sent to. */
    suspend fun isConfigured(): Boolean = baseUrl() != null
}
