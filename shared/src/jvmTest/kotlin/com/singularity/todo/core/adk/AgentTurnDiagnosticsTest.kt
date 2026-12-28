package com.singularity.todo.core.adk

import com.singularity.todo.core.llm.LlmFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The recorder of a failed agent turn: what it records, what it refuses to record, and what
 * it refuses to let change the turn.
 *
 * ## Why this is a unit test
 *
 * The recorder is the application's own: it decides what a diagnostic may carry, how many
 * of them a turn may produce, and that a cancellation is control flow rather than a
 * failure. None of that needs a runner, a model or a socket -- it needs the recorder and
 * a sink.
 *
 * The two halves that do need the runner stay in `AdkRuntimeTest`: that the turn reports
 * a failure to the recorder when the endpoint refuses, and that the plugin's report and
 * the turn's own failure produce one record between them.
 */
@Tag("fast")
class AgentTurnDiagnosticsTest {
    /**
     * A failed turn is recorded once, and only once.
     *
     * ADK may surface the same failure through its plugin and through the turn's own
     * exception path. The recorder owns the registration, so the second report is not a
     * second record.
     */
    @Test
    fun `a failed turn is recorded once, and only once`() =
        runTest {
            val records = mutableListOf<AgentErrorDiagnostic>()
            val diagnostics = AgentTurnDiagnostics(providerId = "openai", sink = records::add)
            val failure = LlmFailure(LlmFailure.Kind.PROVIDER, message = "The model endpoint refused the request.")

            diagnostics.reportFailure(failure)
            diagnostics.reportFailure(failure)

            assertEquals(1, records.size, "the failure was recorded more than once: $records")
        }

    /**
     * The record carries the diagnosis and nothing else.
     *
     * The record is safe to keep: structured metadata about the failure, and no prompt, no
     * model output, no tool payload, no key and no provider text.
     */
    @Test
    fun `the record carries the diagnosis and nothing else`() =
        runTest {
            val records = mutableListOf<AgentErrorDiagnostic>()
            val diagnostics = AgentTurnDiagnostics(providerId = "openai", sink = records::add)

            diagnostics.reportFailure(
                LlmFailure(
                    LlmFailure.Kind.UNAUTHORIZED,
                    status = 401,
                    message = "The model endpoint refused the request.",
                ),
            )

            val record = records.single()
            assertEquals("UNAUTHORIZED", record.category)
            assertEquals("openai", record.providerId)
            assertEquals(401, record.httpStatus)
            assertEquals(AdkNames.AGENT, record.agentName)
            assertEquals(0, record.retryCount)
            assertNull(record.correlationId)
        }

    /**
     * A cancellation is not an agent failure.
     *
     * The reader stopped the turn: that is control flow, and a diagnostic about it would
     * fill the log with the user's own impatience.
     */
    @Test
    fun `a cancellation is not registered as an agent failure by the recorder`() =
        runTest {
            val sinkCalls = AtomicInteger(0)
            val diagnostics = AgentTurnDiagnostics(providerId = "openai", sink = { sinkCalls.incrementAndGet() })

            diagnostics.reportFailure(CancellationException("the reader stopped the turn"))

            assertEquals(0, sinkCalls.get(), "cancellation must not be recorded as an agent error")
        }

    /**
     * A cancellation inside a failure is a cancellation too.
     *
     * A tool that is cancelled inside a wrapper still reaches the recorder as a wrapped
     * cancellation. The cause chain is what the recorder walks, and a failure that hides a
     * cancellation is control flow as well.
     */
    @Test
    fun `a cancellation inside a failure is a cancellation too`() =
        runTest {
            val sinkCalls = AtomicInteger(0)
            val diagnostics = AgentTurnDiagnostics(providerId = "openai", sink = { sinkCalls.incrementAndGet() })

            diagnostics.reportFailure(
                IllegalStateException("the tool was cancelled", CancellationException("the reader stopped the turn")),
            )

            assertEquals(0, sinkCalls.get(), "a wrapped cancellation must not be recorded as an agent error")
        }

    /**
     * A broken sink does not reach the turn's caller.
     *
     * The recorder owns the registration: a sink that fails is a broken diagnostic, not a
     * broken turn. The failure of the sink is not recorded through the sink.
     */
    @Test
    fun `a broken diagnostic sink does not reach the turn's caller`() =
        runTest {
            val sinkCalls = AtomicInteger(0)
            val diagnostics =
                AgentTurnDiagnostics(
                    providerId = "openai",
                    sink = {
                        sinkCalls.incrementAndGet()
                        throw RuntimeException("sink exploded")
                    },
                )
            val failure = LlmFailure(LlmFailure.Kind.PROVIDER, message = "The model endpoint refused the request.")

            diagnostics.reportFailure(failure)
            diagnostics.reportFailure(failure)

            assertEquals(1, sinkCalls.get(), "a failed sink must not be called again")
        }

    /**
     * A real cancellation is not swallowed by the recorder.
     *
     * The sink throws a cancellation of its own while the turn's own coroutine is being
     * cancelled. The cancellation that surfaces is the turn's own -- not the sink's -- and
     * the record is still claimed once.
     */
    @Test
    fun `a real cancellation is not swallowed by the diagnostic recorder`() =
        runTest {
            val sinkCalls = AtomicInteger(0)
            val jobRef = AtomicReference<Job?>(null)
            val diagnostics =
                AgentTurnDiagnostics(
                    providerId = "openai",
                    sink = {
                        sinkCalls.incrementAndGet()
                        // The turn's own coroutine is cancelled while the sink is running.
                        jobRef.get()?.cancel()
                        throw CancellationException("a cancellation the sink saw on its own")
                    },
                )
            val failure = LlmFailure(LlmFailure.Kind.PROVIDER, message = "The model endpoint refused the request.")
            val surfaced = CompletableDeferred<Throwable>()

            val job =
                launch(start = CoroutineStart.LAZY) {
                    try {
                        diagnostics.reportFailure(failure)
                    } catch (cancellation: CancellationException) {
                        surfaced.complete(cancellation)
                        throw cancellation
                    }
                }
            jobRef.set(job)
            job.start()
            job.join()

            assertTrue(job.isCancelled, "the cancellation of the turn must reach the caller")
            assertEquals(1, sinkCalls.get(), "the record is claimed once, even when the sink fails")
            val cause = surfaced.await()
            assertFalse(
                cause.message.orEmpty().contains("a cancellation the sink saw on its own"),
                "the cancellation of the coroutine is the one that surfaces, not the sink's own: $cause",
            )
        }

    /**
     * The retries the transport reported are counted, and only those.
     *
     * The count is the number of retries that really happened: the first attempt is not a
     * retry, and a model call that was never retried is not one either.
     */
    @Test
    fun `the retries the transport reported are counted, and only those`() =
        runTest {
            val records = mutableListOf<AgentErrorDiagnostic>()
            val diagnostics = AgentTurnDiagnostics(providerId = "openai", sink = records::add)

            diagnostics.noteRetry()
            diagnostics.noteRetry()
            diagnostics.reportFailure(
                LlmFailure(
                    LlmFailure.Kind.RATE_LIMITED,
                    status = 429,
                    message = "The model endpoint refused the request.",
                ),
            )

            assertEquals(2, records.single().retryCount)
        }
}
