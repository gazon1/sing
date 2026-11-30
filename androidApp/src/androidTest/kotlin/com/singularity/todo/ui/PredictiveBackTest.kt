package com.singularity.todo.ui

import android.content.Intent
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.uiautomator.By
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiObject2
import com.singularity.todo.MainActivity
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.feature.tasks.domain.model.TaskContextDeps
import com.singularity.todo.testing.InstrumentedTestBase
import com.singularity.todo.ui.step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.koin.dsl.module
import java.util.UUID
import java.util.regex.Pattern

/**
 * The back swipe on the task detail is *interactive* (#3292).
 *
 * ## What is asserted
 *
 * The task detail used to register its own back handler, and a handler registered
 * later wins: the platform's back gesture went to the screen's handler, which only
 * reacts when the finger is lifted. Nothing moved while the finger moved — the swipe
 * showed no preview and the pop happened at the end.
 *
 * The navigation's own handler is the one that previews the pop, so the test asserts
 * the *preview*, not the navigation: while the finger is still down, the detail has to
 * be drawn differently — the navigation draws the current entry smaller and lets the
 * scene behind it come through.
 *
 * The proof is taken from the *picture* of the screen, because that is where the
 * preview is: the accessibility tree is a snapshot of the semantics, and the semantics
 * of a detail that is being scaled do not change, so the tree keeps reporting the
 * resting screen for as long as the animation runs.
 *
 * The other two tests assert what the pop owes the screen: the title that was typed
 * has to be on disk when the detail leaves, and a gesture that is given up has to
 * leave the detail — and the title — exactly as they were.
 *
 * ## What the test needs
 *
 * A gesture-navigation device: the back *gesture* is what the platform turns into
 * progress events, and a three-button device has no such gesture to turn. The test
 * skips itself there rather than pretending to have measured something.
 *
 * ## Why the gesture is injected by hand
 *
 * `input swipe` goes in one direction only, and the cancellation the platform reports
 * is the pointer coming *back* to where it went in. So the gesture is injected as the
 * events it is: one down at the edge, the moves, one up.
 *
 * All the events share one down time, the way a real gesture's do. The platform's
 * back-gesture detector ignores a stream whose moves carry a different one: the
 * gesture is then a press and a release rather than a swipe, and no preview appears —
 * which is exactly what a hand-injected gesture that gets the down time wrong looks
 * like.
 *
 * The path is walked at the speed of a finger. A stream of moves that arrives in one
 * burst is read as a fling, and a fling is committed when the finger is lifted —
 * without the preview.
 */
@RunWith(AndroidJUnit4::class)
@LargeTest
class PredictiveBackTest : InstrumentedTestBase() {
    /**
     * The machinery of the injected back gesture.
     *
     * It is shared with the nested graph's root-exit test: the threshold of the
     * preview is a measurement, and a measurement that two files hold separately
     * is a measurement with two answers.
     */
    private val driver by lazy { BackGestureDriver(device) }

    @Test
    fun the_back_swipe_on_the_task_detail_previews_the_pop() {
        assumeTrue(
            "the device is not in gesture navigation: it has no back gesture to preview",
            device.isGestureNavigation(),
        )

        val title = "Predictive ${UUID.randomUUID().toString().take(8)}"
        val scenario = launchApp()
        try {
            createTask(title)
            val rowTag = TestTags.taskItem(title)
            openTaskDetail(rowTag)

            // The agenda behind the detail is not composed while the detail is open.
            // If it were, a task row would be on screen before the swipe and the
            // preview below would prove nothing.
            assertNull(
                "a task row is on screen while the detail is open — the preview " +
                    "assertion below would prove nothing. ${device.diagnostics()}",
                device.findObject(By.res(TASK_ROW)),
            )

            // What the detail looks like while nothing moves. The preview is a
            // *picture* — the detail is drawn smaller and the scene behind it
            // comes through — and the picture is what the proof is taken from.
            val restingBand = restingBand()

            // The finger goes in and stays there: the preview has to be on screen
            // while the finger is unambiguously still down.
            val gesture = runBackGesture(holdMs = PREVIEW_HOLD_MS)
            val previewed = awaitPreview(restingBand, PREVIEW_DEADLINE_MS)
            gesture.join()

            // The gesture ended with the pop: the detail is gone, the agenda is back.
            device.awaitTag(rowTag, "the agenda row after the back swipe", TAB_TIMEOUT_MS)
            assertTrue(
                "the agenda row was never previewed during the back swipe. ${device.diagnostics()}",
                previewed,
            )
        } finally {
            scenario.close()
            clearTaskEditorDrafts()
        }
    }

