package com.singularity.todo.ui

import android.graphics.Bitmap
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min

/**
 * The machinery of a back gesture that is injected by hand, and the picture of
 * the screen that says whether the gesture was live.
 *
 * ## Why the gesture is injected by hand
 *
 * `input swipe` goes in one direction only, and the cancellation the platform
 * reports is the pointer coming *back* to where it went in. So the gesture is
 * injected as the events it is: one down at the edge, the moves, one up.
 *
 * All the events share one down time, the way a real gesture's do. The
 * platform's back-gesture detector ignores a stream whose moves carry a
 * different one: the gesture is then a press and a release rather than a
 * swipe, and no preview appears — which is exactly what a hand-injected
 * gesture that gets the down time wrong looks like.
 *
 * The path is walked at the speed of a finger. A stream of moves that arrives
 * in one burst is read as a fling, and a fling is committed when the finger is
 * lifted — without the preview.
 *
 * ## What the picture proves
 *
 * The preview of a pop is a picture: the navigation draws the current entry
 * smaller and lets the scene behind it come through. What is compared is the
 * band of the screen that holds a known element — the same band, cut out of
 * two pictures: the picture at rest, and the picture while the finger is down.
 *
 * The accessibility tree cannot carry that proof. The tree is a snapshot of
 * the semantics, and the semantics of a screen that is being scaled do not
 * change, so the tree keeps reporting the resting screen for as long as the
 * animation runs.
 *
 * ## Why the driver is a class and not a function
 *
 * Two classes need it — the task detail's pop and the nested graph's root
 * exit — and a second copy of it would be a second set of numbers that could
 * drift from the first: the threshold is a measurement, and a measurement
 * that two files hold separately is a measurement with two answers.
 */
internal class BackGestureDriver(private val device: UiDevice) {
    /**
     * Runs a back gesture from the left edge.
     *
     * The gesture runs on its own thread, because the point of the tests is
     * what is on screen *while* the finger is down — and the caller has to be
     * able to look.
     *
     * @param holdMs how long the finger stays at the far end before it is lifted.
     * @param comeBack whether the finger returns to the edge before it is lifted.
     *   That is what the platform calls a cancelled back.
     * @return the gesture; join it to wait for the finger to be up.
     */
    @Suppress("TooGenericExceptionCaught")
    fun runBackGesture(
        holdMs: Long = 0L,
        comeBack: Boolean = false,
    ): BackGesture {
        val y = device.displayHeight / 2
        val failure = AtomicReference<Throwable?>(null)
        val gesture =
            Thread {
                try {
                    val downTime = SystemClock.uptimeMillis()
                    inject(downTime, MotionEvent.ACTION_DOWN, EDGE, y)

                    // The path is walked at the speed of a finger, not at the speed of
                    // the injector: the events are paced, so the platform's detector
                    // sees a swipe and not a fling. A gesture that arrives as one
                    // burst of moves is recognised at the lift — the back is
                    // committed then — and the preview never comes up, which is
                    // what the platform does with a fast fling.
                    var x = EDGE
                    while (x < TRAVEL) {
                        x = min(TRAVEL, x + STEP_PX)
                        inject(downTime, MotionEvent.ACTION_MOVE, x, y)
                        SystemClock.sleep(MOVE_INTERVAL_MS)
                    }

                    // The finger rests at the far end: long enough for the preview to be
                    // looked at while the gesture is on.
                    val holdUntil = SystemClock.uptimeMillis() + holdMs
                    while (SystemClock.uptimeMillis() < holdUntil) {
                        SystemClock.sleep(MOVE_INTERVAL_MS)
                        inject(downTime, MotionEvent.ACTION_MOVE, TRAVEL, y)
                    }

                    if (comeBack) {
                        while (x > EDGE) {
                            x = max(EDGE, x - STEP_PX)
                            inject(downTime, MotionEvent.ACTION_MOVE, x, y)
                            SystemClock.sleep(MOVE_INTERVAL_MS)
                        }
                    }

                    inject(downTime, MotionEvent.ACTION_UP, x, y)
                } catch (error: Throwable) {
                    // The gesture failed on its own thread. Kept, not swallowed: the
                    // caller rethrows it on the test's thread, where the report shows it.
                    failure.set(error)
                }
            }
        gesture.start()
        return BackGesture(gesture, failure)
    }

