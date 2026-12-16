import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.attributes.Attribute
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

/*
 * `:desktop-ai` — the JVM-only Spring AI Agent spike of #3571.
 *
 * The module exists to answer one question with evidence rather than with an
 * announcement: is Spring AI Agent a better foundation for advanced JVM-only
 * workflows than the orchestration this application already owns?
 *
 * The rules this module lives under:
 *
 *  - it is JVM-only. Spring never reaches `:shared`, `:androidApp` or the mobile
 *    runtime — `verifySpringIsolation` proves that from the resolved graphs;
 *  - it is a SPIKE. Nothing in the application depends on it, so no production
 *    feature can be enabled by it by accident;
 *  - it borrows the application's canonical tools. The tool surface comes from
 *    `McpToolCatalog` and the tools themselves from the application's own
 *    instances — the spike owns no domain logic and no write-safety policy.
 */
plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.detekt)
    alias(libs.plugins.kotlinxSerialization)
    application
}

kotlin {
    jvmToolchain(21)

    compilerOptions {
        jvmTarget = JvmTarget.JVM_21
        freeCompilerArgs.add("-Xskip-metadata-version-check")
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }
}

application {
    mainClass.set("com.singularity.todo.desktopai.MainKt")
    applicationName = "singularity-desktop-ai-spike"
}

dependencies {
    // The application's own canonical tools and catalogue. The spike adapts them;
    // it does not reimplement them.
    implementation(project(":shared"))

    // Spring AI Agent 0.8.0 — the experimental line the spike is about. It pulls
    // Spring AI 2.1.0 and Spring Framework 7.1.0 in; the measurement of what that
    // costs is one of the answers this module has to produce.
    implementation(libs.spring.ai.agent)
    // The interrupt/resume point of the prototype needs a checkpoint store to
    // resume from. The app owns its own persistence (Room), so the spike uses the
    // in-memory store and says so in the report.
    implementation(libs.spring.ai.agent.checkpoint)
    // `ScriptedChatModel` — the offline model the spike and its tests run on. It is
    // a runtime dependency of the SPIKE, not of the application: the spike has to
    // run without a provider key.
    implementation(libs.spring.ai.agent.test)

    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)

    // Koog's tool types. `:shared` declares Koog as `implementation`, so a consumer
    // that wants to speak about `Tool`/`ToolDescriptor` — which this spike does,
    // because it adapts the application's tools — has to ask for Koog itself.
    //
    // The second finding of the spike: the application's canonical tools are
    // *types* the application owns, but their shape is spelled in Koog's vocabulary,
    // and that vocabulary is not exported to consumers.
    implementation(libs.koog.agents)

    // The application's own tool-schema owner — `KoogJsonSchemaBuilder` — is typed in
    // the MCP SDK's vocabulary: it returns an MCP `ToolSchema`. Reusing it (rather
    // than writing a second Koog-descriptor-to-JSON-Schema translation in the spike)
    // therefore costs the MCP SDK on this module's classpath.
    //
    // This is a finding of the spike, not an accident: the schema translation is
    // shared with the MCP server, and the MCP SDK is `implementation` in
    // `:shared`'s jvmMain, so it is not on a consumer's compile classpath. A
    // JVM-only consumer of the app's tools has to ask for it explicitly.
    implementation(libs.kotlin.sdk)

    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotlinx.coroutines.test)
}

detekt {
    config.setFrom(rootProject.file("config/detekt/detekt.yml"))
    buildUponDefaultConfig = true
    ignoreFailures = false
    source.setFrom("src/main/kotlin", "src/test/kotlin")
}

dependencies {
    // The project's own rules; without them the shared config reports every
    // custom property as invalid and the task cannot pass.
    detektPlugins(project(":detekt-rules"))
}

// The heap of this module's test JVMs, read from the one record that holds every
// module's. `scripts/check-memory-budget.py` is what keeps the two in step.
val memoryBudget =
    Properties().apply {
        rootProject.file("config/docs/gradle-memory-budget.properties").inputStream().use { load(it) }
    }
val testTaskHeap =
    memoryBudget.getProperty("test.heap.module.desktop-ai")
        ?: throw GradleException(
            "config/docs/gradle-memory-budget.properties declares no test.heap.module.desktop-ai — " +
                "the heap of this module's test tasks has to be recorded somewhere.",
        )