    /**
     * The title that was typed has to be on disk when the detail leaves.
     *
     * The title is edited in place, and its write can reach the disk two ways: the
     * debounce, or the flush that the pop owes the screen. Which of the two wrote
     * it is not what this test is about — what a person can see is that the title
     * they typed is the title that is there when they come back, and that is what
     * is asserted here: the pop, the reopen, the title.
     *
     * (The flush itself is pinned by the unit tests around the entry-local
     * disposal — `DraftSurvivesThePopTest` holds a write open while the entry is
     * destroyed and the screen that typed it is gone — and by
     * `TasksNavigatorBackTest`, which pins that a pop of one entry never touches
     * another entry's draft. What this test pins is the contract the person sees.)
     */
    @Test
    fun the_back_swipe_writes_the_title_before_the_detail_leaves() {
        assumeTrue(
            "the device is not in gesture navigation: it has no back gesture to preview",
            device.isGestureNavigation(),
        )

        val title = "Predictive ${UUID.randomUUID().toString().take(8)}"
        val renamed = "$title edited"
        val scenario = launchApp()
        try {
            createTask(title)
            openTaskDetail(TestTags.taskItem(title))

            // The title is a text until it is tapped: the tap opens the field, and
            // the field opens the keyboard.
            editTitleInDetail(renamed)

            // The keyboard is up, and the keyboard owns the back press while it is
            // up: the gesture closes it and leaves the screen alone. The gesture
            // that pops is the one after it.
            dismissKeyboardWithAGesture()

            // The gesture: in from the edge, released past the commit distance.
            runBackGesture().join()

            // The row comes back with the new title: the write landed.
            val renamedRow = awaitRowAcrossTabs(TestTags.taskItem(renamed))
            assertNotNull(
                "the renamed task is not on the agenda after the back swipe: the " +
                    "title did not survive the pop. ${device.diagnostics()}",
                renamedRow,
            )
            renamedRow!!.tap("the renamed agenda row")

            val field =
                device.awaitTag(
                    TestTags.TASK_EDITOR_TITLE_INPUT,
                    "the task detail's title input",
                    TAB_TIMEOUT_MS,
                )
            assertEquals(
                "the title that was typed did not survive the swipe",
                renamed,
                field.text,
            )
        } finally {
            scenario.close()
            clearTaskEditorDrafts()
        }
    }

