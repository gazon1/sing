@file:Suppress("NoRunBlocking") // a measurement harness: the turn is driven synchronously on purpose

package com.singularity.todo.spike.adk

import com.singularity.todo.core.config.RemoteConfigPort
import com.singularity.todo.core.config.RemoteConfigSnapshot
import com.singularity.todo.core.llm.AgentEvent
import com.singularity.todo.core.llm.ModelCatalogPort
import com.singularity.todo.core.llm.ModelResolver
import com.singularity.todo.core.llm.OpenAiConfig
import com.singularity.todo.core.llm.contract.ModelId
import com.singularity.todo.core.llm.contract.ModelStreamFrame
import com.singularity.todo.core.security.ProfileAwareSecureStorage
import com.singularity.todo.feature.ai.AiAgentService
import com.singularity.todo.feature.profile.ProfileId
import com.singularity.todo.test.fakes.FakeProfileRepository
import com.singularity.todo.test.fakes.FakeSecureStorage
import com.singularity.todo.test.fakes.FakeSettingsRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory

/**
 * The cost of the ADK runtime, measured against the runtime the desktop application has today.
 *
 * Two runtimes are measured in the same JVM, one after the other, with the same tool and the
 * same scripted transport:
 *
 * - **the app's own** — [AiAgentService] and its `ToolCallLoop`: what the shipped desktop pays
 *   today;
 * - **ADK's** — the same turn driven through the ADK runner by the spike's bridges.
 *
 * The ADK phase runs second, so its class and heap figures are the *marginal* cost of ADK: what
 * the shipped application would load and hold on top of what it already holds. Its first turn is
 * the cold one — it pays for loading the ADK classes — and its second turn is the steady state.
 *
 * The numbers are a measurement, not a gate: they say what ADK would cost the shipped desktop
 * application, and the report turns them into a recommendation. Run it through
 * `:desktopApp:adkSpikeBenchmark`.
 */
fun main(args: Array<String>) {
    val classes = ManagementFactory.getClassLoadingMXBean()

    val app = measurePhase(classes, ::appTurn)
    val adk = measurePhase(classes, ::adkTurn)

    println(
        """{
           |  "runtime": "adk-spike",
           |  "jvm": "${System.getProperty("java.version")}",
           |  "peakThreads": ${ManagementFactory.getThreadMXBean().threadCount},
           |  "app": {
           |    "coldTurnMillis": ${app.coldMillis},
           |    "warmTurnMillis": ${app.warmMillis},
           |    "heapDeltaBytes": ${app.heapDelta},
           |    "loadedClassesDelta": ${app.classesDelta},
           |    "answer": "${app.answer}"
           |  },
           |  "adk": {
           |    "coldTurnMillis": ${adk.coldMillis},
           |    "warmTurnMillis": ${adk.warmMillis},
           |    "heapDeltaBytes": ${adk.heapDelta},
           |    "loadedClassesDelta": ${adk.classesDelta},
           |    "answer": "${adk.answer}"
           |  },
           |  "adkOverApp": {
           |    "coldTurnMillis": ${adk.coldMillis - app.coldMillis},
           |    "warmTurnMillis": ${adk.warmMillis - app.warmMillis},
           |    "heapDeltaBytes": ${adk.heapDelta - app.heapDelta},
           |    "loadedClassesDelta": ${adk.classesDelta - app.classesDelta}
           |  }
           |}
        """.trimMargin(),
    )
}

/** A turn of the application's own agent: the runtime the desktop application has today. */
private fun appTurn(): String {
    val profiles = FakeProfileRepository()
    val storage = FakeSecureStorage()
    runBlocking {
        storage.write("profiles/${ProfileId.default.value}/${OpenAiConfig.KEY_OPENAI}", "sk-spike")
    }
    val port = scriptedPort()
    val service =
        AiAgentService(
            completionPort = port,
            models =
                object : ModelResolver {
                    override suspend fun resolve(): ModelId = ModelId("openai", "spike-model")
                },
            modelCatalog =
                object : ModelCatalogPort {
                    override suspend fun list(
                        baseUrl: String,
                        apiKey: String,
                    ): List<String> = listOf("spike-model")
                },
            secureStorage = ProfileAwareSecureStorage(storage, profiles),
            settings = FakeSettingsRepository(),
            allTools = listOf(SpikeTool("read_task", "reads a task") { "{\"found\":true}" }),
            remoteConfigPort = FakeRemoteConfig(),
        )
    val events = runBlocking { service.streamChat("hello").toList() }
    return events.filterIsInstance<AgentEvent.TextDelta>().joinToString("") { it.text }
}

/** The same turn, driven through the ADK runner by the spike's bridges. */
private fun adkTurn(): String {
    val tool = SpikeTool("read_task", "reads a task") { "{\"found\":true}" }
    val port = scriptedPort()
    val events = runBlocking { AdkTextGen({ spikeAgent(listOf(tool), port) }).streamChat("hello").toList() }
    return events.filterIsInstance<AgentEvent.TextDelta>().joinToString("") { it.text }
}

/** A transport that answers the same two chunks in both runtimes. */
private fun scriptedPort(): ScriptedCompletionPort =
    ScriptedCompletionPort(listOf(listOf(ModelStreamFrame.TextDelta("Hel"), ModelStreamFrame.TextDelta("lo"))))

/** What one runtime costs: the cold turn, the warm turn, the heap and the classes. */
private data class Phase(
    val coldMillis: Long,
    val warmMillis: Long,
    val heapDelta: Long,
    val classesDelta: Long,
    val answer: String,
)

private fun measurePhase(
    classes: java.lang.management.ClassLoadingMXBean,
    turn: () -> String,
): Phase {
    val heapBefore = usedHeapBytes()
    val classesBefore = classes.totalLoadedClassCount

    val coldStarted = System.nanoTime()
    val answer = turn()
    val coldMillis = (System.nanoTime() - coldStarted) / 1_000_000

    val warmStarted = System.nanoTime()
    val warmAnswer = turn()
    val warmMillis = (System.nanoTime() - warmStarted) / 1_000_000

    // The warm turn must answer exactly what the cold turn answered: a runtime that answers
    // differently between two turns is not being measured, it is behaving differently.
    check(warmAnswer == answer) { "the warm turn answered '$warmAnswer', the cold one answered '$answer'" }

    val heapAfter = usedHeapBytes()
    val classesAfter = classes.totalLoadedClassCount

    return Phase(
        coldMillis = coldMillis,
        warmMillis = warmMillis,
        heapDelta = heapAfter - heapBefore,
        classesDelta = classesAfter - classesBefore,
        answer = answer,
    )
}

/** A remote config whose flags say "everything is on". */
private class FakeRemoteConfig : RemoteConfigPort {
    private val state = MutableStateFlow(RemoteConfigSnapshot.defaults())

    override suspend fun snapshot(): RemoteConfigSnapshot = state.value

    override suspend fun refresh(): Result<RemoteConfigSnapshot> = Result.success(state.value)

    override fun observe(): MutableStateFlow<RemoteConfigSnapshot> = state
}

/** The heap the JVM is using, after asking it to collect. */
private fun usedHeapBytes(): Long {
    val runtime = Runtime.getRuntime()
    repeat(3) {
        System.gc()
        Thread.sleep(50)
    }
    return runtime.totalMemory() - runtime.freeMemory()
}
