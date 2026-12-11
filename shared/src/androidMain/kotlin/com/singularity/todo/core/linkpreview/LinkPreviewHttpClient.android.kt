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
 */
internal actual fun createLinkPreviewHttpClient(): HttpClient =
    HttpClient(OkHttp) {
        expectSuccess = false
        followRedirects = false
        installSharedTimeouts()
        engine {
            dns =
                object : okhttp3.Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        val resolved = InetAddress.getAllByName(hostname).toList()
                        return if (PublicAddresses.isFetchable(hostname, resolved.mapNotNull { it.hostAddress })) {
                            resolved
                        } else {
                            emptyList()
                        }
                    }
                }
        }
    }
