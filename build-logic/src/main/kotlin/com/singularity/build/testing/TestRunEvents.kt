package com.singularity.build.testing

import org.gradle.api.Action
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.internal.tasks.testing.filter.DefaultTestFilter
import org.gradle.api.provider.MapProperty
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions
import org.gradle.build.event.BuildEventsListenerRegistry
import org.gradle.tooling.events.FinishEvent
import org.gradle.tooling.events.OperationCompletionListener
import org.gradle.tooling.events.task.TaskFinishEvent
import org.gradle.tooling.events.task.TaskSkippedResult
import org.gradle.tooling.events.task.TaskSuccessResult
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
import javax.inject.Inject

// Task result metadata belongs to the invocation, including when Gradle
// restores or reuses XML. It must stay outside cacheable Test outputs.
object TestRunEvents {
    interface Parameters : BuildServiceParameters {
        val directory: DirectoryProperty
        val reportDirectories: MapProperty<String, String>
    }

    abstract class Listener :
        BuildService<Parameters>,
        OperationCompletionListener {
        override fun onFinish(event: FinishEvent) {
            if (event !is TaskFinishEvent) return
            val task = event.descriptor.taskPath
            val resultDirectory = parameters.reportDirectories.get()[task] ?: return
            val result = event.result
            val outcome =
                when (result) {
                    is TaskSuccessResult -> {
                        when {
                            result.isFromCache -> "FROM-CACHE"
                            result.isUpToDate -> "UP-TO-DATE"
                            else -> "EXECUTED"
                        }
                    }

                    is TaskSkippedResult -> {
                        if (result.skipMessage == "NO-SOURCE") "NO-SOURCE" else "SKIPPED"
                    }

                    else -> {
                        "FAILED"
                    }
                }
            val manifest = File(resultDirectory).resolve("run-manifest.properties")
            val digest =
                if (resultDirectory.isNotEmpty() && manifest.isFile) {
                    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(manifest.readBytes()))
                } else {
                    ""
                }
            writeTestOutcomeFile(
                parameters.directory.get().asFile,
                task,
                outcome,
                result.startTime,
                result.endTime,
                resultDirectory,
                digest,
            )
        }
    }

    class Registration
        @Inject
        constructor(private val events: BuildEventsListenerRegistry) :
        Plugin<Project> {
            override fun apply(project: Project) {
                val listener =
                    project.gradle.sharedServices.registerIfAbsent("testRunEvents", Listener::class.java) {
                        parameters.directory.set(project.layout.buildDirectory.dir("test-run-outcomes"))
                        parameters.reportDirectories.set(emptyMap())
                    }
                events.onTaskCompletion(listener)
            }
        }
}

// Atomically publish one task completion event under build/test-run-outcomes.
// The completion listener and the test action share this format so a cold
// cache-store run (where the listener gets no event) and a warm run (where it
// does) produce the same file.
internal fun writeTestOutcomeFile(
    outcomeDirectory: File,
    taskPath: String,
    outcome: String,
    startedAt: Long,
    finishedAt: Long,
    resultDirectory: String,
    manifestSha256: String,
) {
    val file =
        outcomeDirectory
            .resolve(taskPath.removePrefix(":").replace(':', '/') + ".properties")
    file.parentFile.mkdirs()
    val temporary = Files.createTempFile(file.parentFile.toPath(), "outcome-", ".tmp")
    temporary.toFile().writeText(
        "task=$taskPath\noutcome=$outcome\nstartedAt=$startedAt\nfinishedAt=$finishedAt\n" +
            "resultDirectory=$resultDirectory\nmanifestSha256=$manifestSha256\n",
    )
    Files.move(temporary, file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
}

internal fun Test.configureRunManifest(events: TestRunEvents.Parameters) {
    // Snapshot configuration-time report metadata by value. Mapping the
    // Report output provider directly would attach task-output provenance
    // to the build service parameters and break Configuration Cache.
    val xmlReport = reports.junitXml
    val resultDirectory =
        project.providers.provider {
            if (xmlReport.required.get()) {
                xmlReport.outputLocation
                    .get()
                    .asFile.absolutePath
            } else {
                ""
            }
        }
    events.reportDirectories.put(path, resultDirectory)
    val selectedPopulation = (project.findProperty("test.population") as String?) ?: ""
    val selectedTags = (project.findProperty("test.tags") as String?) ?: ""
    inputs.property("runManifestTaskPath", path)
    inputs.property("runManifestPopulation", selectedPopulation)
    inputs.property("runManifestTags", selectedTags)
    doLast(WriteTestRunManifest(selectedPopulation, selectedTags, events))
}

private class WriteTestRunManifest(
    private val selectedPopulation: String,
    private val selectedTags: String,
    private val events: TestRunEvents.Parameters,
) : Action<Task> {
    override fun execute(task: Task) {
        with(task as Test) {
            if (!reports.junitXml.required.get()) return
            // Gradle separates --tests patterns from the suite's configured filter.
            // The latter partitions the regular and architecture tasks by design.
            val filters = (filter as DefaultTestFilter).commandLineIncludePatterns
            val tagOptions = options as? JUnitPlatformOptions
            val runDir =
                reports.junitXml.outputLocation
                    .get()
                    .asFile
            runDir.mkdirs()
            val executed = runDir.listFiles()?.count { it.name.startsWith("TEST-") && it.name.endsWith(".xml") } ?: 0
            val manifestFinishedAt = System.currentTimeMillis()
            val manifestFile = runDir.resolve("run-manifest.properties")
            manifestFile.writeText(
                """
                task=$name
                taskPath=$path
                partial=${filters.isNotEmpty()}
                filters=${filters.joinToString(",")}
                configuredFilters=${filter.includePatterns.joinToString(",")}
                configuredExcludes=${filter.excludePatterns.joinToString(",")}
                effectiveIncludeTags=${tagOptions?.includeTags.orEmpty().sorted().joinToString(",")}
                effectiveExcludeTags=${tagOptions?.excludeTags.orEmpty().sorted().joinToString(",")}
                population=$selectedPopulation
                tags=$selectedTags
                executedClasses=$executed
                finishedAt=$manifestFinishedAt
                """.trimIndent() + "\n",
            )
            // The build-events listener does not record the outcome on a cold
            // configuration-cache store run in the included build (its task-capturing
            // provider cannot be re-resolved after isolation, and the event is not
            // redelivered). The test action always runs for an executed suite, so record
            // the same outcome file here. The listener stays the writer for skipped,
            // failed and cache-reused runs and atomically overwrites this on warm runs.
            val digest =
                HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(manifestFile.readBytes()),
                )
            writeTestOutcomeFile(
                events.directory.get().asFile,
                path,
                "EXECUTED",
                manifestFinishedAt,
                System.currentTimeMillis(),
                runDir.absolutePath,
                digest,
            )
        }
    }
}
