package com.singularity.todo.core.linkpreview

import com.singularity.todo.core.network.installSharedTimeouts
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import java.net.InetAddress

/**
 * The link-preview client on Android's OkHttp engine.
 *
 * OkHttp's `Dns` is consulted for the addresses it will connect to, so a name that
 * changed its answer after [PageFetcher]'s preflight is judged again here, on the
 * answer that would be used, and refused before a socket opens. The `Host` header,
 * SNI and certificate check stay keyed on the original name.
 *
 * ## No proxy
 *
 * With no proxy set, OkHttp consults the system `ProxySelector`, and a proxy
 * resolves the target name itself: the `Dns` hook would never see the address the
 * request reaches. `NO_PROXY` keeps the connect-time check meaningful. It is set
 * only on this client; the shared one keeps its behaviour.
 */
internal actual fun createLinkPreviewHttpClient(): HttpClient =
    HttpClient(OkHttp) {
        expectSuccess = false
        followRedirects = false
        installSharedTimeouts()
        engine {
            config { proxy(java.net.Proxy.NO_PROXY) }
            dns = vettedDns(InetAddress::getAllByName)
        }
    }

/**
 * An OkHttp [okhttp3.Dns] that returns [resolve]'s answer only when [PublicAddresses]
 * accepts every address, and nothing otherwise.
 *
 * [resolve] is a parameter rather than a direct `InetAddress` call so the policy can
 * be fed a mixed or empty answer in a test: the real resolver's answers cannot be
 * chosen, and "one public and one loopback" is exactly the case that must be refused
 * whole. An empty list is a refusal OkHttp turns into "no route", so no socket opens.
 */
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