    /**
     * A gesture that is given up has to change nothing.
     *
     * The finger goes in, comes back to the edge, and is lifted there: the platform
     * calls that a cancelled back, the preview goes away, and nothing is popped. The
     * detail has to stay exactly as it was — including the title that was typed and
     * not yet written.
     *
     * The debounce is given an hour for this test: the keyboard-dismiss gesture and
     * its settle wait take longer than the production debounce, so without this the
     * title could be persisted before the cancellation is tested and the assertion
     * would prove nothing about the in-memory draft surviving cancellation.
     */
    @Test
    fun a_cancelled_back_swipe_keeps_the_title() {
        assumeTrue(
            "the device is not in gesture navigation: it has no back gesture to preview",
            device.isGestureNavigation(),
        )

        val title = "Predictive ${UUID.randomUUID().toString().take(8)}"
        val renamed = "$title edited"
        val scenario = launchApp()
        val debounceOverride = module { single { TaskContextDeps(clock = get(), debounceMs = NO_DEBOUNCE_MS) } }
        try {
            createTask(title)
            // The debounce is overridden before the detail is opened, so the slot
            // the detail creates reads the long window. Without it the 1.5s
            // keyboard-settle wait would outlast the production debounce and the
            // title would be persisted before the cancellation was tested.
            GlobalContext.get().loadModules(listOf(debounceOverride), allowOverride = true)
            openTaskDetail(TestTags.taskItem(title))

            editTitleInDetail(renamed)
            dismissKeyboardWithAGesture()

            // What the detail looks like while nothing moves: the band of the
            // screen that holds the title.
            val restingBand = restingBand()

            val gesture = runBackGesture(holdMs = CANCEL_HOLD_MS, comeBack = true)

            // The gesture was live: the detail was drawn differently while the
            // finger was down. A detail that never moved means there was no
            // gesture to cancel.
            //
            // The measurement is taken first and asserted after the gesture has
            // been joined: a failed assertion must not leave the gesture thread
            // injecting touch events into a closed activity.
            val previewed = awaitShift(restingBand, CANCEL_DEADLINE_MS)
            gesture.join()

            assertTrue(
                "the back gesture never became live — the cancellation below would " +
                    "prove nothing. ${device.diagnostics()}",
                previewed,
            )

            val field =
                device.awaitTag(
                    TestTags.TASK_EDITOR_TITLE_INPUT,
                    "the task detail's title input",
                    TAB_TIMEOUT_MS,
                )
            assertEquals(
                "the cancelled gesture took the typed title with it",
                renamed,
                field.text,
            )
        } finally {
            GlobalContext.get().loadModules(
                listOf(module { single { TaskContextDeps(clock = get()) } }),
                allowOverride = true,
            )
            scenario.close()
            clearTaskEditorDrafts()
        }
    }

    /**
     * Runs a back gesture from the left edge.
     *
     * The gesture runs on its own thread, because the point of the tests is what is
     * on screen *while* the finger is down — and the caller has to be able to look.
     *
     * @param holdMs how long the finger stays at the far end before it is lifted.
     * @param comeBack whether the finger returns to the edge before it is lifted. That
     *   is what the platform calls a cancelled back.
     * @return the gesture; join it to wait for the finger to be up.
     */
    private fun runBackGesture(
        holdMs: Long = 0L,
        comeBack: Boolean = false,
    ): BackGesture = driver.runBackGesture(holdMs = holdMs, comeBack = comeBack)

    /**
     * The band of the screen that holds the title.
     *
     * @return the band, or null when the screen could not be read.
     */
    private fun titleBand(): ScreenBand? {
        val field = device.findObject(By.res(TestTags.TASK_EDITOR_TITLE_INPUT)) ?: return null
        return driver.bandOf(field)
    }

    /**
     * Waits for the preview of the pop, while the finger is down.
     *
     * The preview is a picture: the navigation draws the current entry smaller
     * and lets the scene behind it come through, and the finger follows the
     * gesture. What a person sees is that *the detail is drawn differently*
     * while the finger is down — so that is what is measured: the band of the
     * screen that holds the title is compared with the band as it looked while
     * nothing was moving.
     *
     * The accessibility tree cannot carry that proof. The tree is a snapshot of
     * the semantics, and the semantics of a detail that is being scaled do not
     * change — so the tree keeps reporting the resting position for as long as
     * the animation runs, and a lookup in it answers a question about a screen
     * that is no longer there. (The *system's* own gesture animation does move
     * the window, and that movement does reach the tree — which makes the tree
     * a witness of the platform's animation and not of the app's. How far it
     * moves is a measured question, not an assumption: with the manifest
     * attribute set to "false" the platform's own preview moves the title band
     * by 0.0% on every level, but with the attribute *absent* it moves it by
     * 14.4% on API 36 — which is *more* than this test's threshold. So on that
     * level the picture can only tell the app's preview from the platform's
     * because the app declares the attribute explicitly, and the platform
     * therefore delegates the gesture to it.)
     *
     * @param resting the title's band as it looked while nothing was moving.
     * @param timeoutMs how long the screen may be watched. It has to end while the
     *   finger is still down: the detail is gone after the pop as well, and a
     *   changed screen then would prove nothing about the preview.
     * @return whether the preview was live.
     */
    private fun awaitPreview(
        resting: ScreenBand,
        timeoutMs: Long,
    ): Boolean =
        driver.awaitChangedRatio(resting, timeoutMs, probeName = "previewProbe") {
            // A row of the previous scene in the accessibility tree is a
            // diagnostic, not a proof: the node can be composed before the
            // transition has progressed.
            if (device.findObject(By.res(TASK_ROW)) != null) {
                step("previewProbe", "taskRowVisibleInA11y") { }
            }
        } >= BackGestureDriver.PREVIEW_CHANGE_RATIO

