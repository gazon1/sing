package com.singularity.todo.ui

import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiObject2
import com.singularity.todo.MainActivity
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.testing.InstrumentedTestBase
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * Task Detail must keep edited fields above the IME and respect system bars (#2874).
 *
 * Geometry is measured from device-reported window insets and UiAutomator bounds in the
 * same screen coordinate space. Unknown IME/system-bar state is a test failure, not a pass.
 */
@RunWith(AndroidJUnit4::class)
@LargeTest
class TaskDetailImeInsetsTest : InstrumentedTestBase() {
    /**
     * The bottom of the status bar, read from the window insets of the device.
     *
     * It is the top of the band that is safe to touch: a tap above it belongs
     * to the status bar, and the test needs its taps to reach the app.
     */
    private var statusBarBottom: Int? = null

    /**
     * The bottom of the app's own content area, measured on the shell.
     *
     * It is the top of the app's bottom bar: below that line the screen
     * belongs to the app's navigation, not to the task detail, and a tap there
     * is a tap on the navigation.
     */
    private var appContentBottom: Int? = null

    @Test
    fun focused_task_detail_fields_stay_above_ime() {
        val intent =
            Intent(
                ApplicationProvider.getApplicationContext(),
                MainActivity::class.java,
            )
        val scenario = ActivityScenario.launch<MainActivity>(intent)
        try {
            device.wakeUp()
            runCatching { device.executeShellCommand("wm dismiss-keyguard") }
            device.awaitShell()
            clearTaskEditorDrafts()

            val taskTitle = "IME ${UUID.randomUUID().toString().take(8)}"
            openCreatedTaskDetail(taskTitle)

            statusBarBottom = requireStatusBarBottom()

            focusAndAssertAboveIme(TestTags.TASK_EDITOR_TITLE_INPUT, scrollAnchorTag = null)
            assertContentBelowStatusBar(requireNotNull(statusBarBottom))

            focusAndAssertAboveIme(TestTags.TASK_EDITOR_DESCRIPTION_INPUT, scrollAnchorTag = null)
            assertContentBelowStatusBar(requireNotNull(statusBarBottom))

            focusAndAssertAboveIme(
                TestTags.CHECKLIST_INLINE_ADD_INPUT,
                scrollAnchorTag = TestTags.TASK_CHECKLIST_SECTION,
            )
            assertContentBelowStatusBar(requireNotNull(statusBarBottom))

            focusAndAssertAboveIme(
                TestTags.SUBTASK_ADD_INPUT,
                scrollAnchorTag = TestTags.SUBTASKS_SECTION,
            )
            assertContentBelowStatusBar(requireNotNull(statusBarBottom))
        } finally {
            scenario.close()
            clearTaskEditorDrafts()
        }
    }

    private fun openCreatedTaskDetail(taskTitle: String) {
        device.tapTag(TODAY_TAB)
        measureAppContentBottom()
        device.tapTag(TestTags.TASKS_FAB)
        val titleInput =
            device.awaitTag(
                TestTags.TASK_EDITOR_TITLE_INPUT,
                "task create title input",
                TAB_TIMEOUT_MS,
            )
        titleInput.click()
        typeWithIme(taskTitle)
        hideImeIfShown()

        device
            .awaitTag(
                TestTags.TASK_EDITOR_SAVE,
                "task editor save button",
                TAB_TIMEOUT_MS,
            ).tap(TestTags.TASK_EDITOR_SAVE)

        val rowTag = TestTags.taskItem(taskTitle)
        val opened = findAndOpenTaskRow(rowTag)
        assertTrue(
            "Created task row $rowTag was not found on Today/Inbox after save. ${device.diagnostics()}",
            opened,
        )

        device.awaitTag(
            TestTags.TASK_EDITOR_TITLE_INPUT,
            "the task detail editor",
            TAB_TIMEOUT_MS,
        )
    }

    private fun findAndOpenTaskRow(rowTag: String): Boolean {
        for (tab in listOf(TODAY_TAB, "nav_tab_inbox")) {
            runCatching { device.tapTag(tab) }
            device.waitForIdle()
            val row = findVisibleByScroll(rowTag, SCROLL_TIMEOUT_MS / 2)
            if (row != null) {
                row.tap(rowTag)
                return true
            }
        }
        val row = device.findObject(By.res(rowTag))
        if (row != null && !row.visibleBounds.isEmpty) {
            row.tap(rowTag)
            return true
        }
        return false
    }

    private fun findVisibleByScroll(
        tag: String,
        timeoutMs: Long,
    ): UiObject2? {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            device.findObject(By.res(tag))?.let { obj ->
                if (!obj.visibleBounds.isEmpty) return obj
            }
            swipeUp()
            SystemClock.sleep(POLL_MS)
        }
        return device.findObject(By.res(tag))?.takeIf { !it.visibleBounds.isEmpty }
    }

    private fun focusAndAssertAboveIme(
        fieldTag: String,
        scrollAnchorTag: String?,
    ) {
        revealField(fieldTag, scrollAnchorTag)
        clickFieldAndRequireIme(fieldTag)

        val imeTop = requireImeTop()
        val bounds = requireFieldBounds(fieldTag)
        assertFieldAboveIme(fieldTag, bounds, imeTop)

        // With IME open, back closes keyboard and keeps Task Detail open. The
        // back press is only given to the keyboard: with the keyboard already
        // closed the press belongs to the screen, and it would take the detail
        // down with it.
        if (imeIsShown()) {
            device.tapBack()
            waitForImeHidden()
        }
        assertTaskDetailOpen()
    }

    private fun clickFieldAndRequireIme(fieldTag: String) {
        var lastState = "the IME was never shown"
        repeat(3) { attempt ->
            val field = scrollToTag(fieldTag)
            tapSafely(field, fieldTag)
            device.waitForIdle()
            if (waitForImeShown(IME_WAIT_MS)) return
            lastState = imeStateDescription()
            if (attempt < 2) SystemClock.sleep(400)
        }
        throw AssertionError(
            "IME did not become visible with measurable bounds for $fieldTag. $lastState " +
                device.diagnostics(),
        )
    }

    private fun assertTaskDetailOpen() {
        device.awaitTag(TestTags.TASK_EDITOR_MORE_MENU, "task detail remains open", TAB_TIMEOUT_MS)
    }

    private fun revealField(
        fieldTag: String,
        scrollAnchorTag: String?,
    ) {
        if (scrollAnchorTag != null) {
            scrollToTag(scrollAnchorTag)
            repeat(REVEAL_ATTEMPTS) { attempt ->
                if (isOnScreen(fieldTag)) return
                // The header of a folded section is the way to open it, and the
                // tap has to land on the header itself: the tap is made on the
                // part of the header that is inside the content area, so the
                // section opens instead of the tap going to the navigation
                // below it.
                runCatching { tapSafely(scrollAnchorTag) }
                device.waitForIdle()
                SystemClock.sleep(350)
                // The section is open now, and what it opened is below the
                // fold: the field is on the screen only after the list has been
                // scrolled to it. Tapping the header again without that would
                // close the section again.
                scrollUntilOnScreen(fieldTag)
                if (isOnScreen(fieldTag)) return
                if (attempt < REVEAL_ATTEMPTS - 1) scrollToTag(scrollAnchorTag)
            }
        }
        scrollToTag(fieldTag)
    }

    /** Whether the node with the test-tag [tag] is on the screen right now. */
    private fun isOnScreen(tag: String): Boolean {
        val obj = device.findObject(By.res(tag)) ?: return false
        return !obj.visibleBounds.isEmpty
    }

    /**
     * Scrolls the content until the node with the test-tag [tag] is on screen.
     *
     * It gives up quietly: the caller decides what a field that never came is
     * worth, and a scroll that cannot find the node is not a failure of its
     * own.
     */
    private fun scrollUntilOnScreen(tag: String) {
        val deadline = SystemClock.uptimeMillis() + SCROLL_TIMEOUT_MS
        while (SystemClock.uptimeMillis() < deadline) {
            if (isOnScreen(tag)) return
            swipeUp()
            SystemClock.sleep(POLL_MS)
        }
    }

    private fun typeWithIme(text: String) {
        device.executeShellCommand("input text ${shellText(text)}")
        device.waitForIdle()
        SystemClock.sleep(350)
    }

    private fun requireFieldBounds(fieldTag: String): Rect {
        val deadline = SystemClock.uptimeMillis() + BOUNDS_TIMEOUT_MS
        while (SystemClock.uptimeMillis() < deadline) {
            val obj = device.findObject(By.res(fieldTag))
            val bounds = obj?.visibleBounds
            if (bounds != null && !bounds.isEmpty) return bounds
            SystemClock.sleep(POLL_MS)
        }
        throw AssertionError("Field $fieldTag has no visible bounds. ${device.diagnostics()}")
    }

    private fun assertFieldAboveIme(
        fieldTag: String,
        initialBounds: Rect,
        initialImeTop: Int,
    ) {
        val deadline = SystemClock.uptimeMillis() + BOUNDS_TIMEOUT_MS
        var bounds = initialBounds
        var imeTop = initialImeTop
        while (SystemClock.uptimeMillis() < deadline) {
            bounds = requireFieldBounds(fieldTag)
            imeTop = requireImeTop()
            if (bounds.bottom <= imeTop - IME_GAP_PX) return
            SystemClock.sleep(POLL_MS)
        }
        throw AssertionError(
            "Expected $fieldTag above IME: fieldBottom=${bounds.bottom} imeTop=$imeTop " +
                "field=$bounds. ${device.diagnostics()}",
        )
    }

    private fun assertContentBelowStatusBar(statusBarBottom: Int) {
        // Title/top bar are near the top; after focusing lower fields we may be scrolled down.
        val title = scrollToTop(TestTags.TASK_EDITOR_TITLE_INPUT)
        val titleTop = title.visibleBounds.top
        assertTrue(
            "Task detail content overlaps status bar: titleTop=$titleTop statusBarBottom=$statusBarBottom. " +
                device.diagnostics(),
            titleTop >= statusBarBottom,
        )

        val moreMenu = device.findObject(By.res(TestTags.TASK_EDITOR_MORE_MENU))?.visibleBounds
        if (moreMenu != null && !moreMenu.isEmpty) {
            assertTrue(
                "Task detail top bar overlaps status bar: menuTop=${moreMenu.top} statusBarBottom=$statusBarBottom. " +
                    device.diagnostics(),
                moreMenu.top >= statusBarBottom,
            )
        }
    }

    private fun requireStatusBarBottom(): Int {
        val dump = device.executeShellCommand("dumpsys window displays")
        val patterns =
            listOf(
                Regex("""InsetsSource[^\n]*type=statusBars[^\n]*frame=\[0,0\]\[\d+,(\d+)\]"""),
                Regex("""type=statusBars[^\n]*mInsetsHint=Insets\{left=\d+, top=(\d+),"""),
                Regex("""statusBars=Insets\[left=\d+, top=(\d+), right=\d+, bottom=\d+\]"""),
                Regex("""mStableFullscreen=Rect\(\d+, (\d+) - \d+, \d+\)"""),
                Regex("""contentInsets=\[\d+,(\d+)\]"""),
                Regex("""systemWindowInsets=\{l=\d+,t=(\d+),r=\d+,b=\d+\}"""),
            )
        for (regex in patterns) {
            val value =
                regex
                    .findAll(dump)
                    .mapNotNull { it.groupValues.getOrNull(1)?.toIntOrNull() }
                    .firstOrNull { it > 0 }
            if (value != null) return value
        }
        // Some devices report 0 only when truly edge-to-edge/not applicable; treat unknown as failure.
        if (dump.contains("statusBars") || dump.contains("Insets")) {
            throw AssertionError(
                "Could not determine status bar bottom inset from dumpsys window displays. $dump ${device.diagnostics()}",
            )
        }
        throw AssertionError(
            "Could not read status bar insets (dumpsys window displays unavailable/empty). ${device.diagnostics()}",
        )
    }

    private fun waitForImeShown(timeoutMs: Long = IME_TIMEOUT_MS): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (imeTopOrNull() != null) return true
            SystemClock.sleep(POLL_MS)
        }
        return false
    }

    /** Whether the platform says the IME is on screen, whatever its measured height is. */
    private fun imeIsShown(): Boolean =
        runCatching { device.executeShellCommand("dumpsys input_method") }
            .getOrDefault("")
            .contains("mInputShown=true")

    private fun requireImeTop(): Int =
        imeTopOrNull()
            ?: throw AssertionError("Could not determine IME top while IME is required. ${device.diagnostics()}")

    private fun imeTopOrNull(): Int? {
        val input = device.executeShellCommand("dumpsys input_method")
        if (!input.contains("mInputShown=true")) return null
        val window = device.executeShellCommand("dumpsys window")
        val displayHeight = device.displayHeight
        Regex("""\b(?:mImeHeight|imeHeight)=(\d+)""")
            .find(window)
            ?.groupValues
            ?.getOrNull(1)
            ?.toIntOrNull()
            ?.takeIf { it >= 120 }
            ?.let { return (displayHeight - it).coerceAtLeast(0) }

        val rectTop = imeTopFromWindowRects()
        if (rectTop != null && rectTop in (displayHeight / 4)..(displayHeight - 100)) return rectTop
        return null
    }

    private fun waitForImeHidden() {
        val deadline = SystemClock.uptimeMillis() + IME_TIMEOUT_MS
        while (SystemClock.uptimeMillis() < deadline) {
            val input = device.executeShellCommand("dumpsys input_method")
            val window = device.executeShellCommand("dumpsys window")
            val imeHeight =
                Regex("""\b(?:mImeHeight|imeHeight)=(\d+)""")
                    .find(window)
                    ?.groupValues
                    ?.getOrNull(1)
                    ?.toIntOrNull() ?: 0
            if (!input.contains("mInputShown=true") || imeHeight == 0) return
            SystemClock.sleep(POLL_MS)
        }
        throw AssertionError("IME did not hide within ${IME_TIMEOUT_MS}ms. ${device.diagnostics()}")
    }

    private fun hideImeIfShown() {
        val input = device.executeShellCommand("dumpsys input_method")
        val imeHeight =
            Regex("""\b(?:mImeHeight|imeHeight)=(\d+)""")
                .find(device.executeShellCommand("dumpsys window"))
                ?.groupValues
                ?.getOrNull(1)
                ?.toIntOrNull() ?: 0
        if (input.contains("mInputShown=true") || imeHeight > 0) {
            device.tapBack()
            waitForImeHidden()
        }
    }

    private fun imeTopFromWindowRects(): Int? {
        val dump = device.executeShellCommand("dumpsys window windows")
        val displayHeight = device.displayHeight
        val displayWidth = device.displayWidth
        val lines = dump.lineSequence().toList()
        val imeIndex = lines.indexOfFirst { it.contains("InputMethod") && it.contains("Window{") }
        if (imeIndex < 0) return null
        val block = lines.drop(imeIndex).take(260).joinToString("\n")
        val rects = Regex("""\[(\-?\d+),(\-?\d+)\]\[(\-?\d+),(\-?\d+)\]""").findAll(block)
        val candidates = mutableListOf<Int>()
        for (match in rects) {
            val left = match.groupValues[1].toInt()
            val top = match.groupValues[2].toInt()
            val right = match.groupValues[3].toInt()
            val bottom = match.groupValues[4].toInt()
            val width = right - left
            val height = bottom - top
            val plausibleKeyboard =
                left <= displayWidth / 4 &&
                    width >= (displayWidth * 0.6).toInt() &&
                    bottom >= displayHeight - 120 &&
                    top >= displayHeight / 4 &&
                    top <= displayHeight - 100 &&
                    height >= 120
            if (plausibleKeyboard) candidates += top
        }
        return candidates.minOrNull()
    }

    private fun scrollToTag(tag: String): UiObject2 {
        val deadline = SystemClock.uptimeMillis() + SCROLL_TIMEOUT_MS
        var lastBounds: Rect? = null
        while (SystemClock.uptimeMillis() < deadline) {
            val obj = device.findObject(By.res(tag))
            val bounds = obj?.visibleBounds
            if (obj != null && bounds != null && !bounds.isEmpty) {
                if (isInSafeBand(bounds)) return obj
                // The content cannot be moved any further: the node is as far
                // from the edge as the screen allows. It is returned as it is,
                // and the tap is clamped into the safe band instead.
                if (lastBounds == bounds) return obj
                lastBounds = bounds
                // The node is on the screen but half of it is under an edge
                // the platform answers with a gesture of its own. It has to be
                // moved into the band before it is tapped.
                if (bounds.bottom > safeBottom()) {
                    swipeUp()
                } else if (bounds.top < safeTop()) {
                    swipeDown()
                }
            } else {
                lastBounds = null
                swipeUp()
            }
            SystemClock.sleep(POLL_MS)
        }
        return device.awaitTag(tag, "scroll target $tag", TAB_TIMEOUT_MS)
    }

    /**
     * Taps the node with the test-tag [tag] at a point the platform cannot claim.
     *
     * The bottom band of the screen belongs to the system: a tap there is a back
     * or a home gesture, and the app leaves the screen instead of reacting. The
     * node is therefore tapped at a point clamped into the band that is safe,
     * and the tap is recorded as a step of its own so the log says what it did.
     */
    private fun tapSafely(tag: String) {
        val obj = device.findObject(By.res(tag)) ?: return
        tapSafely(obj, tag)
    }

    /**
     * Taps [obj] at a point clamped into the band of the screen that is safe to
     * touch, and records the tap.
     *
     * The clamp is the whole point: a node that is only half on screen has a
     * visible-bounds centre that lies on the screen edge, and a tap there never
     * reaches the app.
     */
    private fun tapSafely(
        obj: UiObject2,
        tag: String,
    ) {
        val bounds = obj.visibleBounds
        if (bounds.isEmpty) return
        // The tap has to land on the node AND inside the content area: a tap
        // below the content area belongs to the navigation, and a tap above the
        // node belongs to whatever is above it. The node is often half below
        // the content area, and its centre is then in the navigation.
        val top = maxOf(bounds.top, safeTop())
        val bottom = minOf(bounds.bottom, safeBottom())
        if (bottom <= top) return
        val x = bounds.centerX().coerceIn(1, device.displayWidth - 2)
        val y = (top + bottom) / 2
        step("tap", "$tag at $x,$y in $bounds") { device.click(x, y) }
        device.waitForIdle()
    }

    /** Whether [bounds] lie wholly inside the band of the screen that is safe to touch. */
    private fun isInSafeBand(bounds: Rect): Boolean = bounds.top >= safeTop() && bounds.bottom <= safeBottom()

    /** The top of the band that is safe to touch: below the status bar. */
    private fun safeTop(): Int = statusBarBottom ?: SAFE_TOP_PX

    /** The bottom of the band that is safe to touch: the bottom of the app's content area. */
    private fun safeBottom(): Int = (appContentBottom ?: measuredAppContentBottom()).coerceAtLeast(safeTop() + 1)

    /**
     * Measures the bottom of the app's content area on the shell.
     *
     * The app's bottom bar is the top of the navigation row, and the row is
     * on the shell: the line between the content and the navigation is read
     * from the navigation itself, not guessed from the size of the screen.
     */
    private fun measureAppContentBottom() {
        val tab = device.findObject(By.res(TODAY_TAB)) ?: return
        val top = tab.visibleBounds.top
        if (top in 1..device.displayHeight) appContentBottom = top
    }

    /**
     * The bottom of the content area on a device where the navigation row was
     * not on the screen when it was measured.
     *
     * The app's bottom bar is 80 dp tall and the system navigation bar sits
     * below it, so the content ends that much above the bottom of the display.
     */
    private fun measuredAppContentBottom(): Int {
        val density =
            Regex("""Physical density:\s*(\d+)""")
                .find(device.executeShellCommand("wm density"))
                ?.groupValues
                ?.getOrNull(1)
                ?.toIntOrNull()
                ?: DEFAULT_DENSITY
        val navigationBar =
            Regex("""type=navigationBars[^\n]*frame=\[0,(\d+)\]\[\d+,\d+]""")
                .find(device.executeShellCommand("dumpsys window displays"))
                ?.groupValues
                ?.getOrNull(1)
                ?.toIntOrNull()
                ?: device.displayHeight
        val appBar = (APP_BOTTOM_BAR_DP * density) / 160
        return (navigationBar - appBar).coerceAtLeast(1)
    }

    /** What the IME is doing, for the failure message. */
    private fun imeStateDescription(): String {
        val input = runCatching { device.executeShellCommand("dumpsys input_method") }.getOrDefault("")
        val shown = input.contains("mInputShown=true")
        val foreground = device.currentPackageName
        return "imeShown=$shown currentPackage=$foreground"
    }

    private fun swipeUp() {
        val w = device.displayWidth
        val h = device.displayHeight
        // Finger moves up => content scrolls down (reveals lower content).
        device.swipe(w / 2, (h * 0.72).toInt(), w / 2, (h * 0.28).toInt(), 20)
        device.waitForIdle()
    }

    private fun swipeDown() {
        val w = device.displayWidth
        val h = device.displayHeight
        // Finger moves down => content scrolls up (reveals higher content).
        device.swipe(w / 2, (h * 0.28).toInt(), w / 2, (h * 0.72).toInt(), 20)
        device.waitForIdle()
    }

    private fun scrollToTop(tag: String): UiObject2 {
        val deadline = SystemClock.uptimeMillis() + SCROLL_TIMEOUT_MS
        while (SystemClock.uptimeMillis() < deadline) {
            device.findObject(By.res(tag))?.let { obj ->
                if (!obj.visibleBounds.isEmpty) return obj
            }
            swipeDown()
            SystemClock.sleep(POLL_MS)
        }
        return device.awaitTag(tag, "scroll-to-top target $tag", TAB_TIMEOUT_MS)
    }

    private fun shellText(text: String): String =
        text
            .replace("\\", "\\\\")
            .replace(" ", "%s")
            .replace("\"", "\\\"")
            .replace("'", "\\'")

    companion object {
        /** How many times a folded section is tapped before the test gives up on it. */
        private const val REVEAL_ATTEMPTS = 3

        /** The height of the app's bottom navigation row, in dp. */
        private const val APP_BOTTOM_BAR_DP = 80

        /** The density of a device that does not report one. */
        private const val DEFAULT_DENSITY = 160

        private const val IME_TIMEOUT_MS = 12_000L
        private const val IME_WAIT_MS = 6_000L
        private const val BOUNDS_TIMEOUT_MS = 12_000L
        private const val SCROLL_TIMEOUT_MS = 12_000L
        private const val POLL_MS = 250L
        private const val IME_GAP_PX = 2

        /** The top of the safe band, for a device that reports no status bar. */
        private const val SAFE_TOP_PX = 100
    }
}
