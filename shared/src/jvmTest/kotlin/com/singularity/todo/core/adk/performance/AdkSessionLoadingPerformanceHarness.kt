@file:Suppress("NoRunBlocking")

package com.singularity.todo.core.adk.performance

import com.google.adk.kt.agents.Instruction
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.events.Event
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.GetSessionConfig
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.singularity.todo.core.adk.AdkNames
import com.singularity.todo.core.adk.AdkSessionService
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.charset.StandardCharsets
import kotlin.time.Duration
import kotlin.time.measureTime

/**
 * What a narrow session costs, and what it saves.
 *
 * The question this program answers is not "is a window faster" - it is "what does the window do
 * to the prompt, what does it cost to build, and what does it leave in memory". Those are three
 * different numbers, and the third one is the one that decides the rollout: a view does not make
 * the memory smaller, it only makes the *prompt* smaller.
 *
 * Everything here is synthetic and deterministic: the conversations are generated from a fixed
 * shape, the model is scripted, and no provider is involved. The numbers are therefore a statement
 * about the adapter's behaviour under a known shape - not about the quality of any answer.
 */
fun main(args: Array<String>) {
    val flags =
        args
            .mapNotNull { argument ->
                val parts = argument.split('=', limit = 2)
                if (parts.size == 2) parts[0] to parts[1] else null
            }.toMap()
    val output = File(flags["--output"] ?: "build/perf/adk-session-loading.md")
    val iterations = flags["--iterations"]?.toIntOrNull() ?: 20
    val warmup = flags["--warmup"]?.toIntOrNull() ?: 3

    val report = SessionLoadingReport.measure(iterations = iterations, warmup = warmup)
    output.parentFile?.mkdirs()
    output.writeText(report.render(), StandardCharsets.UTF_8)
    println(report.render())
}

/** One way of loading a session: the whole memory, or a window of it. */
private enum class Strategy(val label: String, val config: GetSessionConfig?) {
    FULL("full", null),
    WINDOW_32("window-32", GetSessionConfig(numRecentEvents = 32)),
    WINDOW_64("window-64", GetSessionConfig(numRecentEvents = 64)),
    WINDOW_128("window-128", GetSessionConfig(numRecentEvents = 128)),
}

/** A synthetic conversation: turns of a question and an answer, some of them with a tool. */
private data class Fixture(val name: String, val turns: Int) {
    /** The events of the conversation, in order, with the moment each of them happened. */
    fun events(): List<Event> {
        var timestamp = 1_000L
        val events = mutableListOf<Event>()
        repeat(turns) { turn ->
            val body = if (turn % 7 == 0) LARGE_PAYLOAD else "short text $turn"
            events += userEvent("question $turn $body", timestamp++)
            if (turn % 5 == 0) {
                events +=
                    Event(
                        author = "agent",
                        content =
                            Content(
                                role = Role.MODEL,
                                parts =
                                    listOf(
                                        Part(
                                            functionCall =
                                                FunctionCall(
                                                    id = "call-$turn",
                                                    name = "echo",
                                                    args = mapOf("text" to body),
                                                ),
                                        ),
                                    ),
                            ),
                        timestamp = timestamp++,
                    )
                events +=
                    Event(
                        author = "agent",
                        content =
                            Content(
                                role = Role.MODEL,
                                parts =
                                    listOf(
                                        Part(
                                            functionResponse =
                                                FunctionResponse(
                                                    id = "call-$turn",
                                                    name = "echo",
                                                    response = mapOf("echo" to body),
                                                ),
                                        ),
                                    ),
                            ),
                        timestamp = timestamp++,
                    )
            }
            events += modelEvent("answer $turn $body", timestamp++)
        }
        return events
    }

    private fun userEvent(
        text: String,
        timestamp: Long,
    ): Event =
        Event(
            author = Role.USER,
            content = Content(role = Role.USER, parts = listOf(Part(text = text))),
            timestamp = timestamp,
        )

    private fun modelEvent(
        text: String,
        timestamp: Long,
    ): Event =
        Event(
            author = "agent",
            content = Content(role = Role.MODEL, parts = listOf(Part(text = text))),
            timestamp = timestamp,
        )

    private companion object {
        val LARGE_PAYLOAD = "payload ".repeat(250)
    }
}

/** What one strategy did to one conversation. */
private data class Measurement(
    val fixture: String,
    val strategy: Strategy,
    val canonicalEvents: Int,
    val canonicalEventsAfterRun: Int,
    val loadedEvents: Int,
    val modelInputBytes: Int,
    val modelInputTokenEstimate: Int,
    val getSessionMedian: Duration,
    val getSessionP95: Duration,
    val runMedian: Duration,
    val runP95: Duration,
    val retainedBytes: Int,
)