tasks.withType<Test>().configureEach {
    failOnNoDiscoveredTests = true

    useJUnitPlatform {
        val tags =
            (project.findProperty("test.tags") as String?)
                ?.split(",")
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() } ?: emptyList()
        when {
            tags.isEmpty() -> {
                // Default: run everything EXCEPT @Tag("slow") — slow requires -Ptest.tags=slow
                excludeTags("slow")
            }

            tags == listOf("all") -> {
                Unit
            }

            else -> {
                includeTags(*tags.toTypedArray())
            }
        }
    }

    maxHeapSize = testTaskHeap
}

// ---------------------------------------------------------------------------
// The boundary the spike must not cross (#3571)
// ---------------------------------------------------------------------------
//
// Spring AI Agent is JVM-only, and "JVM-only" has to be a fact about the resolved
// graphs rather than a promise in a comment: one implementation line in
// ":shared" would put Spring Framework and Jackson 3 on the Android runtime, and
// nothing in the source would say so.
//
// So the graphs are resolved and read. The check covers the mobile and shared
// graphs -- the Android and the JVM runtime of the shared module, its common
// metadata graph, and both variants of the Android application -- and fails when
// a Spring component is in them.
//
// The rule lives here rather than in a script because it is one prefix test, and a
// prefix test cannot be wrong in an interesting way: the whole rule is "no
// component whose group starts with org.springframework".
//
// ## How the graph of another module is read
//
// Gradle does not let a task of one project resolve a configuration of another
// project: the resolution would happen without the lock that makes it safe. What
// Gradle does allow is a configuration of THIS project that depends on the other
// project -- the graph is then resolved as part of this project's graph, under
// this project's lock. The attributes of the module's own runtime classpath are
// copied onto the probe, so the probe selects the variant the module runs on:
// the Android runtime of ":shared" is read as the Android runtime, and not as the
// JVM one.
val forbiddenPrefixes = listOf("org.springframework", "org.springaicommunity")

/**
 * A configuration of this module that reads the graph of another module.
 *
 * @param path the module that owns the graph.
 * @param configurationName the configuration of that module whose graph is read.
 * @param label how the graph is named in the report.
 */
fun graphProbe(
    path: String,
    configurationName: String,
    label: String,
): Configuration {
    val owner = project(path)
    val source = owner.configurations.getByName(configurationName)
    val probe =
        configurations.create("springIsolation" + label.replace("/", "_")) {
            isCanBeConsumed = false
            isCanBeResolved = true
            @Suppress("UNCHECKED_CAST")
            source.attributes.keySet().forEach { rawKey ->
                val key = rawKey as Attribute<Any>
                val value = source.attributes.getAttribute(key)
                if (value != null) {
                    attributes.attribute(key, value)
                }
            }
        }
    dependencies.add(probe.name, owner)
    return probe
}

val verifySpringIsolation =
    tasks.register("verifySpringIsolation") {
        group = "verification"
        description = "Fails when a Spring component reaches the Android or shared dependency graphs."

        // Another project's resolution state is read here, and that is not something
        // the configuration cache can store.
        notCompatibleWithConfigurationCache("Reads the resolution state of other projects.")

        // The probes are built when the task is realized, which is after every
        // project has been evaluated: the configuration of another module exists
        // only then.
        val mobileAndSharedProbes =
            listOf(
                Triple(":shared", "androidRuntimeClasspath", "shared/android"),
                Triple(":shared", "jvmRuntimeClasspath", "shared/jvm"),
                Triple(":shared", "commonMainResolvableDependenciesMetadata", "shared/commonMain"),
                Triple(":androidApp", "debugRuntimeClasspath", "androidApp/debug"),
                Triple(":androidApp", "releaseRuntimeClasspath", "androidApp/release"),
            ).map { (path, configurationName, label) ->
                graphProbe(path, configurationName, label) to label
            }

        doLast {
            val offences = mutableListOf<String>()
            val judged = mutableListOf<String>()

            mobileAndSharedProbes.forEach { (probe, label) ->
                val coordinates =
                    try {
                        probe.incoming.resolutionResult.allComponents.mapNotNull { component ->
                            val id = component.id
                            if (id is ModuleComponentIdentifier) {
                                id.group + ":" + id.module
                            } else {
                                null
                            }
                        }
                    } catch (failure: Exception) {
                        offences +=
                            label +
                                " could not be resolved, so it could not be judged: " +
                                failure.message
                        return@forEach
                    }
                judged += label
                logger.lifecycle(
                    "SpringIsolation: " + label + " -- " + coordinates.size + " components",
                )
                if (coordinates.isEmpty()) {
                    offences += label + " resolved to nothing, so the check judged an empty graph"
                }
                coordinates
                    .filter { coordinate ->
                        forbiddenPrefixes.any { prefix -> coordinate.startsWith(prefix) }
                    }
                    .forEach { coordinate ->
                        offences += label + " reaches " + coordinate
                    }
            }

            check(judged.isNotEmpty()) {
                "SpringIsolation: no mobile or shared graph could be read, so the check judged " +
                    "nothing. A check that passes over an empty graph is not a check.\n" +
                    offences.joinToString("\n") { "  - " + it }
            }

            if (offences.isNotEmpty()) {
                throw GradleException(
                    "SpringIsolation: Spring must not reach the mobile or shared graphs.\n" +
                        offences.joinToString("\n") { "  - " + it },
                )
            }
            logger.lifecycle("SpringIsolation: no Spring component in " + judged.size + " mobile/shared graphs.")
        }
    }

