// A command-line entry point blocks until its one command finishes: there is no
// longer-lived scope to launch the work into.
@file:Suppress("NoRunBlocking")

package com.singularity.todo.importer

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.long
import com.singularity.todo.core.backup.BackupPayload
import com.singularity.todo.core.serialization.StableJson
import kotlinx.coroutines.runBlocking
import org.jgrapht.generate.GnmRandomGraphGenerator
import org.jgrapht.graph.DefaultEdge
import org.jgrapht.graph.SimpleGraph
import org.jgrapht.util.SupplierUtil
import java.io.File
import java.lang.management.ManagementFactory
import java.lang.management.MemoryType
import java.util.Locale
import java.util.jar.JarFile
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Measures what the generator costs (#3449).
 *
 * The question the measurement answers is narrow: **is the generator's own
 * overhead a problem?** It materializes the whole dataset in memory and encodes
 * it as JSON, and two libraries sit inside that work — Datafaker for the
 * decorative text and JGraphT for the graph work. Whether any of that deserves
 * to be streamed, stored differently or dropped is a question of measurement, not
 * of taste.
 *
 * So the command measures the phases that exist as seams — generation,
 * validation, preparation (the serialization), publication — and probes the two
 * libraries on their own, so their share of the generation time is a number
 * rather than a guess.
 *
 * The report is lines of `key=value`: a person reads it, and a script can grep
 * it. There is no threshold anywhere: a number that is too slow on one machine
 * is not a failure of a test, and the numbers are only comparable between runs
 * of the same machine, the same JVM options and the same seed.
 */
class GeneratorBenchCommand : CliktCommand(name = "bench") {
    override fun help(context: com.github.ajalt.clikt.core.Context): String =
        "Measures the cost of the generator: the phases of a run, the peak heap of the run, " +
            "and the share of Datafaker and JGraphT in it. Prints key=value lines; there is no " +
            "pass/fail threshold (#3449)."

    val output by option("--output", help = "Directory the dataset is published into").required()
    val format by option(
        "--format",
        help = "Output form: 'zip' (a native backup archive) or 'dir' (a dataset directory)",
    ).default("zip")
    val seed by option("--seed", help = "Deterministic generation seed").long()
    val profileName by option("--profile", help = "Named profile: 1k, 10k, 50k, 100k")
    val tasks by option("--tasks", help = "Number of tasks (without a profile)").int()
    val repeats by option(
        "--repeat",
        help = "How many times the run is repeated. The fastest run is reported; the peak heap is the highest one seen",
    ).int().default(3)
    val probeCalls by option(
        "--probe-calls",
        help = "How many times each fake-text call is timed for the Datafaker probe",
    ).int().default(50)

    override fun run() {
        val params = resolveParams()
        val asDirectory =
            when (format.lowercase()) {
                "zip" -> false
                "dir" -> true
                else -> error("unknown --format '$format' — expected 'zip' or 'dir'")
            }
        val publisher = SyntheticDatasetPublisher()
        val destination = File(output, if (asDirectory) "dataset-directory" else "dataset.zip").absolutePath

        val runs = mutableListOf<RunTimes>()
        var last: SyntheticArchive? = null
        // The live set of the heap after each phase: the peak of the process is
        // a number, and a number that says nothing about *which* phase held
        // it. These four say it.
        var live = HeapSamples()
        repeat(repeats) {
            val startedAt = System.nanoTime()
            val generated = SyntheticBackupGenerator.generate(params)
            val afterGenerate = System.nanoTime()
            live = live.copy(afterGenerate = liveHeapMb())
            SyntheticBackupValidator.validate(generated.payload)
            val afterValidate = System.nanoTime()
            live = live.copy(afterValidate = liveHeapMb())
            val prepared = SyntheticBackupPreparator().prepare(generated)
            val afterPrepare = System.nanoTime()
            live = live.copy(afterPrepare = liveHeapMb())
            val archive =
                SyntheticArchive(
                    prepared.dataset,
                    prepared.nativeManifest,
                    prepared.payloadBytes,
                    prepared.nativeManifestBytes,
                )
            val sidecar =
                StableJson
                    .encodeToString(
                        GenerateManifest.serializer(),
                        SyntheticBackupArchive.buildSidecar(archive),
                    ).encodeToByteArray()
            // The dataset directory form refuses to be published over an
            // existing one, and the benchmark publishes once per repeat: the
            // destination of the run is the benchmark's own, so it is cleared.
            File(destination).deleteRecursively()
            File(destination + ".json").delete()
            runBlocking {
                if (asDirectory) {
                    publisher.publishDirectory(archive, destination, sidecar)
                } else {
                    publisher.publishArchive(archive, destination, sidecar, destination + ".json")
                }
            }
            val afterPublish = System.nanoTime()
            live = live.copy(afterPublish = liveHeapMb())
            runs +=
                RunTimes(
                    generate = afterGenerate - startedAt,
                    validate = afterValidate - afterGenerate,
                    prepare = afterPrepare - afterValidate,
                    publish = afterPublish - afterPrepare,
                )
            last = archive
        }

        val archive = last ?: error("nothing was measured")
        report(
            archive,
            params,
            runs,
            destination,
            asDirectory,
            live,
        )
    }

    private fun resolveParams(): GenerateParams {
        val seedValue = seed ?: DEFAULT_SEED
        val profile =
            profileName?.let { requested ->
                GenerateProfile.fromCliName(requested) ?: error("unknown profile '$requested'")
            }
        val taskCount = tasks
        return when {
            profile != null -> SyntheticBackupGenerator.defaultParams(profile, seedValue)
            taskCount != null -> SyntheticBackupGenerator.customDefaults(seedValue, taskCount)
            else -> error("--profile or --tasks is required")
        }
    }

    /**
     * Prints the report: the phases, the heap, the context of the run, and the
     * two library probes.
     */
    @Suppress("LongParameterList") // Each live heap sample is a named report column.
    private fun report(
        archive: SyntheticArchive,
        params: GenerateParams,
        runs: List<RunTimes>,
        destination: String,
        asDirectory: Boolean,
        live: HeapSamples,
    ) {
        val payload = archive.dataset.payload
        val counts = archive.dataset.manifest.actualCounts
        println("seed=${params.seed}")
        println("profile=${params.profile ?: "custom"}")
        println("tasks=${params.tasks}")
        println("generatorVersion=${GENERATOR_VERSION}")
        println("params=${StableJson.encodeToString(GenerateParams.serializer(), params)}")
        println("locale=${Locale.ENGLISH}")
        println("datafakerVersion=${libraryVersion(net.datafaker.Faker::class.java)}")
        println("jgraphtVersion=${libraryVersion(org.jgrapht.Graph::class.java)}")
        println("jvm=${System.getProperty("java.vm.name")} ${System.getProperty("java.version")}")
        println("jvmMaxHeapMb=${Runtime.getRuntime().maxMemory() / (1024 * 1024)}")
        println("os=${System.getProperty("os.name")} ${System.getProperty("os.arch")}")
        println("processors=${Runtime.getRuntime().availableProcessors()}")
        println("format=${if (asDirectory) "dir" else "zip"}")
        println("destination=$destination")
        println("repeats=${runs.size}")

        println("phase.generate.minMs=${runs.minOf { it.generate } / 1_000_000}")
        println("phase.validate.minMs=${runs.minOf { it.validate } / 1_000_000}")
        println("phase.prepare.minMs=${runs.minOf { it.prepare } / 1_000_000}")
        println("phase.publish.minMs=${runs.minOf { it.publish } / 1_000_000}")
        println(
            "phase.total.minMs=" +
                runs.minOf { it.generate + it.validate + it.prepare + it.publish } / 1_000_000,
        )

        println("heap.peakPoolSumMb=${peakHeapMb()}")
        println("heap.liveAfterGenerateMb=${live.afterGenerate}")
        println("heap.liveAfterValidateMb=${live.afterValidate}")
        println("heap.liveAfterPrepareMb=${live.afterPrepare}")
        println("heap.liveAfterPublishMb=${live.afterPublish}")
        println("rss.peakMb=${peakRssMb() ?: -1}")

        println("payload.bytes=${archive.payloadBytes.size}")
        println("manifest.bytes=${archive.manifestBytes.size}")
        println("published.bytes=${publishedBytes(destination, asDirectory)}")
        println("counts=${StableJson.encodeToString(ActualCounts.serializer(), counts)}")
        println("graph.vertices=${payload.tasks.size}")
        println("graph.edges=${payload.taskDependencies.size}")

        val text = fakeTextProbe(payload, params.seed, probeCalls)
        println("lib.datafaker.estimatedMs=${text.estimatedMs}")
        text.perCall.forEach { (name, nanos) -> println("lib.datafaker.perCallNs.$name=$nanos") }
        val graph = graphProbe(payload, params)
        println("lib.jgrapht.dependencyGraphMs=${graph.dependencyGraphMs}")
        println("lib.jgrapht.adapterAndCycleMs=${graph.adapterAndCycleMs}")
    }

    /**
     * The share of the generation the fake text costs.
     *
     * The provider is timed on its own — every method it offers, the number of
     * times the generator calls it — and the calls the dataset made are counted
     * out of the payload. The result is an estimate: the provider is a part of
     * the generation, and the estimate is what the generation would cost without
     * it.
     */
    private fun fakeTextProbe(
        payload: BackupPayload,
        seed: Long,
        calls: Int,
    ): TextProbe {
        val provider = SyntheticBackupDataProvider(seed xor 0x5EED_F00D_1234_5678L)
        val perCall = linkedMapOf<String, Long>()

        fun time(
            name: String,
            count: Int,
            call: () -> Any?,
        ) {
            if (count <= 0 || calls <= 0) return
            // A warm-up, and the best of three batches: the first calls of a
            // provider method pay for the JIT and for the caches the library
            // fills on the way, and a batch that pays for them reports the cost
            // of the warm-up rather than the cost of the text.
            repeat(WARMUP_CALLS) { call() }
            var best = Long.MAX_VALUE
            repeat(BATCHES) {
                val start = System.nanoTime()
                repeat(calls) { call() }
                val perCallNanos = (System.nanoTime() - start) / calls
                if (perCallNanos < best) best = perCallNanos
            }
            perCall[name] = best
        }
        time("projectName", payload.projects.size) { provider.projectName() }
        time("projectDescription", payload.projects.size) { provider.projectDescription() }
        time("taskTitle", payload.tasks.size) { provider.taskTitle() }
        time("taskDescription", payload.tasks.size) { provider.taskDescription() }
        time("tagName", payload.tags.size) { provider.tagName() }
        time("tagGroupName", payload.tagGroups.size) { provider.tagGroupName() }
        time("noteTitle", payload.notes.size) { provider.noteTitle() }
        time("noteBody", payload.notes.size) { provider.noteBody() }
        time("checklistTitle", payload.checklistItems.size) { provider.checklistTitle() }
        time("agendaViewName", payload.agendaViews.size) { provider.agendaViewName() }
        time("savedSearchName", payload.savedSearches.size) { provider.savedSearchName() }

        val counts =
            mapOf(
                "projectName" to payload.projects.size,
                "projectDescription" to payload.projects.size,
                "taskTitle" to payload.tasks.size,
                "taskDescription" to payload.tasks.size,
                "tagName" to payload.tags.size,
                "tagGroupName" to payload.tagGroups.size,
                "noteTitle" to payload.notes.size,
                "noteBody" to payload.notes.size,
                "checklistTitle" to payload.checklistItems.size,
                "agendaViewName" to payload.agendaViews.size,
                "savedSearchName" to payload.savedSearches.size,
            )
        val estimatedNanos = perCall.entries.sumOf { (name, nanos) -> nanos * (counts[name] ?: 0) }
        return TextProbe(perCall, estimatedNanos / 1_000_000)
    }

    /**
     * The share of the generation the graph work costs.
     *
     * Two parts: the dependency graph the generator builds (the same JGraphT
     * call, with the same vertex and edge counts), and the adapter the validator
     * uses (building the three graphs of the payload and looking for a cycle in
     * each).
     */
    private fun graphProbe(
        payload: BackupPayload,
        params: GenerateParams,
    ): GraphProbe {
        val nodeCount = payload.tasks.size
        val requestedEdges = (nodeCount.toDouble() * params.dependencyDensity).roundToInt()
        var dependencyGraphMs = 0L
        if (nodeCount > 1 && requestedEdges > 0) {
            val random = java.util.Random(Random(params.seed xor DEPENDENCY_RANDOM_SALT).nextLong())
            val graph =
                SimpleGraph<Int, DefaultEdge>(
                    SupplierUtil.createIntegerSupplier(),
                    SupplierUtil.DEFAULT_EDGE_SUPPLIER,
                    false,
                )
            val start = System.nanoTime()
            GnmRandomGraphGenerator<Int, DefaultEdge>(nodeCount, requestedEdges, random, false, false)
                .generateGraph(graph)
            dependencyGraphMs = (System.nanoTime() - start) / 1_000_000
        }
        val start = System.nanoTime()
        val projectGraph = SyntheticBackupGraphs.projectHierarchyGraph(payload)
        SyntheticBackupGraphs.findCycleVertex(projectGraph)
        val taskGraph = SyntheticBackupGraphs.taskHierarchyGraph(payload)
        SyntheticBackupGraphs.findCycleVertex(taskGraph)
        val dependencyGraph = SyntheticBackupGraphs.taskDependencyGraph(payload)
        SyntheticBackupGraphs.findCycleVertex(dependencyGraph)
        val adapterAndCycleMs = (System.nanoTime() - start) / 1_000_000
        return GraphProbe(dependencyGraphMs, adapterAndCycleMs)
    }

    /**
     * The version of the library a class came from, read out of the jar it is in.
     *
     * The Maven artifacts of both libraries carry their version in
     * `META-INF/maven/.../pom.properties`, and that is where a measurement reads
     * it from: a version hard-coded in the report would be a version somebody
     * remembered to update.
     */
    private fun libraryVersion(clazz: Class<*>): String {
        val location = clazz.protectionDomain?.codeSource?.location ?: return "unknown"
        val path = File(location.toURI()).path
        return runCatching {
            JarFile(path).use { jar ->
                val entry =
                    jar.entries().asSequence().firstOrNull {
                        it.name.startsWith("META-INF/maven/") && it.name.endsWith("/pom.properties")
                    } ?: return "unknown"
                val version =
                    jar
                        .getInputStream(entry)
                        .bufferedReader()
                        .readLines()
                        .firstOrNull { it.startsWith("version=") }
                        ?.removePrefix("version=")
                version ?: "unknown"
            }
        }.getOrDefault("unknown")
    }

    /** The peak of the heap, as the sum of the peaks of its pools. */
    private fun peakHeapMb(): Long =
        ManagementFactory
            .getMemoryPoolMXBeans()
            .filter { it.type == MemoryType.HEAP }
            .mapNotNull { it.peakUsage?.used }
            .sum() / (1024 * 1024)

    /** The live set of the heap, as the sum of the used bytes of its pools. */
    private fun liveHeapMb(): Long =
        ManagementFactory
            .getMemoryPoolMXBeans()
            .filter { it.type == MemoryType.HEAP }
            .mapNotNull { it.usage?.used }
            .sum() / (1024 * 1024)

    /**
     * The high-water mark of the process' resident memory, when the OS reports
     * it. It is the one number that is not a heap-pool estimate: it is what the
     * machine actually gave the process.
     */
    private fun peakRssMb(): Long? {
        val status = File("/proc/self/status").takeIf { it.isFile }?.readText() ?: return null
        val line = status.lineSequence().firstOrNull { it.startsWith("VmHWM:") } ?: return null
        val kilobytes = line.split(Regex("[^0-9]+")).firstOrNull { it.isNotEmpty() } ?: return null
        return kilobytes.toLongOrNull()?.div(1024)
    }

    private fun publishedBytes(
        destination: String,
        asDirectory: Boolean,
    ): Long =
        if (asDirectory) {
            File(destination).walkTopDown().filter { it.isFile }.sumOf { it.length() }
        } else {
            File(destination).length()
        }

    private data class RunTimes(val generate: Long, val validate: Long, val prepare: Long, val publish: Long)

    /** The live set of the heap after each phase of the run, in megabytes. */
    private data class HeapSamples(
        val afterGenerate: Long = 0,
        val afterValidate: Long = 0,
        val afterPrepare: Long = 0,
        val afterPublish: Long = 0,
    )

    private data class TextProbe(val perCall: Map<String, Long>, val estimatedMs: Long)

    private data class GraphProbe(val dependencyGraphMs: Long, val adapterAndCycleMs: Long)

    private companion object {
        const val DEFAULT_SEED = 4242L
        const val WARMUP_CALLS = 5
        const val BATCHES = 3
    }
}