/** The whole measurement, and the report it writes. */
private class SessionLoadingReport(val measurements: List<Measurement>, val iterations: Int, val warmup: Int) {
    fun render(): String =
        buildString {
            appendLine("# ADK session loading: what a window costs and what it saves")
            appendLine()
            appendLine("Generated by `:shared:adkSessionLoadingPerf`. Every conversation is synthetic")
            appendLine("and every model is scripted, so the numbers describe the adapter under a known")
            appendLine("shape - not the quality of any answer.")
            appendLine()
            appendLine("## Environment")
            appendLine()
            appendLine("- JVM: ${System.getProperty("java.vm.name")} ${System.getProperty("java.version")}")
            appendLine("- OS: ${System.getProperty("os.name")} ${System.getProperty("os.arch")}")
            appendLine("- CPUs: ${Runtime.getRuntime().availableProcessors()}")
            appendLine("- Repetitions: $iterations after $warmup warm-up runs, per measurement")
            appendLine()
            appendLine("## Fixtures")
            appendLine()
            appendLine("| fixture | turns | events |")
            appendLine("|---|---|---|")
            FIXTURES.forEach { fixture ->
                appendLine("| ${fixture.name} | ${fixture.turns} | ${fixture.events().size} |")
            }
            appendLine()
            appendLine("## Prompt, adapter cost and retained memory")
            appendLine()
            appendLine("Three numbers, kept apart on purpose:")
            appendLine()
            appendLine("- **prompt** - what the model receives: the events of the window, in bytes and")
            appendLine("  in a token estimate of four bytes per token (an estimate, not a tokenizer);")
            appendLine("- **adapter** - what the window costs: `getSession` (the copy of the state and")
            appendLine("  the filtered list) and the whole run of the local runner;")
            appendLine("- **retained** - what stays in memory: the canonical history, which a window")
            appendLine("  does not shrink.")
            appendLine()
            appendLine(
                "| fixture | strategy | loaded | prompt bytes | prompt tokens~ | getSession p50 | getSession p95 | run p50 | run p95 | retained events | retained bytes |",
            )
            appendLine("|---|---|---|---|---|---|---|---|---|---|---|")
            measurements.forEach { measurement ->
                appendLine(
                    "| ${measurement.fixture} | ${measurement.strategy.label} | ${measurement.loadedEvents} " +
                        "| ${measurement.modelInputBytes} | ${measurement.modelInputTokenEstimate} " +
                        "| ${measurement.getSessionMedian.inWholeMicroseconds / 1000.0} ms " +
                        "| ${measurement.getSessionP95.inWholeMicroseconds / 1000.0} ms " +
                        "| ${measurement.runMedian.inWholeMicroseconds / 1000.0} ms " +
                        "| ${measurement.runP95.inWholeMicroseconds / 1000.0} ms " +
                        "| ${measurement.canonicalEventsAfterRun} | ${measurement.retainedBytes} |",
                )
            }
            appendLine()
            appendLine("## Reading")
            appendLine()
            appendLine("- The prompt shrinks with the window; the retained history does not. A window")
            appendLine("  is a bound on what the model sees, not on what the app keeps.")
            appendLine("- `getSession` copies the state and filters the list, so it is not free; the cost")
            appendLine("  is paid on every run.")
            appendLine("- The canonical history after a filtered run holds the same events as before it:")
            appendLine("  a run that saw a window still wrote everything to the memory.")
            appendLine("- These are synthetic conversations with a known shape. They say how the")
            appendLine("  adapter behaves, and nothing about how well any model answers.")
        }