// ---------------------------------------------------------------------------
// What the spike costs (#3571)
// ---------------------------------------------------------------------------
// "Is it worth what it costs" is a question about bytes, and bytes are only
// meaningful against something to compare with. So the number this prints is a
// difference: the artifacts the spike's runtime classpath carries and the desktop
// application's own runtime classpath does not. Everything the two share is not
// part of the answer, because the application already pays for it.
// The groups Spring AI Agent brings with it. Spring's own artifacts are the
// first two; the rest are the frameworks Spring AI uses underneath (metrics,
// reactive streams, the JSON mapper) and would be a cost of adoption even if they
// were not named "spring".
val springGroups =
    listOf(
        "org.springframework",
        "org.springaicommunity",
        "io.micrometer",
        "io.projectreactor",
        "org.reactivestreams",
        "com.fasterxml.jackson",
    )

val springFootprint =
    tasks.register("springFootprint") {
        group = "verification"
        description = "Prints what Spring AI Agent adds to the JVM classpath, against the desktop baseline."

        // Another project's resolution state is read here, and that is not something
        // the configuration cache can store.
        notCompatibleWithConfigurationCache("Reads the resolution state of other projects.")

        // Built when the task is realized, which is after every project has been
        // evaluated: the configuration of the desktop application exists only then.
        val desktopBaselineProbe = graphProbe(":desktopApp", "runtimeClasspath", "desktopApp/runtime")

        doLast {
            val spikeEntries =
                configurations.getByName("runtimeClasspath").incoming.artifacts.associate { artifact ->
                    val id = artifact.id.componentIdentifier
                    val key =
                        if (id is ModuleComponentIdentifier) {
                            id.group + ":" + id.module
                        } else {
                            id.displayName
                        }
                    key to artifact.file.length()
                }
            val baselineEntries =
                desktopBaselineProbe.incoming.artifacts.associate { artifact ->
                    val id = artifact.id.componentIdentifier
                    val key =
                        if (id is ModuleComponentIdentifier) {
                            id.group + ":" + id.module
                        } else {
                            id.displayName
                        }
                    key to artifact.file.length()
                }
            val added = spikeEntries.filterKeys { key -> key !in baselineEntries.keys }
            val springOwned = added.filterKeys { key -> springGroups.any { key.startsWith(it) } }
            val mib = 1024L * 1024L

            logger.lifecycle("SpringFootprint: the spike's runtime classpath")
            logger.lifecycle(
                "  desktop application baseline: " + baselineEntries.values.sum() / mib + " MiB",
            )
            logger.lifecycle("  spike classpath:              " + spikeEntries.values.sum() / mib + " MiB")
            logger.lifecycle("  added by the spike:            " + added.values.sum() / mib + " MiB")
            logger.lifecycle("  of which Spring's own:          " + springOwned.values.sum() / mib + " MiB")
            logger.lifecycle("  artifacts the spike adds:")
            added.entries
                .sortedByDescending { it.value }
                .take(25)
                .forEach { (key, bytes) ->
                    logger.lifecycle("    " + key + "  " + bytes / 1024 + " KiB")
                }
        }
    }
