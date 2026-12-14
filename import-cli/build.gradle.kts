import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.kotlinxSerialization)
    alias(libs.plugins.detekt)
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
    mainClass.set("com.singularity.todo.importer.MainKt")
    applicationName = "singularity-import"
}

/*
 * Compose Multiplatform pulls the same desktop runtime artefact onto the runtime
 * classpath by two routes, and Gradle refuses to copy a distribution that lists
 * the same jar twice. One copy is the correct outcome — two paths to one artefact,
 * not a version conflict. Mirrors :adr-cli and :mcp-server.
 */
distributions {
    main {
        contents {
            duplicatesStrategy = DuplicatesStrategy.EXCLUDE
        }
    }
}

dependencies {
    implementation(project(":shared"))
    implementation(libs.kotlinx.datetime)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.clikt)
    implementation(libs.jgrapht.core)
    implementation(libs.datafaker)
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.junit.jupiter.params)
    testImplementation(libs.kotlinx.coroutines.test)
}

detekt {
    config.setFrom(rootProject.file("config/detekt/detekt.yml"))
    ignoreFailures = false
    source.setFrom("src/main/kotlin", "src/test/kotlin")
}

dependencies {
    // The project's own rules; without them the shared config reports every
    // custom property as invalid and the task cannot pass.
    detektPlugins(project(":detekt-rules"))
}

// The measurement of the generator's own cost (#3449).
//
// The task runs the `bench` command of the CLI on a **fixed heap**: the peak
// heap of a run depends on the heap the JVM was given, and a heap that depends
// on the machine is a number nobody can compare. The profile, the seed, the
// output form and the heap are properties, so a run is a command somebody can
// repeat:
//
//   ./gw :import-cli:generatorBench -Pbench.profile=100k -Pbench.seed=4242
//
// The task prints the report and asserts nothing: a measurement is a number,
// not a gate (see docs/architecture/generator-resource-usage/README.md).
tasks.register<JavaExec>("generatorBench") {
    group = "verification"
    description = "Measures the cost of the synthetic dataset generator (#3449)."
    mainClass.set("com.singularity.todo.importer.MainKt")
    classpath = sourceSets["main"].runtimeClasspath
    // The heap goes in as a JVM argument, not as `maxHeapSize`: that property
    // is how a module declares the heap of its **test** tasks, and the budget
    // gate reads every assignment of it as one (config/docs/gradle-memory-budget.properties).
    // The benchmark is a measurement, not a test, and its heap is a property of
    // the measurement — the two budgets are separate.
    jvmArgs(
        "-Xmx${providers.gradleProperty("bench.heap").getOrElse("8g")}",
        "-XX:+UseG1GC",
    )
    val profile = providers.gradleProperty("bench.profile")
    val taskCount = providers.gradleProperty("bench.tasks")
    args("bench")
    // A named profile, or a task count of its own: the largest fixture the
    // generator can produce is a count, not a profile.
    if (taskCount.isPresent) {
        args("--tasks", taskCount.get())
    } else {
        args("--profile", profile.getOrElse("10k"))
    }
    args(
        "--seed",
        providers.gradleProperty("bench.seed").getOrElse("4242"),
        "--output",
        providers.gradleProperty("bench.output").getOrElse("build/perf/generator-bench"),
        "--format",
        providers.gradleProperty("bench.format").getOrElse("zip"),
    )
}

tasks.withType<Test>().configureEach {
    failOnNoDiscoveredTests = true
    useJUnitPlatform()
    systemProperty(
        "synthetic.test.classpath",
        sourceSets.test
            .get()
            .runtimeClasspath.asPath,
    )
}
