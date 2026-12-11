package com.singularity.todo.core.linkpreview

import com.singularity.todo.core.network.installSharedTimeouts
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.cio.JvmDnsResolver

/**
 * The link-preview client on the JVM's CIO engine.
 *
 * `dnsResolver` is called by the engine for the address it is about to connect to,
 * so judging its answer here is judging the address actually used: a name that
 * resolved public during [PageFetcher]'s preflight and private a moment later is
 * refused at connect time, and the socket never opens.
 *
 * The lookup itself is Ktor's [JvmDnsResolver], not a direct `InetAddress` call:
 * it resolves on `Dispatchers.IO` inside `runInterruptible`, so a cancelled fetch
 * or a timeout interrupts the lookup instead of leaving a thread blocked in the
 * system resolver. The policy around it is still this project's.
 *
 * ## System proxy (known limit)
 *
 * With no proxy set, CIO falls back to the system `ProxySelector`, and a proxy
 * resolves the target name itself, so the DNS hook would not see the address the
 * request reaches. Unlike OkHttp, CIO 3.6.1 has no per-client way to opt out:
 * `Proxy.NO_PROXY` is reported as an `UNKNOWN` proxy and throws, and overriding the
 * process-wide selector would race with the shared client's concurrent requests.
 * The proxy case is left as a documented limit; the direct-connection case, which
 * is the ordinary one, is fully covered. Android's client, on OkHttp, does opt out.
 */
internal actual fun createLinkPreviewHttpClient(): HttpClient {
    val systemResolver = JvmDnsResolver()
    return HttpClient(CIO) {
        expectSuccess = false
        followRedirects = false
        installSharedTimeouts()
        engine {
            dnsResolver = { host -> vetAddresses(host, systemResolver(host)) }
        }
    }
}
