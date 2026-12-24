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
 */
@Tag("slow")
@Tag("slow:compose")
class NegativeFocusAssertionTest {
    @Test
    fun `the negative assertion does not pass on a screen that takes the focus`() =
        runIsolatedComposeTest {
            setContent { field(asksForFocus = true) }

            val failure = runCatching { assertTagNotFocused(TAG) }.exceptionOrNull()

            assertNotNull(
                failure,
                "the negative assertion must not pass on a screen that takes the focus",
            )
            // The screen's answer is known once the settle is over, so the
            // violation is reported at once. A timeout would say the screen
            // *eventually* took the focus, which is a different — and wrong —
            // claim about a screen that took it on the first frame.
            assertFalse(
                failure is ComposeTimeoutException,
                "the negative assertion must fail at once, not after waiting out a timeout: ${failure.message}",
            )
            assertTrue(
                failure.message.orEmpty().contains(TAG),
                "the failure must name the field it is about; it said: ${failure.message}",
            )
        }

    @Test
    fun `the negative assertion does not pass before a deferred request has been applied`() =
        runIsolatedComposeTest {
            // The screen asks for the focus a frame later — the way a screen
            // whose state arrives late does. The request is already made when
            // the field appears; only the frame it lands in is later.
            setContent { field(asksForFocus = false, asksOnTheNextFrame = true) }

            val failure = runCatching { assertTagNotFocused(TAG) }.exceptionOrNull()

            assertNotNull(
                failure,
                "the negative assertion must not pass before the deferred request has been applied",
            )
        }

    @Test
    fun `the negative assertion passes on a screen that does not ask for the focus`() =
        runIsolatedComposeTest {
            setContent { field(asksForFocus = false) }

            assertTagNotFocused(TAG)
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
    }
}
