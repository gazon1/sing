package com.singularity.build.testing

import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.kotlin.dsl.extra
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.withType

/** Apply shared test configuration before the project configures its individual suites. */
fun configureTestConventions(project: Project) {
    with(project) {
        tasks.withType<Test>().configureEach {
            // Cached XML is not a new test run. Preserve the existing no-build-cache policy for Test tasks.
            outputs.cacheIf { false }
            reports.junitXml.mergeReruns.set(true)
            testLogging {
                events("failed", "skipped")
                exceptionFormat = TestExceptionFormat.FULL
            }
        }
        if (project == rootProject) return
        val memoryBudget = rootProject.extensions.getByType<TestMemoryBudget>()
        val populations =
            (gradle.extra["test.populations"] as? Map<*, *>)
                ?.entries
                ?.associate { (name, tags) -> name.toString() to tags.toString() }
                ?: emptyMap()
        val population = providers.gradleProperty("test.population").orNull
        val explicitTags = providers.gradleProperty("test.tags").orNull

        if (population != null && explicitTags != null) {
            throw GradleException(
                "-Ptest.population=$population and -Ptest.tags=$explicitTags were both given. " +
                    "One selection, one spelling: name a population, or spell the tags.",
            )
        }
        if (population != null) {
            val tags = populations[population]
            if (tags == null) {
                throw GradleException(
                    "unknown test population '$population' — the known ones are: " +
                        populations.keys.sorted().joinToString(", ") +
                        " (config/test-populations.properties)",
                )
            }
            // The modules read `project.findProperty("test.tags")`. Handing them the
            // resolved list here is what lets six build scripts stay free of the
            // population vocabulary.
            extra["test.tags"] = tags
        }
        extra["test.population"] = population ?: ""

        val heap = memoryBudget.recordedHeap(project) ?: memoryBudget.defaultHeap
        val forkCeiling = memoryBudget.forkCeiling(project)
        extra["test.heap"] = heap
        tasks.withType<Test>().configureEach {
            maxHeapSize = heap
            if (forkCeiling != null && (project.path != ":shared" || name == "jvmTest")) {
                maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, forkCeiling)
            }
        }

        val events =
            gradle.sharedServices.registrations
                .named(
                    "testRunEvents",
                ).get()
                .parameters as TestRunEvents.Parameters
        tasks.withType<Test>().configureEach {
            configureRunManifest(events)
        }
        configureExternalTestInputs(project)
    }
}
