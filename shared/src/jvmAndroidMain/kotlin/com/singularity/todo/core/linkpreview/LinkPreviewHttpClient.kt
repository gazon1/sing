package com.singularity.todo.core.linkpreview

import com.singularity.todo.core.network.installSharedTimeouts
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import java.net.InetAddress
import java.net.Proxy

/**
 * The link-preview client, shared by Android and the JVM because both ships OkHttp.
 *
 * ## Why not the shared client
 *
 * The address check that closes DNS rebinding has to run **when the connection is
 * made**: [PageFetcher] judges a name's answer, but the engine resolves it again to
 * connect, and an answer that changed in between reaches an address nobody judged.
 * The engine DNS hook is where the address actually used is visible, and the shared
 * client is process-wide, so applying this policy there would also apply it to
 * calendar sync, the AI client and image loading. Link previews get their own
 * client, with their own pool.
 *
 * ## Why OkHttp on both platforms
 *
 * It is the one engine here that lets a single client opt out of the system proxy.
 * A proxy resolves the target name itself, so the DNS hook would never see the real
 * address; CIO 3.6.1 has no per-client way to disable it. One engine, one file, one
 * configuration on phone and desktop. The shared JVM client stays on CIO.
 *
 * The cost is a direct connection: behind a proxy-only network a preview may not
 * load, which beats fetching through a proxy the address check cannot see.
 *
 * Host, SNI and certificate verification are untouched: only the socket address is
 * chosen here, and OkHttp keeps presenting the original hostname.
 */
internal actual fun createLinkPreviewHttpClient(): HttpClient = createLinkPreviewHttpClient(InetAddress::getAllByName)

/**
 * The production builder, with the resolver as a parameter.
 *
 * The DI graph calls the no-argument overload; a test passes its own resolver so it
 * exercises **this** client's configuration rather than rebuilding an OkHttp client
 * and re-stating the policy. If the DNS hook were dropped from here, the tests that
 * go through this function would fail.
 */
internal fun createLinkPreviewHttpClient(resolve: (String) -> Array<InetAddress>): HttpClient =
    HttpClient(OkHttp) {
        expectSuccess = false
        followRedirects = false
        installSharedTimeouts()
        engine {
            config { proxy(Proxy.NO_PROXY) }
            dns = vettedDns(resolve)
        }
    }

/**
 * An OkHttp [okhttp3.Dns] that returns [resolve]'s answer only when [PublicAddresses]
 * accepts every address, and nothing otherwise.
 *
 * [resolve] is a parameter rather than a direct `InetAddress` call so a test can make
 * the preflight and connect-time answers differ: that is the rebinding scenario, and
 * a real resolver cannot be asked for it offline. An empty list is a refusal OkHttp
 * turns into "no route", so no socket opens.
 *
 * `okhttp3.Dns` is a Kotlin interface, not a Java SAM: there is no lambda to
 * write here, and the rule that suggests one assumes there is.
 */
@Suppress("ObjectLiteralToLambda")
internal fun vettedDns(resolve: (String) -> Array<InetAddress>): okhttp3.Dns =
    object : okhttp3.Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val resolved = resolve(hostname).toList()
            return if (PublicAddresses.isFetchable(hostname, resolved.mapNotNull { it.hostAddress })) {
                resolved
            } else {
                emptyList()
            }
        }
    }
