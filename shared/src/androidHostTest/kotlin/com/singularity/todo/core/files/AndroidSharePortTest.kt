package com.singularity.todo.core.files

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Tests for [AndroidSharePort] — the Android share.
 *
 * The port hands the text to the system chooser, so the test asks the chooser what it
 * was given: the action, the MIME type, and the text and subject extras. A share that
 * carried no text, or carried it as a URI, would look the same on the screen and reach
 * a receiving app with nothing in it.
 *
 * The context is wrapped so the started intent is recorded rather than dispatched: the
 * test is about what the port asked for, not about what a receiving app does with it.
 */
@RunWith(RobolectricTestRunner::class)
class AndroidSharePortTest {
    private val application: Application get() = ApplicationProvider.getApplicationContext()

    private class RecordingContext(base: Context, private val failure: Throwable? = null) : ContextWrapper(base) {
        val started = mutableListOf<Intent>()

        override fun startActivity(intent: Intent) {
            started += intent
            failure?.let { throw it }
        }
    }

    @Test
    fun `the chooser carries the text as text, with the title as the subject`() {
        val context = RecordingContext(application)
        val port = AndroidSharePort(context)

        val outcome = port.shareText("Pay the rent", "Pay the rent\n\nBefore the 5th")

        assertEquals(ShareOutcome.Shared, outcome)
        assertEquals(1, context.started.size)

        val chooser = context.started.single()
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)

        @Suppress("DEPRECATION")
        val send = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("text/plain", send.type)
        assertEquals("Pay the rent\n\nBefore the 5th", send.getStringExtra(Intent.EXTRA_TEXT))
        assertEquals("Pay the rent", send.getStringExtra(Intent.EXTRA_SUBJECT))
    }

    @Suppress("DEPRECATION") // the chooser's parcelable extras are read the old way, which is what the platform answers
    @Test
    fun `the shared text is plain text, not a URI`() {
        val context = RecordingContext(application)
        val port = AndroidSharePort(context)

        port.shareText("Pay the rent", "Pay the rent\n\nBefore the 5th")

        @Suppress("DEPRECATION")
        val send = context.started.single().getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertTrue(send.getStringExtra(Intent.EXTRA_TEXT)!!.contains("Before the 5th"))
        assertNull(
            "the shared text must not travel as a URI",
            send.getParcelableExtra<android.os.Parcelable>(Intent.EXTRA_STREAM),
        )
    }

    @Test
    fun `a device with no app that takes text is reported as unsupported`() {
        val context = RecordingContext(application, failure = ActivityNotFoundException("no handler"))
        val port = AndroidSharePort(context)

        val outcome = port.shareText("Pay the rent", "Pay the rent")

        assertEquals(ShareOutcome.Unsupported, outcome)
    }

    @Test
    fun `a share the platform refuses is reported as a failure`() {
        val context = RecordingContext(application, failure = SecurityException("not allowed"))
        val port = AndroidSharePort(context)

        val outcome = port.shareText("Pay the rent", "Pay the rent")

        assertTrue("the refusal was not reported: $outcome", outcome is ShareOutcome.Failed)
    }

    @Test
    fun `a chooser that fails in a way nobody expected is reported as a failure`() {
        val context = RecordingContext(application, failure = IllegalStateException("the chooser could not be shown"))
        val port = AndroidSharePort(context)

        val outcome = port.shareText("Pay the rent", "Pay the rent")

        assertTrue("the failure was not reported: $outcome", outcome is ShareOutcome.Failed)
        assertTrue(
            "the reason was lost: ${(outcome as ShareOutcome.Failed).reason}",
            (outcome as ShareOutcome.Failed).reason.contains("the chooser could not be shown"),
        )
    }
}
