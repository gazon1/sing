package com.singularity.todo.core.files

import io.qameta.allure.Epic
import io.qameta.allure.Feature
import org.junit.jupiter.api.Tag
import java.awt.HeadlessException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Tests for [JvmSharePort] — the Desktop share.
 *
 * The Desktop has no system share sheet, so the port's only honest move is the
 * clipboard — and the outcome has to say so, so the caller can tell the user the text
 * was copied rather than that it was shared. The clipboard is injected, so the headless
 * case (the one that has to be right) is reachable from a test that needs no screen.
 *
 * The `mailto:` composer the port used to open is gone on purpose: it is not a share,
 * and it looked like one.
 */
@Tag("fast")
@Epic("Core")
@Feature("Files")
class JvmSharePortTest {
    @Test
    fun `a copied text is reported as copied to the clipboard`() {
        val copied = mutableListOf<String>()
        val port = JvmSharePort { text -> copied += text }

        val outcome = port.shareText("Pay the rent", "Pay the rent\n\nBefore the 5th")

        assertEquals(ShareOutcome.CopiedToClipboard, outcome)
    }

    @Test
    fun `the text that is copied is the text that was shared, not the title`() {
        val copied = mutableListOf<String>()
        val port = JvmSharePort { text -> copied += text }

        port.shareText("Pay the rent", "Pay the rent\n\nBefore the 5th")

        assertEquals(listOf("Pay the rent\n\nBefore the 5th"), copied)
    }

    @Test
    fun `a desktop with no display is reported as unsupported`() {
        val port = JvmSharePort { throw HeadlessException("No headless display") }

        val outcome = port.shareText("Pay the rent", "Pay the rent")

        assertEquals(ShareOutcome.Unsupported, outcome)
    }

    @Test
    fun `a clipboard that is not available is reported as a failure`() {
        val port = JvmSharePort { throw IllegalStateException("Clipboard is busy") }

        val outcome = port.shareText("Pay the rent", "Pay the rent")

        val failure = assertIs<ShareOutcome.Failed>(outcome)
        assertTrue(failure.reason.contains("Clipboard is busy"), "the reason was lost: ${failure.reason}")
    }

    @Test
    fun `an unexpected failure is reported as a failure, not swallowed`() {
        val port = JvmSharePort { throw RuntimeException("The clipboard exploded") }

        val outcome = port.shareText("Pay the rent", "Pay the rent")

        val failure = assertIs<ShareOutcome.Failed>(outcome)
        assertTrue(failure.reason.contains("The clipboard exploded"), "the reason was lost: ${failure.reason}")
    }

    @Test
    fun `a failure without a message still carries a reason`() {
        val port = JvmSharePort { throw RuntimeException() }

        val outcome = port.shareText("Pay the rent", "Pay the rent")

        val failure = assertIs<ShareOutcome.Failed>(outcome)
        assertTrue(failure.reason.isNotBlank(), "the failure carries no reason")
    }
}
