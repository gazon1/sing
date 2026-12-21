package com.singularity.todo.core.sync

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The ingress address, and whether it may carry the caller's token.
 *
 * The binary wire sends the user's bearer token to the address the project's
 * configuration names. An address that speaks plain HTTP to somebody else's
 * host hands that token to whoever is on the wire, so the address is judged
 * before the request is made - and the two ways of writing an address that
 * tries to slip past the rule are refused as well: a scheme in another case,
 * and an address with a space in it.
 */
@Tag("fast")
class SyncIngressAddressTest {
    @Test
    fun `an address over HTTPS is allowed`() {
        assertTrue(SyncIngressAddress.isTransportSafe("https://ingress.example.com"))
        assertTrue(SyncIngressAddress.isTransportSafe("https://ingress.example.com/sync"))
        assertNull(SyncIngressAddress.refusal("https://ingress.example.com"))
    }

    @Test
    fun `an address over plain HTTP to somebody else's host is refused`() {
        assertFalse(SyncIngressAddress.isTransportSafe("http://ingress.example.com"))
        assertNotNull(SyncIngressAddress.refusal("http://ingress.example.com"))
    }

    @Test
    fun `plain HTTP is allowed on a loopback address`() {
        assertTrue(SyncIngressAddress.isTransportSafe("http://localhost:8080"))
        assertTrue(SyncIngressAddress.isTransportSafe("http://127.0.0.1:8080"))
        assertTrue(SyncIngressAddress.isTransportSafe("http://[::1]:8080"))
    }

    @Test
    fun `a host that only looks like a loopback one is refused`() {
        // The name has to BE the loopback name, not start with it: a host
        // called `localhost.example.com` is somebody else's host.
        assertFalse(SyncIngressAddress.isTransportSafe("http://localhost.example.com"))
        assertFalse(SyncIngressAddress.isTransportSafe("http://127.0.0.1.example.com"))
    }

    @Test
    fun `a scheme in another case is the scheme it names`() {
        // A scheme is case-insensitive, so `HTTPS` is HTTPS - and it must not
        // be read as an unknown scheme that skips the rule, nor as a plain
        // HTTP one that sends the token in the open.
        assertTrue(SyncIngressAddress.isTransportSafe("HTTPS://ingress.example.com"))
        assertFalse(SyncIngressAddress.isTransportSafe("HTTP://ingress.example.com"))
    }

    @Test
    fun `an address that is not an address is refused`() {
        assertFalse(SyncIngressAddress.isTransportSafe(""))
        assertFalse(SyncIngressAddress.isTransportSafe("   "))
        assertFalse(SyncIngressAddress.isTransportSafe("ingress.example.com"))
        assertFalse(SyncIngressAddress.isTransportSafe("ftp://ingress.example.com"))
        assertFalse(SyncIngressAddress.isTransportSafe("https://"))
        assertFalse(SyncIngressAddress.isTransportSafe("http:// ingress.example.com"))
    }

    @Test
    fun `an address that carries credentials is refused`() {
        // The host of `http://localhost@example.com` is `example.com`, and an
        // address that hides its host behind a name is not an address this
        // transport may send a token to.
        assertFalse(SyncIngressAddress.isTransportSafe("http://localhost@example.com"))
        assertFalse(SyncIngressAddress.isTransportSafe("https://user:pass@ingress.example.com"))
    }

    @Test
    fun `an address that carries a query or a fragment is refused`() {
        // The address is a BASE address: the transport appends the path to it.
        // An address that already carries a query or a fragment would swallow
        // the path - the request would go to `/sync/v1/push?token=x`, which
        // is not the endpoint at all - and the app would keep sending to an
        // address that cannot be reached.
        assertFalse(SyncIngressAddress.isTransportSafe("https://ingress.example.com?token=x"))
        assertFalse(SyncIngressAddress.isTransportSafe("https://ingress.example.com#section"))
        assertFalse(SyncIngressAddress.isTransportSafe("https://ingress.example.com/sync?token=x"))
        assertFalse(SyncIngressAddress.isTransportSafe("https://ingress.example.com/sync#section"))
        assertNotNull(SyncIngressAddress.refusal("https://ingress.example.com?token=x"))
        assertNotNull(SyncIngressAddress.refusal("https://ingress.example.com#section"))
    }
}
