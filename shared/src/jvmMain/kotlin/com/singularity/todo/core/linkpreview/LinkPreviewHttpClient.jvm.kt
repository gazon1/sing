package com.singularity.todo.core.linkpreview

import com.singularity.todo.core.network.installSharedTimeouts
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import java.net.InetAddress

/**
 * The link-preview client on the JVM's CIO engine.
 *
 * `dnsResolver` is called by the engine for the address it is about to connect to,
 * so judging its answer here is judging the address actually used: a name that
 * resolved public during [PageFetcher]'s preflight and private a moment later is
 * refused at connect time, and the socket never opens.
 */
internal actual fun createLinkPreviewHttpClient(): HttpClient =
    HttpClient(CIO) {
        expectSuccess = false
        followRedirects = false
        installSharedTimeouts()
        engine {
            dnsResolver = { host -> vetAddresses(host, InetAddress.getAllByName(host).mapNotNull { it.hostAddress }) }
        }
    }