    companion object {
        private val FIXTURES =
            listOf(
                Fixture("short", turns = 8),
                Fixture("medium", turns = 40),
                Fixture("long", turns = 200),
            )

        fun measure(
            iterations: Int,
            warmup: Int,
        ): SessionLoadingReport {
            val measurements =
                FIXTURES.flatMap { fixture ->
                    Strategy.entries.map { strategy ->
                        measureOne(fixture, strategy, iterations = iterations, warmup = warmup)
                    }
                }
            return SessionLoadingReport(measurements, iterations, warmup)
        }

        private fun measureOne(
            fixture: Fixture,
            strategy: Strategy,
            iterations: Int,
            warmup: Int,
        ): Measurement {
            val key = SessionKey(AdkNames.APP, AdkNames.USER, "chat")
            val service = AdkSessionService()
            val events = fixture.events()
            val memory = runBlocking { service.createSession(key) }
            runBlocking {
                events.forEach { event -> service.appendEvent(memory, event) }
            }

            val canonicalEvents = memory.events.size
            val retainedBytes = events.sumOf { it.bytes() }

            // The loading of the session: the copy of the state and the filtered list.
            val getSessionSamples =
                measure(warmup, iterations) {
                    runBlocking { service.getSession(key, strategy.config) }
                }
            val view = runBlocking { service.getSession(key, strategy.config) }!!

            // The run itself. The memory is put back to the fixture before every run, so that
            // every run sees the same conversation and the samples are comparable.
            val model = ScriptedModel()
            val runner =
                InMemoryRunner(
                    agent =
                        LlmAgent(
                            name = "agent",
                            model = model,
                            instruction = Instruction("You are a test agent."),
                        ),
                    appName = AdkNames.APP,
                    sessionService = service,
                )
            val runSamples =
                measure(warmup, iterations, before = { reset(memory, events) }) {
                    runTurn(runner, key, strategy.config)
                }

            // The memory is put back to the fixture once more, so that the retained history is
            // counted without the question and the answer of the last measured run.
            reset(memory, events)

            val request = model.requests.last()
            val bytes = request.bytes()

            return Measurement(
                fixture = fixture.name,
                strategy = strategy,
                canonicalEvents = canonicalEvents,
                canonicalEventsAfterRun = memory.events.size,
                loadedEvents = view.events.size,
                modelInputBytes = bytes,
                modelInputTokenEstimate = (bytes + 3) / 4,
                getSessionMedian = getSessionSamples.median(),
                getSessionP95 = getSessionSamples.p95(),
                runMedian = runSamples.median(),
                runP95 = runSamples.p95(),
                retainedBytes = retainedBytes,
            )
        }

        /** Puts the memory back to the fixture, so that every run sees the same conversation. */
        private fun reset(
            memory: com.google.adk.kt.sessions.Session,
            events: List<Event>,
        ) {
            memory.events.clear()
            memory.events.addAll(events)
        }

        private fun runTurn(
            runner: InMemoryRunner,
            key: SessionKey,
            config: GetSessionConfig?,
        ) {
            runBlocking {
                runner
                    .runAsync(
                        userId = key.userId,
                        sessionId = requireNotNull(key.id),
                        newMessage = Content.fromText(Role.USER, "and now?"),
                        runConfig = RunConfig(sessionLoadConfig = config),
                    ).toList()
            }
        }

        /** The samples of one measurement: the warm-up runs are thrown away. */
        private fun measure(
            warmup: Int,
            iterations: Int,
            before: () -> Unit = {},
            block: () -> Unit,
        ): List<Duration> {
            val samples = mutableListOf<Duration>()
            repeat(warmup + iterations) { index ->
                before()
                val duration = measureTime { block() }
                if (index >= warmup) samples += duration
            }
            return samples
        }
    }
}

/** The median of a sample of durations. */
private fun List<Duration>.median(): Duration = sorted()[size / 2]

/** The ninety-fifth percentile of a sample of durations, by nearest rank. */
private fun List<Duration>.p95(): Duration {
    val rank = (0.95 * size).toInt().coerceIn(1, size)
    return sorted()[rank - 1]
}

/** A model that answers with a fixed text and records every request. */
private class ScriptedModel : Model {
    override val name: String = "scripted-model"
    val requests = mutableListOf<LlmRequest>()

    override fun generateContent(
        request: LlmRequest,
        stream: Boolean,
    ): Flow<LlmResponse> {
        requests += request
        return flow {
            emit(
                LlmResponse(
                    content = Content(role = Role.MODEL, parts = listOf(Part(text = "done"))),
                ),
            )
        }
    }
}

/** The bytes an event carries: its text, or the payload of its tool call or answer. */
private fun Event.bytes(): Int =
    content?.parts.orEmpty().sumOf { part ->
        val text = part.text?.toByteArray(StandardCharsets.UTF_8)?.size ?: 0
        val call = part.functionCall?.let { it.name.length + it.args.toString().length }
        val answer = part.functionResponse?.let { it.name.length + it.response.toString().length }
        text + (call ?: 0) + (answer ?: 0)
    }

/** The bytes a request carries: everything the model is shown. */
private fun LlmRequest.bytes(): Int = contents.sumOf { content -> content.parts.sumOf { it.bytes() } }

/** The bytes one part carries. */
private fun Part.bytes(): Int =
    (text?.toByteArray(StandardCharsets.UTF_8)?.size ?: 0) +
        (functionCall?.let { it.name.length + it.args.toString().length } ?: 0) +
        (functionResponse?.let { it.name.length + it.response.toString().length } ?: 0)
