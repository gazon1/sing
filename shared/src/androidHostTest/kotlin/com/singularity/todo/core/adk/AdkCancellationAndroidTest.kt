package com.singularity.todo.core.adk

import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The wire scenarios run against the Android ADK artifact with Android's logger shadowed. */
@RunWith(RobolectricTestRunner::class)
class AdkCancellationAndroidTest {
    private val runtime = AdkRuntimeTest()
    private val cancellation = runtime.Cancellation()

    @After
    fun closeEndpoint() = runtime.closeEndpoint()

    @Test
    fun cancelling_an_open_stream_closes_the_http_response() =
        cancellation.`cancelling an open stream closes the HTTP response`()

    @Test
    fun stopping_a_suspended_tool() = cancellation.`stopping a suspended tool cancels the turn`()

    @Test
    fun cancellation_originating_in_a_tool() = cancellation.`a cancellation originating in the tool cancels the turn`()

    @Test
    fun wrapped_cancellation() =
        cancellation.`a wrapped tool cancellation reaches the caller without a diagnostic result`()

    @Test
    fun stopping_during_error_handling() =
        cancellation.`stopping while an error is being worded does not return a diagnostic result`()

    @Test
    fun tool_timeout() = cancellation.`a tool timeout arriving at the error callback remains cancellation`()

    @Test
    fun stopping_during_model_response() =
        cancellation.`stopping while the next model response is pending cancels the turn`()

    @Test
    fun ordinary_tool_failure() = runtime.`a failed tool call is worded for the model`()
}
