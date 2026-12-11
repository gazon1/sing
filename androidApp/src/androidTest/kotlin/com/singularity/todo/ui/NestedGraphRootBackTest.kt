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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The back gesture at the root of a nested graph (#3299).
 *
 * ## What is at stake
 *
 * A nested graph has its own back stack, and the graph used to install a handler
 * of its own for the root pop. A handler registered later wins, so the graph's
 * handler took the gesture away from the navigation that owns the outer stack —
 * and the outer pop lost its preview: the screen only changed when the finger
 * was lifted, if it changed at all.
 *
 * The handlers are gone now (the six graphs were audited and cleaned up), and
 * the navigation owns the back gesture everywhere. What is left to prove is the
 * behaviour itself, on a device that has the gesture.
 *
 * ## The graph under test
 *
 * The projects graph, opened from the app menu. It is the clearest of the
 * nested graphs for this purpose: the graph draws a list of projects with a
 * search field of its own, so the screen that is being previewed is
 * unmistakable, and the shell's bar says "Projects" while the graph is on top
 * and the name of the tab underneath it once the graph is left.
 *
 * The graph is at its root here: the menu opens it at its start route, the list
 * of projects. That is the only place where the gesture can mean "leave the
 * graph" — one entry deeper, the gesture pops that entry instead, and the
 * graph stays.
 *
 * ## Why the proof is a picture and not the tree
 *
 * The preview is a drawing: the navigation draws the scene that is being
 * popped smaller and lets the scene behind it come through. The accessibility
 * tree is a snapshot of the semantics, and the semantics of a screen that is
 * being scaled do not change — so the tree keeps reporting the resting screen
 * for as long as the animation runs. The proof is therefore taken from the
 * picture of the screen, the same way the task detail's preview is proven.
 *
 * The band that is measured is the graph's own search field: a wide band of
 * the scene that is being scaled, and part of the nested graph rather than of
 * the shell around it.
 *
 * ## Why a preview at the root can only be the outer pop
 *
 * The nested graph's own handler is disabled at its root — there is nothing
 * behind the root entry to pop — so the navigation that owns the *outer* stack
 * is the one that takes the gesture. A preview at the root of the graph is
 * therefore the outer pop's preview, and there is no other pop it could be.
 * The test then checks what the completed gesture did: the graph is gone and
 * the shell's bar names the screen underneath it again.
 *
 * ## What the test needs
 *
 * A gesture-navigation device: the back *gesture* is what the platform turns
 * into progress events, and a three-button device has no such gesture to turn.
 * The test skips itself there rather than pretending to have measured
 * something.
 */
@RunWith(AndroidJUnit4::class)
@LargeTest
class NestedGraphRootBackTest : InstrumentedTestBase() {
    /**
     * The machinery of the injected back gesture.
     *
     * It is shared with the task detail's preview: the threshold of the preview
     * is a measurement, and a measurement that two files hold separately is a
     * measurement with two answers.
     */
    private val driver by lazy { BackGestureDriver(device) }

    @Before
    fun unlockTheScreen() {
        // A locked screen answers the first tap with itself, and the test would
        // then measure the lock screen instead of the shell.
        device.executeShellCommand("input keyevent KEYCODE_WAKEUP")
        device.executeShellCommand("input keyevent 82") // KEYCODE_MENU = unlock
    }

    /**
     * The completed gesture previews the outer pop and leaves the graph.
     *
     * The finger goes in from the edge and stays there. While it is down, the
     * graph has to be drawn differently — that is the preview, and it is the
     * only thing the app can be doing with the gesture, because the graph's
     * own handler is disabled at its root.
     *
     * When the finger is lifted, the outer pop is performed: the graph is
     * gone and the shell's bar names the screen underneath it again.
     */
    @Test
    fun the_back_gesture_at_the_root_of_a_nested_graph_previews_and_leaves_the_graph() {
        assumeTrue(
            "the device is not in gesture navigation: it has no back gesture to preview",
            device.isGestureNavigation(),
        )

        val scenario = launchApp()
        try {
            openProjectsGraph()

            // The graph is on top and it is at its root: the shell's bar names the
            // graph, and the graph's own list is on screen.
            assertEquals(
                "the projects graph is not on top. ${device.diagnostics()}",
                PROJECTS_TITLE,
                shellTitle(),
            )

            // What the graph looks like while nothing moves. The preview is a
            // *picture* — the scene is drawn smaller and the scene behind it comes
            // through — and the picture is what the proof is taken from.
            val resting = restingBand()

            // The finger goes in and stays there: the preview has to be on screen
            // while the finger is unambiguously still down.
            val gesture = driver.runBackGesture(holdMs = PREVIEW_HOLD_MS)
            val previewed =
                driver.awaitChangedRatio(resting, PREVIEW_DEADLINE_MS, probeName = "rootExitProbe") >=
                    BackGestureDriver.PREVIEW_CHANGE_RATIO
            gesture.join()

            assertTrue(
                "the outer pop was never previewed while the finger was down. " +
                    device.diagnostics(),
                previewed,
            )

            // The gesture was completed, so the outer pop was performed: the graph
            // is gone.
            assertTrue(
                "the nested graph was not left after the completed gesture. " +
                    device.diagnostics(),
                device.wait(Until.gone(By.res(TestTags.PROJECTS_SEARCH_INPUT)), TAB_TIMEOUT_MS),
            )

            // And the shell is back on the screen that was underneath the graph.
            assertTrue(
                "the shell did not return to the screen under the nested graph. " +
                    device.diagnostics(),
                awaitShellTitle(AGENDA_TITLE, TAB_TIMEOUT_MS),
            )
        } finally {
            scenario.close()
        }
    }

    /**
     * The cancelled gesture leaves the nested graph and its route unchanged.
     *
     * The finger goes in, comes back to the edge, and is lifted there: the
     * platform calls that a cancelled back, the preview goes away, and nothing
     * is popped. The graph has to stay exactly as it was — the same graph, the
     * same route inside it — and the shell's bar has to go on naming the graph.
     *
     * The gesture is proven live first: a gesture that never started cannot be
     * cancelled, and the assertion below would hold for a screen that was never
     * touched.
     */
    @Test
    fun a_cancelled_back_gesture_leaves_the_nested_graph_unchanged() {
        assumeTrue(
            "the device is not in gesture navigation: it has no back gesture to preview",
            device.isGestureNavigation(),
        )

        val scenario = launchApp()
        try {
            openProjectsGraph()
            val resting = restingBand()

            val gesture = driver.runBackGesture(holdMs = CANCEL_HOLD_MS, comeBack = true)

            // The gesture was live: the graph was drawn differently while the
            // finger was down. A graph that never moved means there was no
            // gesture to cancel.
            //
            // The measurement is taken first and asserted after the gesture has
            // been joined: a failed assertion must not leave the gesture thread
            // injecting touch events into a closed activity.
            val previewed =
                driver.awaitChangedRatio(resting, CANCEL_DEADLINE_MS, probeName = "cancelProbe") >=
                    BackGestureDriver.PREVIEW_CHANGE_RATIO
            gesture.join()

            assertTrue(
                "the back gesture never became live — the cancellation below would " +
                    "prove nothing. " + device.diagnostics(),
                previewed,
            )

            // The graph is still there, at the same route: its own list is on
            // screen, and the shell's bar still names the graph rather than the
            // screen underneath it.
            assertNotNull(
                "the cancelled gesture left the nested graph. " + device.diagnostics(),
                device.findObject(By.res(TestTags.PROJECTS_SEARCH_INPUT)),
            )
            assertEquals(
                "the cancelled gesture changed the nested graph's route. " +
                    device.diagnostics(),
                PROJECTS_TITLE,
                shellTitle(),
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
     * Opens the projects graph from the app menu and waits for its list.
     *
     * The menu sheet is a scrolling column, so the entry is scrolled into view
     * before it is tapped — the same way the navigation smoke test reaches the
     * menu's destinations.
     */
    private fun openProjectsGraph() {
        device.tapTag(TODAY_TAB)
        device.tapTag(TestTags.NAV_MENU_BUTTON)
        device.awaitTag(TestTags.MENU_SHEET, "the app menu sheet", TAB_TIMEOUT_MS)
        device.menuEntry(TestTags.MENU_ALL_PROJECTS).tap()
        device.awaitTag(
            TestTags.PROJECTS_SEARCH_INPUT,
            "the projects list's search field",
            TAB_TIMEOUT_MS,
        )
        // The scene has to have come to rest before its picture is taken: a
        // picture of a screen that is still moving is a picture of the move.
        device.waitForIdle()
    }

    /**
     * The band of the screen that holds the graph's own search field.
     *
     * It is a wide band of the scene that is being scaled, and it belongs to the
     * nested graph rather than to the shell around it.
     */
    private fun restingBand(): ScreenBand {
        val field =
            device.awaitTag(
                TestTags.PROJECTS_SEARCH_INPUT,
                "the projects list's search field",
                TAB_TIMEOUT_MS,
            )
        return driver.restingBand(driver.bandOf(field))
    }

    /**
     * The title the shell's bar shows.
     *
     * A bar that is changing hands is a bar whose node is stale: the node the
     * tree handed out is gone by the time it is read, and the read throws
     * instead of answering. The bar is read again on the next round of the
     * wait, so a stale node is a "not yet", not a failure.
     *
     * @return the title, or null when the bar carries none.
     */
    private fun shellTitle(): String? =
        runCatching {
            device.findObject(By.res(TestTags.SHELL_BAR_TITLE))?.text
        }.getOrNull()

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
            if (shellTitle() == expected) return true
            SystemClock.sleep(POLL_MS)
        }
        return shellTitle() == expected
    }

    private companion object {
        /** The title the projects graph publishes to the shell's bar. */
        private const val PROJECTS_TITLE = "Projects"

        /** The title of the tab the graph was opened over. */
        private const val AGENDA_TITLE = "Today"

        /** How often the screen is looked at while the finger is down. */
        private const val POLL_MS = 100L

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

        /** How long the finger rests at the far end before it comes back. */
        private const val CANCEL_HOLD_MS = 8_000L

        /** How long the preview may be looked for while the finger is down. */
        private const val CANCEL_DEADLINE_MS = 6_000L
    }
}
