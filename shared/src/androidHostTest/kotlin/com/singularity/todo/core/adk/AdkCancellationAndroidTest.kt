package com.singularity.todo.core.adk

import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The cancellation of a turn, on the Android artifact of ADK.
 *
 * ## What this lane owns
 *
 * The JVM lane owns the cancellation *rules*: every scenario of `AdkRuntimeTest.Cancellation`
 * runs there, against the JVM artifact of ADK. What only this lane can see is the Android
 * artifact -- the transport, the coroutines and the logger it carries on Android.
 *
 * So this lane runs the three mechanisms a cancellation can travel by, once each:
 *
 * - the transport: an open stream that is cancelled has to close its HTTP response;
 * - a tool: a tool that is suspended has to be cancelled with the turn;
 * - the model: a turn that is stopped while the next model response is pending has to end.
 *
 * The other cancellations of the JVM lane -- a cancellation that arrives inside a tool, a
 * wrapped one, one that arrives while an error is being worded, a timeout that reaches the
 * error callback -- are the same rules on the same artifact, and they were copies of the JVM
 * lane's checks. They are gone from here; the JVM lane owns them.
 *
 * The failed tool call that used to sit here as well was the third copy of one scenario: the
 * runtime lane owns the app's own vocabulary of the failure, and the smoke lane owns the
 * shape of the answer the model gets.
 */
@RunWith(RobolectricTestRunner::class)
class AdkCancellationAndroidTest {
    private val runtime = AdkRuntimeTest()
    private val cancellation = runtime.Cancellation()

    @After
    fun closeEndpoint() = runtime.closeEndpoint()

    /** The transport: the response of an open stream is closed when the turn is cancelled. */
    @Test
    fun cancelling_an_open_stream_closes_the_http_response() =
        cancellation.`cancelling an open stream closes the HTTP response`()

    /** A tool: the tool that is suspended when the turn is cancelled is cancelled with it. */
    @Test
    fun stopping_a_suspended_tool() = cancellation.`stopping a suspended tool cancels the turn`()

    /** The model: the turn that waits for the next model response ends when it is stopped. */
    @Test
    fun stopping_during_model_response() =
        cancellation.`stopping while the next model response is pending cancels the turn`()
}
