package com.singularity.todo.ui

import android.content.Intent
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import com.singularity.todo.MainActivity
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.testing.InstrumentedTestBase
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The back gesture on the search screen (#3301).
 *
 * ## What is at stake
 *
 * The search screen used to register a back handler of its own, and a handler
 * registered later wins: the platform's back gesture went to the screen's
 * handler, which only reacts when the finger is lifted. Nothing moved while the
 * finger moved — the swipe showed no preview and the pop happened at the end.
 *
 * The search screen asks nothing when the back press arrives — there is no draft
 * to discard and no unsaved work to confirm — so the handler is gone and the
 * navigation owns the press: it previews the pop and lets it follow the finger.
 *
 * ## What the test proves
 *
 * Two things, and they are the two the change depends on:
 *
 * - the pop is **previewed**: while the finger is down, the screen is drawn
 *   differently — the navigation draws the search screen smaller and lets the
 *   scene behind it come through;
 * - the pop is delivered **once**: the completed gesture leaves the search
 *   screen and lands on the tab that was under it. A second pop would have gone
 *   from the tab's root — which is the app's own root — and closed the app.
 *
 * ## Why the proof is a picture and not the tree
 *
 * The preview is a drawing: the navigation draws the scene that is being popped
 * smaller and lets the scene behind it come through. The accessibility tree is
 * a snapshot of the semantics, and the semantics of a screen that is being
 * scaled do not change — so the tree keeps reporting the resting screen for as
 * long as the animation runs. The proof is therefore taken from the picture of
 * the screen, the same way the task detail's preview is proven.
 *
 * ## What the test needs
 *
 * A gesture-navigation device: the back *gesture* is what the platform turns
 * into progress events, and a three-button device has no such gesture to turn.
 * The test skips itself there rather than pretending to have measured
 * something.
 *
 * The keyboard has to be out of the way first: while it is up, the back press
 * is the keyboard's — that is the platform's contract — and the screen's own
 * handler is registered for exactly that case.
 */
@RunWith(AndroidJUnit4::class)
@LargeTest
class SearchPredictiveBackTest : InstrumentedTestBase() {
    /**
     * The machinery of the injected back gesture.
     *
     * It is shared with the task detail's preview and the nested graph's root
     * exit: the threshold of the preview is a measurement, and a measurement
     * that two files hold separately is a measurement with two answers.
     */
    private val driver by lazy { BackGestureDriver(device) }

    @Before
    fun unlockTheScreen() {
        // A locked screen answers the first tap with itself, and the test would
        // then measure the lock screen instead of the search screen.
        device.executeShellCommand("input keyevent KEYCODE_WAKEUP")
        device.executeShellCommand("input keyevent 82") // KEYCODE_MENU = unlock
    }

    /**
     * The completed gesture previews the pop and leaves the search screen once.
     */
    @Test
    fun the_back_gesture_on_the_search_screen_previews_the_pop_and_leaves_it_once() {
        assumeTrue(
            "the device is not in gesture navigation: it has no back gesture to preview",
            device.isGestureNavigation(),
        )

        val scenario = launchApp()
        try {
            openSearch()
            dismissTheKeyboard()

            // What the search screen looks like while nothing moves. The preview is
            // a *picture* — the screen is drawn smaller and the scene behind it
            // comes through — and the picture is what the proof is taken from.
            val resting = restingBand()

            // The finger goes in and stays there: the preview has to be on screen
            // while the finger is unambiguously still down.
            val gesture = driver.runBackGesture(holdMs = PREVIEW_HOLD_MS)
            val previewed =
                driver.awaitChangedRatio(resting, PREVIEW_DEADLINE_MS, probeName = "searchPopProbe") >=
                    BackGestureDriver.PREVIEW_CHANGE_RATIO
            gesture.join()

            assertTrue(
                "the search pop was never previewed while the finger was down. " +
                    device.diagnostics(),
                previewed,
            )

            // The gesture was completed, so the pop was performed: the search
            // screen is gone.
            assertTrue(
                "the search screen was not left after the completed gesture. " +
                    device.diagnostics(),
                device.wait(Until.gone(By.res(TestTags.SEARCH_INPUT)), TAB_TIMEOUT_MS),
            )

            // And it was left *once*: the shell is back on the tab that was under
            // the search screen. A second pop would have gone from that tab's
            // root — the app's own root — and closed the app.
            assertTrue(
                "the shell did not return to the screen under the search screen. " +
                    device.diagnostics(),
                awaitShellTitle(AGENDA_TITLE, TAB_TIMEOUT_MS),
            )
        } finally {
            scenario.close()
        }
    }

    /**
     * Opens the app and waits for its shell.
     */
    private fun launchApp(): ActivityScenario<MainActivity> {
        val intent =
            Intent(
                ApplicationProvider.getApplicationContext(),
                MainActivity::class.java,
            )
        val scenario = ActivityScenario.launch<MainActivity>(intent)
        device.awaitShell()
        return scenario
    }

    /**
     * Opens the search screen from the app menu and waits for its field.
     *
     * The search is a top-level destination of its own, opened over the tab that
     * was on screen — that tab is what the pop has to land on.
     */
    private fun openSearch() {
        device.tapTag(TODAY_TAB)
        device.tapTag(TestTags.NAV_MENU_BUTTON)
        device.tapTag(TestTags.MENU_QUICK_SEARCH)
        device.awaitTag(TestTags.SEARCH_INPUT, "the search field", TAB_TIMEOUT_MS)
        // The scene has to have come to rest before its picture is taken: a
        // picture of a screen that is still moving is a picture of the move.
        device.waitForIdle()
    }

    /**
     * Puts the keyboard away.
     *
     * While the keyboard is up, the back press is the keyboard's — the platform's
     * contract, and the app follows it. The gesture that pops is the one *after*
     * the keyboard is gone, so the keyboard has to be gone before the gesture is
     * injected.
     *
     * The keyboard is *waited for* before it is dismissed: the field asks for the
     * focus itself, so the keyboard is usually already up, but on an emulator it
     * can arrive seconds later — and a dismissal that ran before the keyboard
     * arrived would leave the keyboard to swallow the gesture that follows. An
     * image that has no keyboard at all is not a failure: the test needs no
     * keyboard, it needs no keyboard.
     */
    private fun dismissTheKeyboard() {
        // A tap on the field is harmless when the keyboard is already up, and it
        // is what makes the keyboard appear on a device where the focus request
        // alone did not raise it.
        device.findObject(By.res(TestTags.SEARCH_INPUT))?.click()
        awaitKeyboardUp(KEYBOARD_TIMEOUT_MS)
        repeat(KEYBOARD_DISMISS_ATTEMPTS) {
            if (!keyboardIsUp()) return
            device.tapBack()
            SystemClock.sleep(KEYBOARD_SETTLE_MS)
        }
        assertTrue(
            "the keyboard is still up: the gesture that follows would close it " +
                "instead of popping. " + device.diagnostics(),
            awaitKeyboardStaysDown(KEYBOARD_SETTLE_MS),
        )
    }

    /**
     * Whether the keyboard is on the screen.
     *
     * The keyboard's own window is not in the app's semantics tree, so the
     * device is the only thing that can say whether it is up.
     */
    private fun keyboardIsUp(): Boolean =
        device.executeShellCommand("dumpsys input_method").contains("mInputShown=true")

    /**
     * Waits for the keyboard to come onto the screen.
     *
     * @param timeoutMs how long the keyboard may be given to come.
     * @return whether it came.
     */
    private fun awaitKeyboardUp(timeoutMs: Long): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (keyboardIsUp()) return true
            SystemClock.sleep(POLL_MS)
        }
        return keyboardIsUp()
    }

    /**
     * Waits for the keyboard to stay off the screen.
     *
     * An IME can restart its input session right after the press that closed it
     * and show itself again, and a keyboard that comes back takes the gesture
     * that follows.
     *
     * @param durationMs how long the keyboard has to stay down.
     * @return whether it stayed down.
     */
    private fun awaitKeyboardStaysDown(durationMs: Long): Boolean {
        val deadline = SystemClock.uptimeMillis() + durationMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (keyboardIsUp()) return false
            SystemClock.sleep(POLL_MS)
        }
        return !keyboardIsUp()
    }

    /**
     * The band of the screen that holds the search field.
     *
     * It is a wide band of the scene that is being scaled, and it belongs to the
     * search screen rather than to the shell around it.
     */
    private fun restingBand(): ScreenBand {
        // The node of the field is replaced when the scene is laid out again — and
        // putting the keyboard away lays the scene out again — and a replaced node
        // throws when its bounds are asked for. The lookup is therefore repeated
        // until a node that is still alive hands its bounds over.
        device.waitForIdle()
        repeat(BAND_ATTEMPTS) {
            val field = device.awaitTag(TestTags.SEARCH_INPUT, "the search field", TAB_TIMEOUT_MS)
            val band = runCatching { driver.bandOf(field) }.getOrNull()
            if (band != null) return driver.restingBand(band)
            SystemClock.sleep(BAND_RETRY_MS)
        }
        throw AssertionError("the search field's band could not be read")
    }

    /**
     * Waits for the shell's bar to show [expected].
     *
     * @param expected the title the bar has to end up with.
     * @param timeoutMs how long the bar is given to get there.
     * @return whether it did.
     */
    private fun awaitShellTitle(
        expected: String,
        timeoutMs: Long,
    ): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            val title = device.findObject(By.res(TestTags.SHELL_BAR_TITLE))?.text
            if (title == expected) return true
            SystemClock.sleep(POLL_MS)
        }
        return device.findObject(By.res(TestTags.SHELL_BAR_TITLE))?.text == expected
    }

    private companion object {
        /** The title of the tab the search screen was opened over. */
        private const val AGENDA_TITLE = "Today"

        /** How often the screen is looked at while the finger is down. */
        private const val POLL_MS = 100L

        /** How often the search field is looked for before the test gives up. */
        private const val BAND_ATTEMPTS = 3

        /** How long the test waits between two attempts at the field's band. */
        private const val BAND_RETRY_MS = 300L

        /** How often the keyboard is dismissed before the test gives up. */
        private const val KEYBOARD_DISMISS_ATTEMPTS = 3

        /** How long the keyboard is given to leave the screen. */
        private const val KEYBOARD_SETTLE_MS = 1_500L

        /** How long the keyboard is given to come onto the screen. */
        private const val KEYBOARD_TIMEOUT_MS = 12_000L

        /**
         * How long the finger rests at the far end while the preview is looked at.
         *
         * The finger has to stay down for as long as the proof may take: the
         * picture of the screen is not free, and a finger that is lifted early
         * takes the preview with it.
         */
        private const val PREVIEW_HOLD_MS = 8_000L

        /** How long the preview may be looked for while the finger is down. */
        private const val PREVIEW_DEADLINE_MS = 6_000L
    }
}
