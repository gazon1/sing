package com.singularity.todo.core.di

import com.singularity.todo.core.auth.AuthGateway
import com.singularity.todo.core.sync.SupabaseSyncApiClient
import com.singularity.todo.core.sync.SyncApiClient
import com.singularity.todo.core.sync.binary.KtorSyncBinaryTransport
import com.singularity.todo.core.sync.binary.ProtobufSyncApiClient
import com.singularity.todo.core.sync.binary.RoutingSyncApiClient
import com.singularity.todo.core.sync.binary.SyncBinaryTransport
import com.singularity.todo.core.sync.binary.SyncIngressProvider
import com.singularity.todo.core.sync.binary.SyncTransportMetrics
import org.koin.core.module.Module
import org.koin.dsl.module

/**
 * The two wires the application can sync over.
 *
 * ## What lives here
 *
 * The binary wire is the project's own ingress: a separate service that speaks
 * Protobuf to the app and JSON to PostgREST. The address belongs to the
 * project's configuration, so it is asked for at the moment of a request rather
 * than remembered at the moment of a process start.
 *
 * The JSON wire is the one the application has always spoken. It is bound in
 * [syncModule]; what is bound HERE is the choice between the two, and the
 * choice is made per request.
 *
 * ## Why a module of its own
 *
 * The bindings below are the answer to "which wire does this request go out
 * on", and they are the part of the sync graph that changes when the rollout
 * moves. A module of their own keeps that answer in one place, and keeps
 * [syncModule] about the sync engine.
 */
fun syncWiresModule(): Module =
    module {
        // Where the project's ingress address comes from.
        single { SyncIngressProvider(get()) }

        // One counters object for both wires: the rollout is measured by the
        // share of the traffic that went out binary, and two counters objects
        // would be two numbers that cannot be added.
        single { SyncTransportMetrics() }

        single<SyncBinaryTransport> {
            val ingress = get<SyncIngressProvider>()
            val gateway = get<AuthGateway>()
            KtorSyncBinaryTransport(
                baseUrl = { ingress.baseUrl() },
                httpClient = get(),
                accessToken = { gateway.currentSession()?.accessToken },
            )
        }

        single { ProtobufSyncApiClient(get(), get()) }

        // The application's sync client: the binary wire when the project has an
        // ingress, the JSON wire when it has not. The engine talks to one
        // interface and cannot tell which wire answered.
        single<SyncApiClient> {
            val ingress = get<SyncIngressProvider>()
            RoutingSyncApiClient(
                json = get<SupabaseSyncApiClient>(),
                protobuf = get<ProtobufSyncApiClient>(),
                ingressConfigured = { ingress.isConfigured() },
            )
        }
    }