    /**
     * The band of the screen that holds [element].
     *
     * @return the band, in the screen's own coordinates.
     */
    fun bandOf(element: UiObject2): ScreenBand {
        val bounds = element.visibleBounds
        return ScreenBand(bounds.left, bounds.top, bounds.width(), bounds.height())
    }

    /**
     * The pixels that are in [rect] right now.
     *
     * The band is cut where it was cut before the gesture: the accessibility
     * tree can report a stale position while the screen moves, and a band that
     * follows a stale position would compare one piece of the screen with
     * another.
     *
     * @return the band with the pixels of the picture, or null when the screen
     *   could not be read.
     */
    fun bandAt(rect: ScreenBand): ScreenBand? {
        val shot =
            runCatching {
                InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
            }.getOrNull() ?: return null
        return try {
            rect.cut(shot)
        } finally {
            shot.recycle()
        }
    }

    /**
     * The band as it looks right now, and it has to be readable.
     *
     * It is the picture the preview is compared against, so it has to be taken
     * before the gesture starts.
     *
     * @throws AssertionError when the screen could not be read.
     */
    fun restingBand(rect: ScreenBand): ScreenBand =
        bandAt(rect) ?: throw AssertionError("the screen could not be read for the resting picture")

    /**
     * Waits for the screen to be drawn differently, while the finger is down.
     *
     * @param resting the band as it looked while nothing was moving.
     * @param timeoutMs how long the screen may be watched. It has to end while
     *   the finger is still down: a screen that is back in place is a screen
     *   that was never moved.
     * @param probeName the name the measurements are recorded under.
     * @param probe what else to look at while waiting — a diagnostic, never the
     *   proof.
     * @return the largest share of the band that differed while the finger was
     *   down. Zero when the band never changed.
     */
    fun awaitChangedRatio(
        resting: ScreenBand,
        timeoutMs: Long,
        probeName: String = "previewProbe",
        probe: () -> Unit = {},
    ): Double {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        var largest = 0.0
        while (SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(POLL_MS)
            probe()
            val band = bandAt(resting)
            if (band != null) {
                val changed = resting.differenceRatio(band)
                step(probeName, "changedRatio=$changed") { }
                android.util.Log.i(PROOF_TAG, "$probeName changedRatio=$changed")
                largest = max(largest, changed)
                if (changed >= PREVIEW_CHANGE_RATIO) return largest
            }
        }
        return largest
    }

    /**
     * Injects one event of the back gesture.
     *
     * The down time is the gesture's, not the event's: that is what makes the
     * stream a gesture instead of a series of presses.
     */
    private fun inject(
        downTime: Long,
        action: Int,
        x: Int,
        y: Int,
    ) {
        val event =
            MotionEvent.obtain(
                downTime,
                SystemClock.uptimeMillis(),
                action,
                x.toFloat(),
                y.toFloat(),
                0,
            )
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        try {
            InstrumentationRegistry.getInstrumentation().uiAutomation.injectInputEvent(event, true)
        } finally {
            event.recycle()
        }
    }

    companion object {
        /**
         * How much of the band has to change to call the preview live.
         *
         * The band is the element's own pixels: a screen that is being scaled
         * for the preview draws them smaller, so the pixels of the band are
         * not the pixels that were there. The share is high when the preview
         * runs and zero when it does not, so the threshold sits between the two
         * with room on both sides.
         *
         * The threshold has a measured negative control: with the app's own
         * predictive pop transition switched off, the band moves 0.0% on every
         * supported level, and the test fails there — which is the point.
         */
        const val PREVIEW_CHANGE_RATIO = 0.05

        /** Where the back gesture starts. */
        private const val EDGE = 2

        /** How far into the screen the finger travels. */
        private const val TRAVEL = 500

        /** The distance between two points of the gesture's path. */
        private const val STEP_PX = 25

        /**
         * How long the gesture waits between two points of its path.
         *
         * The platform's back detector needs a gesture it can follow: a stream of
         * moves that arrives in one burst is read as a fling, and a fling is
         * committed when the finger is lifted — without the preview the tests are
         * about. A paced path is a swipe, and a swipe is previewed.
         */
        private const val MOVE_INTERVAL_MS = 16L

        /** How often the screen is looked at while the finger is down. */
        private const val POLL_MS = 100L

        /**
         * The tag the measured share of changed pixels is logged under.
         *
         * The measurement is the evidence of the preview, and it has to be readable
         * from a run that *passed*: the failure bundle is only written for a run
         * that failed.
         */
        const val PROOF_TAG = "BackGestureProof"
    }
}

