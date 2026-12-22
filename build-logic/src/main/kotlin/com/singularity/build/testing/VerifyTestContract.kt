package com.singularity.build.testing

import groovy.json.JsonOutput
import org.gradle.api.DefaultTask
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction

// Inspect the final Test configuration, including module and plugin overrides.
abstract class VerifyTestContract : DefaultTask() {
    @get:Input
    abstract val findings: ListProperty<String>

    @get:Input
    abstract val counts: MapProperty<String, Int>

    @get:Optional
    @get:OutputFile
    abstract val verdictFile: RegularFileProperty

    init {
        counts.convention(emptyMap())
        outputs.upToDateWhen { false }
    }

    @TaskAction
    fun verify() {
        val errors = findings.get()
        verdictFile.orNull?.asFile?.let { file ->
            file.parentFile.mkdirs()
            val verdict =
                mapOf("passed" to errors.isEmpty(), "blocking_errors" to errors, "findings" to errors) + counts.get()
            file.writeText(JsonOutput.toJson(verdict))
        }
        check(errors.isEmpty()) { errors.joinToString("\n") }
        logger.lifecycle("$name: all configured Test tasks satisfy the contract")
    }
}
