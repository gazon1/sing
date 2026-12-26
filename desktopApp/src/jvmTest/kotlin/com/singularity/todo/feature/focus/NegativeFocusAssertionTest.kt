@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.singularity.todo.feature.focus

import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeTimeoutException
import com.singularity.todo.core.ui.focus.RequestPrimaryInputFocus
import com.singularity.todo.test.helpers.assertTagNotFocused
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * What the negative focus assertion is worth.
 *
 * "This field does not hold the focus" is a claim about a *screen*, and it is
 * only a claim once the screen has finished the work it started: a screen that
 * asks for the focus asks for it from an effect, and the request lands a frame
 * after the field appears. A negative assertion read before that lands says the
 * field is not focused *yet* — which is true of every field on every screen,
 * and therefore says nothing at all.
 *
 * So the assertion has to be read after the settle. These tests are about that:
 * it must fail on a screen that takes the focus, it must fail on a screen that
 * takes it a frame later, and it must pass on a screen that does not ask.
 *
 * And a failure has to be the *right* failure. "The assertion failed" is not
 * the claim either — a field that never appeared fails the assertion too, and
 * that failure says the test looked in the wrong place, not that the screen
 * took the focus. So the failures these tests accept are the negative
 * assertion's own, by type and by wording, and the ones they reject are the
 * harness's "I could not find that field" and its timeout.
 */
@Tag("slow")
@Tag("slow:compose")
class NegativeFocusAssertionTest {
    @Test
    fun `the negative assertion does not pass on a screen that takes the focus`() =
        runIsolatedComposeTest {
            setContent { field(asksForFocus = true) }

            val failure = runCatching { assertTagNotFocused(TAG) }.exceptionOrNull()

            assertFocusViolation(failure)
        }

    @Test
    fun `the negative assertion does not pass before a deferred request has been applied`() =
        runIsolatedComposeTest {
            // The screen asks for the focus a frame later — the way a screen
            // whose state arrives late does. The request is already made when
            // the field appears; only the frame it lands in is later.
            setContent { field(asksForFocus = false, asksOnTheNextFrame = true) }

            val failure = runCatching { assertTagNotFocused(TAG) }.exceptionOrNull()

            assertFocusViolation(failure)
        }

    @Test
    fun `the negative assertion passes on a screen that does not ask for the focus`() =
        runIsolatedComposeTest {
            setContent { field(asksForFocus = false) }

            assertTagNotFocused(TAG)
        }

    @Test
    fun `a field that is not there is not a focus policy violation`() =
        runIsolatedComposeTest {
            // The field is never composed, so the assertion cannot read the
            // focus: it fails on the *wait*, not on the policy.
            setContent { field(asksForFocus = false) }

            val failure = runCatching { assertTagNotFocused(MISSING_TAG) }.exceptionOrNull()

            assertNotNull(
                failure,
                "the assertion must fail when the field is not there at all",
            )
            assertFalse(
                failure is IllegalStateException,
                "a field that is not there fails the wait, not the focus policy; it said: " +
                    "${failure::class.simpleName}: ${failure.message}",
            )

            // And the check these tests use must not accept that failure as a
            // violation: a green test must mean the screen took the focus.
            val rejection = runCatching { assertFocusViolation(failure) }.exceptionOrNull()

            assertNotNull(
                rejection,
                "a failure to find the field must not pass as a focus policy violation: " +
                    "${failure::class.simpleName}: ${failure.message}",
            )
        }

    /**
     * The failure the negative focus assertion raises, and only that one.
     *
     * The assertion reports the violation with `check`, so the failure is an
     * [IllegalStateException] that names the field. A timeout — the harness
     * gave up waiting — and an [AssertionError] — the harness could not find
     * the field — are failures of the *test*, not of the screen, and are
     * rejected here.
     */
    private fun assertFocusViolation(failure: Throwable?) {
        assertNotNull(
            failure,
            "the negative assertion must not pass on a screen that takes the focus",
        )
        assertFalse(
            failure is ComposeTimeoutException,
            "the negative assertion must fail at once, not after waiting out a timeout: " +
                "${failure.message}",
        )
        assertTrue(
            failure.message.orEmpty().contains(TAG),
            "the failure must name the field it is about; it said: ${failure.message}",
        )
        assertTrue(
            failure is IllegalStateException,
            "the failure must be the negative focus assertion's own violation, not a failure " +
                "to find the field: ${failure::class.simpleName}: ${failure.message}",
        )
    }

    @Composable
    private fun field(
        asksForFocus: Boolean,
        asksOnTheNextFrame: Boolean = false,
    ) {
        val requester = FocusRequester()
        if (asksOnTheNextFrame) {
            LaunchedEffect(requester) {
                withFrameNanos { }
                requester.requestFocus()
            }
        } else {
            // The policy's own request, not a look-alike: the screen asks for
            // the focus through the same call the app's screens use.
            RequestPrimaryInputFocus(requester, enabled = asksForFocus)
        }
        TextField(
            value = "",
            onValueChange = {},
            modifier = Modifier.focusRequester(requester).testTag(TAG),
        )
    }

    private companion object {
        const val TAG = "negative_focus_field"
        const val MISSING_TAG = "negative_focus_field_that_is_not_there"
    }
}