/**
 * Whether the device drives the back gesture.
 *
 * `navigation_mode` is the platform's own setting: `2` is the gesture
 * navigation, `0` the three-button one. A three-button device has no back
 * gesture for the platform to turn into progress events, so a test about the
 * preview has nothing to measure there.
 */
internal fun UiDevice.isGestureNavigation(): Boolean =
    executeShellCommand("settings get secure navigation_mode").trim() == "2"

/**
 * The back gesture, and whatever it failed with.
 *
 * The gesture runs on a thread of its own — the tests look at the screen while
 * the finger is down, so the gesture has to be able to run beside them. A
 * failure on that thread would otherwise stay there: the thread dies, the test
 * goes on to assert about a gesture that never happened, and the failure is
 * nowhere in the report. So the failure is kept here and rethrown on the test's
 * own thread when the caller joins the gesture.
 */
internal class BackGesture(private val thread: Thread, private val failure: AtomicReference<Throwable?>) {
    /** Waits for the finger to be up, and rethrows whatever the gesture failed with. */
    fun join() {
        thread.join()
        failure.get()?.let { throw it }
    }
}

/**
 * A rectangle of the screen, and the pixels that were in it.
 *
 * The preview of the pop is a picture: the navigation draws the current entry
 * smaller and lets the scene behind it come through. What is compared is the
 * band of the screen that holds a known element — the same band, cut out of
 * two pictures: the picture at rest, and the picture while the finger is down.
 */
internal class ScreenBand(
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
    private val pixels: IntArray = IntArray(0),
) {
    /**
     * Cuts this band out of [shot].
     *
     * @return the band with the pixels of the picture, or null when the band
     *   does not fit on the screen.
     */
    fun cut(shot: Bitmap): ScreenBand? {
        if (width <= 0 || height <= 0) return null
        val x = left.coerceIn(0, (shot.width - 1).coerceAtLeast(0))
        val y = top.coerceIn(0, (shot.height - 1).coerceAtLeast(0))
        val w = width.coerceAtMost(shot.width - x)
        val h = height.coerceAtMost(shot.height - y)
        if (w <= 0 || h <= 0) return null
        val cut = Bitmap.createBitmap(shot, x, y, w, h)
        val pixels = IntArray(w * h)
        cut.getPixels(pixels, 0, w, 0, 0, w, h)
        cut.recycle()
        return ScreenBand(x, y, w, h, pixels)
    }

    /**
     * How much of this band differs from [other].
     *
     * A pixel counts as different when its colour moved by more than a
     * rounding step: the picture is scaled and faded while the gesture runs,
     * and the pixels of the element are not the same pixels any more.
     *
     * @return the share of the band that differs, from 0 to 1.
     */
    fun differenceRatio(other: ScreenBand): Double {
        val count = min(pixels.size, other.pixels.size)
        if (count == 0) return 0.0
        var different = 0
        for (index in 0 until count) {
            if (colourDiffers(pixels[index], other.pixels[index])) different++
        }
        return different.toDouble() / count
    }

    /** Whether two pixels are too far apart to be the same colour. */
    private fun colourDiffers(
        first: Int,
        second: Int,
    ): Boolean {
        val red = Math.abs((first shr 16 and 0xFF) - (second shr 16 and 0xFF))
        val green = Math.abs((first shr 8 and 0xFF) - (second shr 8 and 0xFF))
        val blue = Math.abs((first and 0xFF) - (second and 0xFF))
        return red > COLOUR_TOLERANCE || green > COLOUR_TOLERANCE || blue > COLOUR_TOLERANCE
    }

    private companion object {
        /**
         * How far two colours may be apart and still count as the same colour.
         *
         * The picture is compressed and scaled while the gesture runs, so the
         * pixels of a band that did not move are not bit for bit the pixels that
         * were there. A rounding step is not a movement.
         */
        private const val COLOUR_TOLERANCE = 24
    }
}
