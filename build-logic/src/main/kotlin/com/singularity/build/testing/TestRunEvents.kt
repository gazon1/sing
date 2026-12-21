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
            val file =
                parameters.directory
                    .get()
                    .asFile
                    .resolve(task.removePrefix(":").replace(':', '/') + ".properties")
            file.parentFile.mkdirs()
            val temporary = Files.createTempFile(file.parentFile.toPath(), "outcome-", ".tmp")
            val manifest = File(resultDirectory).resolve("run-manifest.properties")
            val digest =
                if (resultDirectory.isNotEmpty() && manifest.isFile) {
                    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(manifest.readBytes()))
                } else {
                    ""
                }
            temporary.toFile().writeText(
                "task=$task\noutcome=$outcome\nstartedAt=${result.startTime}\nfinishedAt=${result.endTime}\n" +
                    "resultDirectory=$resultDirectory\nmanifestSha256=$digest\n",
            )
            Files.move(temporary, file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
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
    doLast(WriteTestRunManifest(selectedPopulation, selectedTags))
}

private class WriteTestRunManifest(private val selectedPopulation: String, private val selectedTags: String) :
    Action<Task> {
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
            runDir.resolve("run-manifest.properties").writeText(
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
                finishedAt=${System.currentTimeMillis()}
                """.trimIndent() + "\n",
            )
        }
    }
}
