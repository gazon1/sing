package com.singularity.todo.sync.ingress

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The vocabulary the ingress answers in.
 *
 * ## What is being checked
 *
 * That the answer stays inside the list. A code the ingress knows is
 * answered with itself; a code it does not know is answered with the
 * generic one, whatever it says - so a refusal that is new, or a code that
 * carries something in it, cannot reach the caller as itself.
 */
@Tag("fast")
class SyncIngressCodeTest {
    @Test
    fun `a code the ingress knows is answered with itself`() {
        SyncIngressCode.ALL.forEach { code ->
            assertEquals(code, SyncIngressCode.of(code))
        }
    }

    @Test
    fun `a code the ingress does not know is answered with the generic one`() {
        assertEquals(
            SyncIngressCode.REFUSED,
            SyncIngressCode.of("sync.a_code_this_ingress_does_not_know"),
        )
    }

    @Test
    fun `a code that carries something in it is not answered with itself`() {
        // The code of a refusal is a stable identifier, but nothing stops the
        // model from putting something into one. The ingress does not pass it
        // on unless it is one of its own.
        assertEquals(
            SyncIngressCode.REFUSED,
            SyncIngressCode.of("sync.patch_without_clock: the-callers-own-text"),
        )
    }

    @Test
    fun `a failure is built with a code the ingress may answer with`() {
        // The failure is the thing the route answers with, so the code it
        // carries is normalized: there is no way to build a failure that
        // would answer with something outside the vocabulary.
        assertEquals(
            SyncIngressCode.REFUSED,
            SyncIngressFailure.of(status = 400, code = "sync.something_else").code,
        )
        assertEquals(
            SyncIngressCode.UNKNOWN_DOCUMENT_TYPE,
            SyncIngressFailure.of(status = 400, code = SyncIngressCode.UNKNOWN_DOCUMENT_TYPE).code,
        )
    }

    @Test
    fun `every code the ingress may answer with is namespaced to the sync domain`() {
        assertTrue(
            SyncIngressCode.ALL.all { it.startsWith("sync.") },
            "a refusal code is a domain code: it is grouped with the other sync failures",
        )
    }
}
