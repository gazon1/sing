package com.singularity.todo.core.linkpreview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

/**
 * The Android link-preview DNS hook, fed answers the system resolver would never
 * hand back on demand.
 *
 * ## What is at stake
 *
 * The JVM test can drive the whole client against a loopback server because `localhost`
 * resolves to loopback there. On Android the same proof would depend on the machine's
 * resolver, and the interesting answers — "one public and one loopback", "none" — cannot
 * be asked of it at all. So this test drives the production [vettedDns] with a resolver
 * it chooses, and checks the decision the hook makes for each answer. The hook is the
 * security-relevant half; the OkHttp engine calling it is OkHttp's own contract.
 *
 * ## Why a JUnit4 class
 *
 * `androidHostTest` runs Robolectric, which is a JUnit4 runner.
 */
class LinkPreviewDnsHookTest {
    private fun ip(text: String): InetAddress = InetAddress.getByName(text)

    @Test
    fun `a loopback answer is refused`() {
        val dns = vettedDns { arrayOf(ip("127.0.0.1")) }
        assertTrue(dns.lookup("example.test").isEmpty())
    }

    @Test
    fun `a mixed public and private answer is refused whole`() {
        // The connection may land on either address, so one bad address refuses the name.
        val dns = vettedDns { arrayOf(ip("93.184.216.34"), ip("10.0.0.1")) }
        assertTrue(dns.lookup("example.test").isEmpty())
    }

    @Test
    fun `an empty answer is refused`() {
        val dns = vettedDns { emptyArray() }
        assertTrue(dns.lookup("example.test").isEmpty())
    }

    @Test
    fun `a public answer is passed through unchanged`() {
        val public = arrayOf(ip("93.184.216.34"))
        val dns = vettedDns { public }
        assertEquals(public.toList(), dns.lookup("example.test"))
    }
}