    /**
     * Waits for the detail to be drawn differently, while the finger is down.
     *
     * The same proof as in [awaitPreview]: a live gesture draws the detail
     * differently, and the difference is measured on the screen.
     *
     * @param resting the title's band as it looked while nothing was moving.
     * @param timeoutMs how long the screen may be watched. It has to end while the
     *   finger is still down — a detail that is back in place is a detail that was
     *   never moved.
     * @return whether the detail was drawn differently.
     */
    private fun awaitShift(
        resting: ScreenBand,
        timeoutMs: Long,
    ): Boolean =
        driver.awaitChangedRatio(resting, timeoutMs, probeName = "shiftProbe") >=
            BackGestureDriver.PREVIEW_CHANGE_RATIO

    /**
     * The band of the screen that holds the title, as it looks while nothing moves.
     *
     * It is the picture the preview is compared against, so it has to be taken
     * before the gesture starts.
     */
    private fun restingBand(): ScreenBand {
        val rect =
            titleBand()
                ?: throw AssertionError("the task detail's title input is not on screen")
        return driver.restingBand(rect)
    }

    /**
     * Waits for the element with the test-tag [tag] to be on screen.
     *
     * @param timeoutMs how long the screen may be watched. It has to end while the
     *   finger is still down: the row is on screen after the pop as well, and
     *   finding it then would prove nothing about the preview.
     * @return whether it was.
     */
    private fun awaitRow(
        tag: String,
        timeoutMs: Long,
    ): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        var found = false
        while (!found && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(POLL_MS)
            found = device.findObject(By.res(tag)) != null
        }
        return found
    }

    /** Launches the app and waits for its shell. */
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

    /** Creates a task through the editor and saves it. */
    private fun createTask(title: String) {
        device.tapTag(TODAY_TAB)
        device.tapTag(TestTags.TASKS_FAB)
        val titleInput =
            device.awaitTag(
                TestTags.TASK_EDITOR_TITLE_INPUT,
                "the task editor's title input",
                TAB_TIMEOUT_MS,
            )
        titleInput.click()
        device.executeShellCommand("input text ${title.replace(" ", "%s")}")
        device.waitForIdle()
        SystemClock.sleep(SETTLE_MS)
        device.tapTag(TestTags.TASK_EDITOR_SAVE)
    }

    /** Opens the detail of the task whose row carries [rowTag]. */
    private fun openTaskDetail(rowTag: String) {
        for (tab in listOf(TODAY_TAB, INBOX_TAB)) {
            runCatching { device.tapTag(tab) }
            device.waitForIdle()
            // The row is waited for, not merely looked for: the task was just
            // written, and the agenda behind it refreshes on its own schedule. A
            // lookup that fires once would miss the row on a slow device and report
            // "not found" for a task that is there a moment later.
            if (awaitRow(rowTag, TAB_TIMEOUT_MS)) {
                val row = device.findObject(By.res(rowTag))
                if (row != null && !row.visibleBounds.isEmpty) {
                    row.tap(rowTag)
                    device.awaitTag(
                        TestTags.TASK_EDITOR_TITLE_INPUT,
                        "the task detail's title input",
                        TAB_TIMEOUT_MS,
                    )
                    return
                }
            }
        }
        throw AssertionError("the task row $rowTag was not found. ${device.diagnostics()}")
    }

    /**
     * Opens the title field of the detail and types a new title into it.
     *
     * The title of the detail is a *text* until it is tapped: the tap opens the
     * field, and the field opens the keyboard. The keyboard is what owns the back
     * press while it is up, so the test has to know that it is up — and the check
     * is here, before the edit, because it is slow and the edit starts the
     * debounce of the write.
     *
     * The keyboard is *waited for*, not merely looked for: on an emulator the IME
     * takes seconds to come up, and a check that fires the moment the tap returns
     * reads "no keyboard" on a device that is about to have one. The test would
     * then skip on every emulator, and — worse — the keyboard that arrives after
     * the skip would swallow the *next* test's swipe and break a test that had
     * nothing to do with the keyboard.
     */
    private fun editTitleInDetail(newTitle: String) {
        val title =
            device.awaitTag(
                TestTags.TASK_EDITOR_TITLE_INPUT,
                "the task detail's title",
                TAB_TIMEOUT_MS,
            )
        title.tap("the task detail's title")
        device.waitForIdle()
        assumeTrue(
            "the title editor did not bring the keyboard up: the gesture that follows " +
                "would close the keyboard instead of popping, and the test would " +
                "prove nothing",
            awaitKeyboardUp(KEYBOARD_DEADLINE_MS),
        )
        typeTitle(newTitle)
        device.waitForIdle()
    }

    /**
     * Types [text] into the detail's title field.
     *
     * The field that was found can be gone by the time the text goes in: the tap
     * above replaced the title's node (a text became a field), and the keyboard
     * that came up recomposed the screen again. A stale node is a race, not a
     * failure — the text goes in on the next try.
     *
     * The stale node is the race the retry exists for: the exception carries no
     * information the retry does not have (the node is gone either way), and the
     * attempt count is what says whether the typing ever worked.
     */
    @Suppress("SwallowedException")
    private fun typeTitle(text: String) {
        repeat(TYPING_ATTEMPTS) {
            val field =
                device.awaitTag(
                    TestTags.TASK_EDITOR_TITLE_INPUT,
                    "the task detail's title input",
                    TAB_TIMEOUT_MS,
                )
            try {
                field.typeText(text, "the task detail's title")
                return
            } catch (stale: StaleObjectException) {
                device.waitForIdle()
            }
        }
        throw AssertionError("the title did not take the text. ${device.diagnostics()}")
    }

    /**
     * Closes the keyboard with a back gesture.
     *
     * The keyboard is up, and the keyboard owns the back press while it is up: the
     * gesture closes it and leaves the screen alone. That is the platform's
     * contract and the app follows it, so the gesture that pops is the one *after*
     * this one.
     *
     * The keyboard is waited for: it hides with an animation, and until it is
     * really gone the screen still owns the back press — a gesture that arrives
     * in that window is a gesture that closes a keyboard which is already closing.
     *
     * And it has to *stay* gone. An IME can restart its input session right after
     * the back gesture that closed it — the text it was given changed — and show
     * itself again (measured on the API 34 AOSP image: the LatinIME re-showed the
     * keyboard 30 ms after the gesture that closed it). A keyboard that comes back
     * takes the gesture that follows: the platform cancels the back navigation
     * while the IME is showing and hiding, and the screen never pops.
     */
    private fun dismissKeyboardWithAGesture() {
        repeat(KEYBOARD_DISMISS_ATTEMPTS) {
            if (keyboardIsUp()) {
                runBackGesture().join()
                if (!awaitKeyboardDown(KEYBOARD_DEADLINE_MS)) {
                    // The gesture did not close it; the platform's own back press does.
                    device.pressBack()
                    assertTrue(
                        "the keyboard is still up: the gesture that follows would " +
                            "close it instead of popping. ${device.diagnostics()}",
                        awaitKeyboardDown(KEYBOARD_DEADLINE_MS),
                    )
                }
            }
            if (awaitKeyboardStaysDown(KEYBOARD_SETTLE_MS)) return
        }
        assertTrue(
            "the keyboard keeps coming back: the gesture that follows would close " +
                "it instead of popping. ${device.diagnostics()}",
            awaitKeyboardStaysDown(KEYBOARD_SETTLE_MS),
        )
    }

    /**
     * Waits for the keyboard to stay off the screen.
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
     * Waits for the keyboard to leave the screen.
     *
     * @param timeoutMs how long the keyboard may be given to go.
     * @return whether it went.
     */
    private fun awaitKeyboardDown(timeoutMs: Long): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        var down = false
        while (!down && SystemClock.uptimeMillis() < deadline) {
            down = !keyboardIsUp()
            if (!down) SystemClock.sleep(POLL_MS)
        }
        return down
    }

    /**
     * Waits for the keyboard to come onto the screen.
     *
     * The counterpart of [awaitKeyboardDown]: the keyboard arrives with an
     * animation too, and on an emulator the IME takes seconds to start. A test
     * that asks whether the keyboard is up has to give it the time to be.
     *
     * @param timeoutMs how long the keyboard may be given to come.
     * @return whether it came.
     */
    private fun awaitKeyboardUp(timeoutMs: Long): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        var up = false
        while (!up && SystemClock.uptimeMillis() < deadline) {
            up = keyboardIsUp()
            if (!up) SystemClock.sleep(POLL_MS)
        }
        return up
    }

    /**
     * Looks for a task row on the agenda, tab by tab.
     *
     * A task without a due date lands in the inbox and a task with one lands in
     * today, so a row that is not on the tab in front of the user is on the
     * other one.
     *
     * @param rowTag the test tag of the row.
     * @return the row, or null when no tab has it.
     */
    private fun awaitRowAcrossTabs(rowTag: String): UiObject2? {
        for (tab in listOf(TODAY_TAB, INBOX_TAB)) {
            runCatching { device.tapTag(tab) }
            device.waitForIdle()
            // The agenda refreshes on its own schedule: the row that the write
            // produced is not on screen the moment the pop happens, and a lookup
            // that fires once would report a title that did survive the pop as
            // one that did not.
            val deadline = SystemClock.uptimeMillis() + TAB_TIMEOUT_MS
            while (SystemClock.uptimeMillis() < deadline) {
                val row = device.findObject(By.res(rowTag))
                if (row != null && !row.visibleBounds.isEmpty) return row
                SystemClock.sleep(POLL_MS)
            }
        }
        return null
    }

    /**
     * Whether the keyboard is on the screen.
     */
    private fun keyboardIsUp(): Boolean =
        device.executeShellCommand("dumpsys input_method | grep mInputShown").contains("mInputShown=true")

    companion object {
        /**
         * The test-tag of a task row, whatever the task is called.
         *
         * The preview is looked for by *any* task row and not by the row of the
         * task the test made: the row of that task can be off the list while the
         * previous scene is composed — the agenda is a scrollable list, and the
         * task the test made is not necessarily the one at the top of it.
         */
        private val TASK_ROW: Pattern = Pattern.compile("task_item_.*")

        /** How long the editor waits for the typed title to settle. */
        private const val SETTLE_MS = 500L

        /** How often the screen is looked at while the finger is down. */
        private const val POLL_MS = 100L

        /** How long the keyboard is given to leave the screen. */
        private const val KEYBOARD_DEADLINE_MS = 5_000L

        /** How long the keyboard has to stay away to count as dismissed. */
        private const val KEYBOARD_SETTLE_MS = 1_500L

        /** How often the keyboard is dismissed before the test gives up. */
        private const val KEYBOARD_DISMISS_ATTEMPTS = 3

        /** How often the typing is retried when the field's node went stale. */
        private const val TYPING_ATTEMPTS = 3

        /**
         * How long the finger rests at the far end while the preview is looked at.
         *
         * The finger has to stay down for as long as the proof may take: the
         * picture of the screen is not free, and a finger that is lifted early
         * takes the preview with it.
         */
        private const val PREVIEW_HOLD_MS = 10_000L

        /** How long the preview may be looked for while the finger is down. */
        private const val PREVIEW_DEADLINE_MS = 8_000L

        /** How long the finger rests at the far end before it comes back. */
        private const val CANCEL_HOLD_MS = 8_000L

        /** How long the preview may be looked for while the finger is down. */
        private const val CANCEL_DEADLINE_MS = 6_000L

        /**
         * A debounce long enough that it cannot fire while the cancellation test runs.
         *
         * The cancellation test waits for the keyboard to settle after the dismiss
         * gesture (1.5s), so the production 300ms debounce would write the title
         * before the cancellation was tested and the assertion would prove nothing
         * about the in-memory draft surviving.
         */
        private const val NO_DEBOUNCE_MS = 3_600_000L

        /** The tab a task without a due date lands in. */
        private const val INBOX_TAB = "nav_tab_inbox"
    }
}
